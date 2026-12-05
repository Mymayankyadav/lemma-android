package io.github.mymayankyadav.lemma.bridge;

import android.app.Activity;
import android.app.KeyguardManager;
import android.hardware.biometrics.BiometricManager;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Looper;

import io.github.mymayankyadav.lemma.gateway.keys.AndroidDeviceKeys;
import io.github.mymayankyadav.lemma.gateway.keys.AndroidPolicyEditKeys;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** Binds each Life rules proof to A5's platform app lock and non-exportable rules key. */
public final class AndroidRulesSigner implements RulesBridge.Signer {
    private final Activity activity;
    private final BooleanSupplier enabled;

    public AndroidRulesSigner(Activity activity, BooleanSupplier enabled) {
        this.activity = Objects.requireNonNull(activity, "activity");
        this.enabled = Objects.requireNonNull(enabled, "enabled");
    }

    @Override
    public boolean available() {
        if (Build.VERSION.SDK_INT < 30 || !enabled.getAsBoolean() || activity.isFinishing() || activity.isDestroyed()) {
            return false;
        }
        KeyguardManager keyguard = activity.getSystemService(KeyguardManager.class);
        BiometricManager biometrics = activity.getSystemService(BiometricManager.class);
        int authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG
            | BiometricManager.Authenticators.DEVICE_CREDENTIAL;
        return keyguard != null && keyguard.isDeviceSecure() && biometrics != null
            && biometrics.canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS;
    }

    @Override
    public CompletableFuture<String> sign(RulesRelaxationStatement statement, BooleanSupplier current) {
        return openAppLock((cancellation, result) -> {
            AndroidDeviceKeys keys = new AndroidDeviceKeys(activity, true);
            if (!current.getAsBoolean()) {
                result.refused();
                return;
            }
            keys.authenticateAndSignRules(activity, statement, cancellation, result);
        });
    }

    @Override
    public CompletableFuture<String> signPolicyEdit(PolicyEditStatement statement, BooleanSupplier current) {
        return openAppLock((cancellation, result) -> AndroidPolicyEditKeys.authenticateAndSign(activity, statement,
            cancellation, () -> enabled.getAsBoolean() && current.getAsBoolean(), result));
    }

    private CompletableFuture<String> openAppLock(BiConsumer<CancellationSignal, AndroidDeviceKeys.RulesResult> sign) {
        if (Build.VERSION.SDK_INT < 30 || Looper.myLooper() != Looper.getMainLooper() || !available()) {
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<String> result = new CompletableFuture<>();
        CancellationSignal cancellation = new CancellationSignal();
        result.whenComplete((signature, error) -> {
            if (result.isCancelled()) cancellation.cancel();
        });
        try {
            sign.accept(cancellation, new AndroidDeviceKeys.RulesResult() {
                @Override
                public void signed(String signatureBase64) {
                    result.complete(signatureBase64);
                }

                @Override
                public void refused() {
                    result.complete(null);
                }
            });
        } catch (RuntimeException failure) {
            result.complete(null);
        }
        return result;
    }
}
