package io.github.mymayankyadav.lemma.gateway.keys;

import android.annotation.TargetApi;
import android.app.Activity;
import android.app.KeyguardManager;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.ViewTreeObserver;
import io.github.mymayankyadav.lemma.browser.siteaccess.SignedSiteGrant;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteGrant;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteGrantSigner;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteGrantStore.Enrollment;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyStore;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** Signs only B27 site-grant domains with the existing A5 and A18 per-use operations. */
@TargetApi(30)
public final class AndroidSiteGrantSigner implements SiteGrantSigner {
    private static final long ATTEMPT_MILLIS = 120_000;
    private static final int AUTHENTICATORS = BiometricManager.Authenticators.BIOMETRIC_STRONG
            | BiometricManager.Authenticators.DEVICE_CREDENTIAL;

    private final Activity activity;
    private final Enrollment enrollment;
    private final ApprovalKeyGateway.Registration approval;
    private final AndroidApprovalKeys approvalKeys;
    private final KeyguardManager keyguard;
    private final PowerManager power;
    private final Executor worker;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Attempt active;

    private enum Purpose { RULES, APPROVAL }

    private record Prompt(AndroidApprovalKeys.Operation operation, CancellationSignal signal) {}

    public AndroidSiteGrantSigner(Activity activity, Enrollment enrollment, ApprovalKeyGateway.Registration approval,
            Executor worker) {
        this.activity = Objects.requireNonNull(activity, "activity");
        this.enrollment = Objects.requireNonNull(enrollment, "enrollment");
        this.approval = Objects.requireNonNull(approval, "approval");
        this.worker = Objects.requireNonNull(worker, "worker");
        if (!enrollment.ownerId().equals(approval.accountId().toString())
                || !enrollment.phoneId().equals(approval.deviceId().toString())
                || !enrollment.approvalKeyId().equals(approval.keyId())
                || !Arrays.equals(enrollment.approvalSpki(), approval.publicKeySpki())) {
            throw new IllegalArgumentException("Approval registration differs from the site's enrollment");
        }
        approvalKeys = new AndroidApprovalKeys(activity);
        keyguard = activity.getSystemService(KeyguardManager.class);
        power = activity.getSystemService(PowerManager.class);
    }

    @Override public CompletableFuture<SignedSiteGrant> sign(SiteGrant statement) {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Call from the main thread");
        Objects.requireNonNull(statement, "statement");
        if (Build.VERSION.SDK_INT < 30 || !enrollment.ownerId().equals(statement.ownerId())
                || !enrollment.phoneId().equals(statement.phoneId()) || (active != null && !active.result.isDone())) {
            return CompletableFuture.completedFuture(null);
        }
        var attempt = new Attempt(statement);
        active = attempt;
        attempt.result.whenComplete((proof, failure) -> {
            if (Looper.myLooper() == Looper.getMainLooper()) attempt.close();
            else main.post(attempt::close);
        });
        main.postAtTime(attempt::refuse, attempt, SystemClock.uptimeMillis() + ATTEMPT_MILLIS);
        attempt.begin();
        return attempt.result;
    }

    /** The browser may preserve its existing window while this attempt's native prompt takes focus. */
    public boolean ownsPromptFocus() {
        if (Looper.myLooper() != main.getLooper() || activity.hasWindowFocus()) return false;
        var attempt = active;
        return attempt != null && attempt.canContinue()
                && attempt.focus.ownsLostFocus(SystemClock.elapsedRealtime());
    }

    private final class Attempt {
        private final SiteGrant statement;
        private final long deadline = SystemClock.elapsedRealtime() + ATTEMPT_MILLIS;
        private final CompletableFuture<SignedSiteGrant> result = new CompletableFuture<>();
        private final SiteGrantPromptFocus focus = new SiteGrantPromptFocus();
        private final ViewTreeObserver.OnWindowFocusChangeListener windowFocus = this::windowFocusChanged;
        private ViewTreeObserver observer;
        private Prompt pending;
        private Runnable afterFocus;
        private String rulesSignature;

        Attempt(SiteGrant statement) {
            this.statement = statement;
        }

        void begin() {
            var currentObserver = activity.getWindow().getDecorView().getViewTreeObserver();
            if (!currentObserver.isAlive() || !activity.hasWindowFocus()) {
                refuse();
                return;
            }
            observer = currentObserver;
            observer.addOnWindowFocusChangeListener(windowFocus);
            start(Purpose.RULES);
        }

        private void start(Purpose purpose) {
            if (!canContinue() || !activity.hasWindowFocus()) {
                refuse();
                return;
            }
            try {
                worker.execute(() -> prepare(purpose));
            } catch (RejectedExecutionException e) {
                refuse();
            }
        }

        private void prepare(Purpose purpose) {
            if (result.isDone()) return;
            try {
                var operation = purpose == Purpose.RULES ? prepareRules() : approvalKeys.prepare(approval.publicKey());
                if (!main.post(() -> showPrompt(purpose, operation))) {
                    operation.close();
                    refuse();
                }
            } catch (ApprovalEnrollmentRequiredException e) {
                result.completeExceptionally(e);
            } catch (GeneralSecurityException | RuntimeException e) {
                refuse();
            }
        }

        private void showPrompt(Purpose purpose, AndroidApprovalKeys.Operation operation) {
            if (!canContinue() || !activity.hasWindowFocus()) {
                operation.close();
                refuse();
                return;
            }
            var prompt = new Prompt(operation, new CancellationSignal());
            pending = prompt;
            var callback = new BiometricPrompt.AuthenticationCallback() {
                @Override public void onAuthenticationError(int code, CharSequence message) {
                    if (pending == prompt) refuse();
                }

                @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult authentication) {
                    if (pending != prompt) return;
                    var crypto = authentication.getCryptoObject();
                    if (!canContinue() || crypto == null || crypto.getSignature() != operation.signature()
                            || !focus.authenticated(activity.hasWindowFocus(), SystemClock.elapsedRealtime())) {
                        refuse();
                        return;
                    }
                    pending = null;
                    if (focus.awaitingReturn()) {
                        main.postAtTime(Attempt.this::checkFocusReturn, Attempt.this,
                                SystemClock.uptimeMillis() + SiteGrantPromptFocus.FOCUS_TRANSITION_MS);
                    }
                    try {
                        worker.execute(() -> signAuthenticated(purpose, operation));
                    } catch (RejectedExecutionException e) {
                        operation.close();
                        refuse();
                    }
                }
            };
            try {
                String title = purpose == Purpose.RULES ? "Authorize site access rule" : "Confirm site access";
                String level = SiteGrant.REFERENCE.equals(statement.group()) ? "Read only" : "Everyday";
                String duration = SiteGrant.SESSION.equals(statement.duration()) ? "This session only" : "Until I revoke";
                new BiometricPrompt.Builder(activity).setTitle(title).setSubtitle(statement.origin())
                        .setDescription(level + " · " + duration).setAllowedAuthenticators(AUTHENTICATORS)
                        .setConfirmationRequired(true).build().authenticate(
                                new BiometricPrompt.CryptoObject(operation.signature()), prompt.signal(),
                                activity.getMainExecutor(), callback);
                focus.launched(SystemClock.elapsedRealtime());
            } catch (RuntimeException e) {
                refuse();
            }
        }

        private void signAuthenticated(Purpose purpose, AndroidApprovalKeys.Operation operation) {
            try (operation) {
                if (result.isDone()) return;
                byte[] der;
                if (purpose == Purpose.RULES) {
                    der = signRules(operation, statement.signingBytes());
                } else {
                    der = approvalKeys.sign(operation, statement.approvalSigningBytes(enrollment.approvalKeyId()));
                    requireRulesPin(AndroidDeviceKeys.openStore());
                }
                String signature = Base64.getEncoder().encodeToString(der);
                if (!main.post(() -> deliver(purpose, signature))) refuse();
            } catch (ApprovalEnrollmentRequiredException e) {
                result.completeExceptionally(e);
            } catch (GeneralSecurityException | RuntimeException e) {
                refuse();
            }
        }

        private void deliver(Purpose purpose, String signature) {
            whenBrowserFocused(() -> {
                if (purpose == Purpose.RULES) {
                    rulesSignature = signature;
                    start(Purpose.APPROVAL);
                } else {
                    result.complete(new SignedSiteGrant(statement, rulesSignature, signature));
                }
            });
        }

        private void whenBrowserFocused(Runnable action) {
            long now = SystemClock.elapsedRealtime();
            if (!canContinue() || focus.returnExpired(now)) {
                refuse();
            } else if (activity.hasWindowFocus()) {
                focus.browserFocused(now);
                action.run();
            } else if (focus.awaitingReturn()) {
                afterFocus = action;
            } else {
                refuse();
            }
        }

        private void windowFocusChanged(boolean focused) {
            if (!focused) {
                if (!ownsPromptFocus()) refuse();
                return;
            }
            if (!canContinue() || !focus.browserFocused(SystemClock.elapsedRealtime())) {
                refuse();
                return;
            }
            var action = afterFocus;
            afterFocus = null;
            if (action != null) action.run();
        }

        private void checkFocusReturn() {
            if (focus.returnExpired(SystemClock.elapsedRealtime())) refuse();
        }

        private boolean canContinue() {
            return active == this && !result.isDone() && !activity.isFinishing() && !activity.isDestroyed()
                    && !activity.isInPictureInPictureMode() && power != null && power.isInteractive()
                    && SystemClock.elapsedRealtime() < deadline && statement.isCurrent(Instant.now().getEpochSecond())
                    && hasSecureLock() && !keyguard.isDeviceLocked() && !keyguard.isKeyguardLocked();
        }

        private void refuse() {
            result.complete(null);
        }

        private void close() {
            main.removeCallbacksAndMessages(this);
            if (active == this) active = null;
            if (observer != null && observer.isAlive()) observer.removeOnWindowFocusChangeListener(windowFocus);
            observer = null;
            focus.clear();
            afterFocus = null;
            Prompt detached = pending;
            pending = null;
            if (detached != null) {
                try {
                    detached.signal().cancel();
                } finally {
                    detached.operation().close();
                }
            }
        }
    }

    private AndroidApprovalKeys.Operation prepareRules() throws GeneralSecurityException {
        if (!hasSecureLock()) throw new InvalidKeyException("Rules signing requires a secure device lock");
        var store = AndroidDeviceKeys.openStore();
        var publicKey = requireRulesPin(store);
        var key = AndroidDeviceKeys.loadPrivateKey(store, AndroidDeviceKeys.RULES_ALIAS);
        AndroidDeviceKeys.checkedSigningKey(key, AndroidDeviceKeys.RULES_ALIAS,
                AndroidApprovalKeys.BIOMETRIC | AndroidApprovalKeys.CREDENTIAL);
        var signer = Signature.getInstance(LocalKeyRegistration.SIGNATURE);
        signer.initSign(key);
        return new AndroidApprovalKeys.Operation(signer, publicKey);
    }

    private byte[] signRules(AndroidApprovalKeys.Operation operation, byte[] bytes) throws GeneralSecurityException {
        if (!hasSecureLock()) throw new InvalidKeyException("Rules signing requires a secure device lock");
        requireRulesPin(AndroidDeviceKeys.openStore());
        operation.signature().update(bytes);
        byte[] signature = operation.signature().sign();
        if (!LocalKeyRegistration.verifySignature(requireRulesPin(AndroidDeviceKeys.openStore()), bytes, signature)) {
            throw new InvalidKeyException("Site-grant signature differs from the enrolled rules key");
        }
        return signature;
    }

    private ECPublicKey requireRulesPin(KeyStore store) throws GeneralSecurityException {
        ECPublicKey key = AndroidDeviceKeys.loadPublicKey(store, AndroidDeviceKeys.RULES_ALIAS);
        byte[] spki = key.getEncoded();
        if (!Arrays.equals(enrollment.rulesSpki(), spki) || !enrollment.rulesKeyId().equals(LocalKeyRegistration.keyId(spki))) {
            throw new InvalidKeyException("Site grant names a different rules key");
        }
        return key;
    }

    private boolean hasSecureLock() {
        return keyguard != null && keyguard.isDeviceSecure();
    }
}
