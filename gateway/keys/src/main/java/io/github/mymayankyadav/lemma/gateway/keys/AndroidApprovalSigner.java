package io.github.mymayankyadav.lemma.gateway.keys;

import android.app.Activity;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/** Android prompt adapter for B25. The CryptoObject belongs to one approval attempt. */
final class AndroidApprovalSigner implements ApprovalSigner {
    private static final int AUTHENTICATORS = BiometricManager.Authenticators.BIOMETRIC_STRONG
        | BiometricManager.Authenticators.DEVICE_CREDENTIAL;

    private final Activity activity;
    private final AndroidApprovalKeys keys;
    private final ApprovalKeyGateway.Registration registration;
    private final Executor worker;
    private final Handler main = new Handler(Looper.getMainLooper());

    AndroidApprovalSigner(Activity activity, AndroidApprovalKeys keys, ApprovalKeyGateway.Registration registration,
            Executor worker) {
        this.activity = activity;
        this.keys = keys;
        this.registration = registration;
        this.worker = worker;
    }

    @Override public Cancellation sign(ApprovalFrame frame, Consumer<Result> completion) {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Call from the main thread");
        Objects.requireNonNull(frame, "frame");
        Objects.requireNonNull(completion, "completion");
        var signal = new CancellationSignal();
        var request = new ApprovalSigningRequest(activity.getMainExecutor(), result -> {
            main.removeCallbacksAndMessages(signal);
            Result outcome = result instanceof Signed && !canContinue(frame) ? Refusal.DECLINED : result;
            try {
                signal.cancel();
            } finally {
                completion.accept(outcome);
            }
        });
        if (!canContinue(frame) || !registration.accountId().equals(frame.accountId())
                || !registration.deviceId().equals(frame.deviceId())) {
            request.cancel();
            return request;
        }
        main.postAtTime(request::cancel, signal, SystemClock.uptimeMillis() + frame.remainingMillis());
        try {
            worker.execute(() -> prepare(frame, signal, request));
        } catch (RejectedExecutionException e) {
            request.cancel();
        }
        return request;
    }

    private void prepare(ApprovalFrame frame, CancellationSignal signal, ApprovalSigningRequest request) {
        if (!request.isPending()) return;
        try {
            var operation = keys.prepare(registration.publicKey());
            if (!main.post(() -> showPrompt(frame, signal, request, operation))) operation.close();
        } catch (ApprovalEnrollmentRequiredException e) {
            request.finish(Refusal.REENROLLMENT_REQUIRED);
        } catch (GeneralSecurityException | RuntimeException e) {
            request.cancel();
        }
    }

    private void showPrompt(ApprovalFrame frame, CancellationSignal signal, ApprovalSigningRequest request,
            AndroidApprovalKeys.Operation operation) {
        var callback = new BiometricPrompt.AuthenticationCallback() {
            private boolean finished;

            @Override public void onAuthenticationError(int errorCode, CharSequence error) {
                if (finished) return;
                finished = true;
                operation.close();
                request.cancel();
            }

            @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                if (finished) return;
                var crypto = result.getCryptoObject();
                if (!request.isPending() || !canContinue(frame) || crypto == null
                        || crypto.getSignature() != operation.signature()) {
                    onAuthenticationError(BiometricPrompt.BIOMETRIC_ERROR_CANCELED, "Approval declined");
                    return;
                }
                finished = true;
                try {
                    worker.execute(() -> signAuthenticated(frame, request, operation));
                } catch (RejectedExecutionException e) {
                    operation.close();
                    request.cancel();
                }
            }
        };
        try {
            if (!request.isPending() || !canContinue(frame)) {
                operation.close();
                request.cancel();
                return;
            }
            String title = frame.promptTitle();
            var builder = new BiometricPrompt.Builder(activity).setTitle(title)
                .setAllowedAuthenticators(AUTHENTICATORS).setConfirmationRequired(true);
            if (!title.endsWith(" on " + frame.promptSite())) builder.setSubtitle(frame.promptSite());
            builder.build().authenticate(new BiometricPrompt.CryptoObject(operation.signature()), signal,
                activity.getMainExecutor(), callback);
        } catch (RuntimeException e) {
            callback.onAuthenticationError(BiometricPrompt.BIOMETRIC_ERROR_CANCELED, "Approval declined");
        }
    }

    private void signAuthenticated(ApprovalFrame frame, ApprovalSigningRequest request,
            AndroidApprovalKeys.Operation operation) {
        try (operation) {
            if (!request.isPending()) return;
            byte[] signature = keys.sign(operation, frame.signingBytes());
            main.post(() -> request.finish(new Signed(registration.keyId(), Base64.getEncoder().encodeToString(signature))));
        } catch (ApprovalEnrollmentRequiredException e) {
            request.finish(Refusal.REENROLLMENT_REQUIRED);
        } catch (GeneralSecurityException | RuntimeException e) {
            request.cancel();
        }
    }

    private boolean canContinue(ApprovalFrame frame) {
        return !activity.isFinishing() && !activity.isDestroyed() && frame.isCurrent(Instant.now().getEpochSecond());
    }
}
