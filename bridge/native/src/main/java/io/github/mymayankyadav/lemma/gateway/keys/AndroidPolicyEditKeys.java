package io.github.mymayankyadav.lemma.gateway.keys;

import android.app.Activity;
import android.app.KeyguardManager;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Looper;
import android.security.keystore.KeyInfo;
import android.security.keystore.KeyProperties;
import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.function.BooleanSupplier;

/** One app-lock operation over a policy edit using the enrolled A5 rules key. */
public final class AndroidPolicyEditKeys {
    private static final int KEY_AUTH = KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL;
    private static final int PROMPT_AUTH = BiometricManager.Authenticators.BIOMETRIC_STRONG
        | BiometricManager.Authenticators.DEVICE_CREDENTIAL;

    private AndroidPolicyEditKeys() {}

    public static void authenticateAndSign(Activity activity, PolicyEditStatement statement,
        CancellationSignal cancellation, BooleanSupplier current, AndroidDeviceKeys.RulesResult result) {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Call from the main thread");
        if (Build.VERSION.SDK_INT < 30) {
            result.refused();
            return;
        }
        BooleanSupplier maySign = () -> maySign(activity, statement, cancellation, current);
        if (!maySign.getAsBoolean()) {
            result.refused();
            return;
        }

        SigningOperation operation;
        BiometricPrompt prompt;
        try {
            BiometricManager biometrics = activity.getSystemService(BiometricManager.class);
            if (biometrics == null || biometrics.canAuthenticate(PROMPT_AUTH) != BiometricManager.BIOMETRIC_SUCCESS) {
                result.refused();
                return;
            }
            operation = existingRulesKey(statement.keyId());
            String target = (statement.targetKind() == PolicyEditStatement.TargetKind.SITE ? "Site " : "Group ")
                + statement.target();
            String scope = statement.scope() == PolicyEditStatement.Scope.PERMANENT ? "Permanent" : "Session";
            prompt = new BiometricPrompt.Builder(activity)
                .setTitle("Authorize a looser browser rule")
                .setSubtitle(target)
                .setDescription(scope + " · " + statement.action().wireName() + " · "
                    + statement.from().wireName() + " → " + statement.to().wireName())
                .setAllowedAuthenticators(PROMPT_AUTH)
                .build();
        } catch (GeneralSecurityException | IOException | RuntimeException failure) {
            result.refused();
            return;
        }

        byte[] signingBytes = statement.signingBytes();
        Signature signature = operation.signature();
        var callback = new BiometricPrompt.AuthenticationCallback() {
            private boolean finished;

            @Override
            public void onAuthenticationError(int errorCode, CharSequence error) {
                refuse();
            }

            @Override
            public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult authentication) {
                if (finished) return;
                var crypto = authentication.getCryptoObject();
                if (crypto == null || crypto.getSignature() != signature || !maySign.getAsBoolean()) {
                    refuse();
                    return;
                }
                byte[] signed;
                try {
                    signature.update(signingBytes);
                    signed = signature.sign();
                } catch (GeneralSecurityException | RuntimeException failure) {
                    refuse();
                    return;
                }
                if (!LocalKeyRegistration.verifySignature(operation.publicKey(), signingBytes, signed)
                    || !maySign.getAsBoolean()) {
                    refuse();
                    return;
                }
                finished = true;
                result.signed(Base64.getEncoder().encodeToString(signed));
            }

            void refuse() {
                if (finished) return;
                finished = true;
                result.refused();
            }
        };
        try {
            if (!maySign.getAsBoolean()) {
                callback.refuse();
                return;
            }
            prompt.authenticate(new BiometricPrompt.CryptoObject(signature), cancellation, activity.getMainExecutor(), callback);
        } catch (RuntimeException failure) {
            callback.refuse();
            return;
        }
        if (cancellation.isCanceled()) callback.refuse();
    }

    private static boolean maySign(Activity activity, PolicyEditStatement statement, CancellationSignal cancellation,
        BooleanSupplier current) {
        if (cancellation.isCanceled() || activity.isFinishing() || activity.isDestroyed()) return false;
        try {
            KeyguardManager keyguard = activity.getSystemService(KeyguardManager.class);
            return keyguard != null && keyguard.isDeviceSecure() && current.getAsBoolean()
                && !cancellation.isCanceled() && statement.isCurrent(Instant.now().getEpochSecond());
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.R)
    private static SigningOperation existingRulesKey(String keyId) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance(AndroidDeviceKeys.KEYSTORE);
        store.load(null);
        String alias = AndroidDeviceKeys.RULES_ALIAS;
        var certificate = store.getCertificate(alias);
        if (certificate == null) throw new InvalidKeyException("The A5 rules key is not enrolled");
        ECPublicKey publicKey = LocalKeyRegistration.decodePublicKey(certificate.getPublicKey().getEncoded());
        if (!keyId.equals(LocalKeyRegistration.keyId(publicKey.getEncoded()))) {
            throw new InvalidKeyException("Policy statement names a different signing key");
        }
        if (!(store.getKey(alias, null) instanceof PrivateKey key) || key.getEncoded() != null || key.getFormat() != null) {
            throw new InvalidKeyException("Expected a non-exportable Android Keystore key");
        }
        KeyFactory factory = KeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_EC, AndroidDeviceKeys.KEYSTORE);
        KeyInfo info = factory.getKeySpec(key, KeyInfo.class);
        int timeout = info.getUserAuthenticationValidityDurationSeconds();
        // As in A5, both values encode per-use authentication across Keystore implementations.
        if (!alias.equals(info.getKeystoreAlias()) || info.getOrigin() != KeyProperties.ORIGIN_GENERATED
            || info.getKeySize() != 256 || info.getPurposes() != KeyProperties.PURPOSE_SIGN
            || !Arrays.equals(info.getDigests(), new String[]{KeyProperties.DIGEST_SHA256})
            || !info.isUserAuthenticationRequired() || (timeout != -1 && timeout != 0)
            || info.getUserAuthenticationType() != KEY_AUTH || info.isUserAuthenticationValidWhileOnBody()) {
            throw new InvalidKeyException("Expected the A5 per-use rules key policy");
        }
        Signature signature = Signature.getInstance(LocalKeyRegistration.SIGNATURE);
        signature.initSign(key);
        return new SigningOperation(publicKey, signature);
    }

    private record SigningOperation(ECPublicKey publicKey, Signature signature) {}
}
