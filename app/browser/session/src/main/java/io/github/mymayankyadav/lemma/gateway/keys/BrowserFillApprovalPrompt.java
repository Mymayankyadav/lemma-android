package io.github.mymayankyadav.lemma.gateway.keys;

import android.app.Activity;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.security.GeneralSecurityException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Uses A18's enrolled key and reports when the host has launched the individual native prompt. */
public final class BrowserFillApprovalPrompt {
    private BrowserFillApprovalPrompt() {}

    public static boolean isCurrent(ApprovalFrame frame) {
        return frame.isCurrent(System.currentTimeMillis());
    }

    public static CompletableFuture<ApprovalSigner.Result> signStep(Activity activity,
            ApprovalKeyGateway.Registration enrollment, Executor worker, ApprovalFrame frame,
            BooleanSupplier current, Consumer<Boolean> promptShowing) {
        long now = System.currentTimeMillis();
        if (!frame.isCurrent(now)) return CompletableFuture.completedFuture(ApprovalSigner.Refusal.DECLINED);
        return sign(activity, enrollment, worker, frame.signingBytes(), now + frame.remainingMillis(),
                frame.promptTitle(), frame.promptSite(), current, promptShowing);
    }

    public static CompletableFuture<ApprovalSigner.Result> sign(Activity activity,
            ApprovalKeyGateway.Registration enrollment, Executor worker, byte[] frame, long expiresAtMillis,
            String title, String site, BooleanSupplier current, Consumer<Boolean> promptShowing) {
        if (Build.VERSION.SDK_INT < 30) {
            return CompletableFuture.completedFuture(ApprovalSigner.Refusal.DECLINED);
        }
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Expected the main thread");
        var main = new Handler(Looper.getMainLooper());
        var reply = new CompletableFuture<ApprovalSigner.Result>();
        var signal = new CancellationSignal();
        var prepared = new AtomicReference<AndroidApprovalKeys.Operation>();
        var keys = new AndroidApprovalKeys(activity);
        byte[] bytes = frame.clone();
        long remaining = expiresAtMillis - System.currentTimeMillis();
        if (remaining <= 0 || remaining > 60_000) {
            return CompletableFuture.completedFuture(ApprovalSigner.Refusal.DECLINED);
        }
        long elapsedDeadline = SystemClock.elapsedRealtime() + remaining;
        BooleanSupplier eligible = () -> current.getAsBoolean() && !activity.isDestroyed() && !activity.isFinishing()
                && SystemClock.elapsedRealtime() < elapsedDeadline && System.currentTimeMillis() < expiresAtMillis;
        var request = new ApprovalSigningRequest(activity.getMainExecutor(), result -> {
            main.removeCallbacksAndMessages(signal);
            promptShowing.accept(false);
            try {
                signal.cancel();
            } finally {
                var operation = prepared.getAndSet(null);
                if (operation != null) operation.close();
                reply.complete(eligible.getAsBoolean() ? result : ApprovalSigner.Refusal.DECLINED);
            }
        });
        reply.whenComplete((value, failure) -> {
            if (reply.isCancelled()) request.cancel();
        });
        main.postAtTime(request::cancel, signal, SystemClock.uptimeMillis() + remaining);
        try {
            worker.execute(() -> {
                if (!request.isPending()) return;
                try {
                    var operation = keys.prepare(enrollment.publicKey());
                    prepared.set(operation);
                    if (!main.post(() -> show(activity, enrollment, worker, keys, prepared,
                            request, eligible, signal, bytes, title, site, promptShowing))) {
                        if (prepared.compareAndSet(operation, null)) operation.close();
                        request.cancel();
                    }
                } catch (ApprovalEnrollmentRequiredException invalidated) {
                    request.finish(ApprovalSigner.Refusal.REENROLLMENT_REQUIRED);
                } catch (GeneralSecurityException | RuntimeException unavailable) {
                    request.cancel();
                }
            });
        } catch (RuntimeException unavailable) {
            request.cancel();
        }
        return reply;
    }

    private static void show(Activity activity, ApprovalKeyGateway.Registration enrollment, Executor worker,
            AndroidApprovalKeys keys, AtomicReference<AndroidApprovalKeys.Operation> prepared,
            ApprovalSigningRequest request, BooleanSupplier eligible, CancellationSignal signal,
            byte[] bytes, String title, String site, Consumer<Boolean> promptShowing) {
        if (Build.VERSION.SDK_INT < 30) {
            request.cancel();
            return;
        }
        var operation = prepared.get();
        if (operation == null) return;
        if (!request.isPending() || !eligible.getAsBoolean() || !activity.hasWindowFocus()) {
            if (prepared.compareAndSet(operation, null)) operation.close();
            request.cancel();
            return;
        }
        try {
            var builder = new BiometricPrompt.Builder(activity).setTitle(title)
                    .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG
                            | BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                    .setConfirmationRequired(true);
            if (!title.endsWith(" on " + site)) builder.setSubtitle(site);
            var prompt = builder.build();
            prompt.authenticate(new BiometricPrompt.CryptoObject(operation.signature()), signal,
                    activity.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                @Override public void onAuthenticationError(int errorCode, CharSequence error) {
                    request.cancel();
                }

                @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                    var crypto = result.getCryptoObject();
                    if (!request.isPending() || !eligible.getAsBoolean() || crypto == null
                            || crypto.getSignature() != operation.signature()) {
                        request.cancel();
                        return;
                    }
                    if (!prepared.compareAndSet(operation, null)) return;
                    try {
                        worker.execute(() -> {
                            try (operation) {
                                if (!request.isPending()) return;
                                byte[] signature = keys.sign(operation, bytes);
                                request.finish(new ApprovalSigner.Signed(enrollment.keyId(), signature));
                            } catch (ApprovalEnrollmentRequiredException invalidated) {
                                request.finish(ApprovalSigner.Refusal.REENROLLMENT_REQUIRED);
                            } catch (GeneralSecurityException | RuntimeException unavailable) {
                                request.cancel();
                            }
                        });
                    } catch (RuntimeException unavailable) {
                        operation.close();
                        request.cancel();
                    }
                }
            });
            promptShowing.accept(true);
        } catch (RuntimeException unavailable) {
            request.cancel();
        }
    }

    public static boolean verifies(ApprovalKeyGateway.Registration enrollment, byte[] frame, byte[] signature) {
        return LocalKeyRegistration.verifySignature(enrollment.publicKey(), frame, signature);
    }
}
