package io.github.mymayankyadav.lemma.gateway.keys;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Looper;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyInfo;
import android.security.keystore.KeyProperties;
import android.security.keystore.StrongBoxUnavailableException;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.Objects;

import static io.github.mymayankyadav.lemma.gateway.keys.LocalKeyRegistration.Purpose.DEVICE_RESULT;
import static io.github.mymayankyadav.lemma.gateway.keys.LocalKeyRegistration.Purpose.RULES;

/** Local key operations for the offline A5 prototype. No application flow calls this class. */
public final class AndroidDeviceKeys {
    static final String KEYSTORE = "AndroidKeyStore";
    static final String DEVICE_ALIAS = "lemma.a5.local.v1.device-result";
    static final String RULES_ALIAS = "lemma.a5.local.v1.rules";
    private static final Object KEY_LOCK = new Object();
    private static final int KEY_AUTH = KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL;
    private static final int PROMPT_AUTH = BiometricManager.Authenticators.BIOMETRIC_STRONG
        | BiometricManager.Authenticators.DEVICE_CREDENTIAL;

    private final Context context;

    public AndroidDeviceKeys(Context context) {
        if (Build.VERSION.SDK_INT < 30) throw new UnsupportedOperationException("A5 keys require Android 11");
        this.context = Objects.requireNonNull(context, "context").getApplicationContext();
    }

    public enum SecurityLevel {
        SOFTWARE, TRUSTED_ENVIRONMENT, STRONGBOX, UNKNOWN
    }

    public record PublicKeyInfo(byte[] spki, SecurityLevel securityLevel, boolean hardwareEnforcedAuthentication) {
        public PublicKeyInfo {
            spki = spki.clone();
        }

        @Override
        public byte[] spki() {
            return spki.clone();
        }
    }

    /** Invoked on the main thread. Refusal never carries a signature. */
    public interface RulesResult {
        void signed(byte[] signature);
        void refused();
    }

    public PublicKeyInfo ensureDeviceKey() throws GeneralSecurityException {
        synchronized (KEY_LOCK) {
            var store = openStore();
            if (!store.containsAlias(DEVICE_ALIAS)) {
                boolean strongBox = context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE);
                if (strongBox) {
                    try {
                        generate(DEVICE_ALIAS, true);
                    } catch (StrongBoxUnavailableException e) {
                        if (store.containsAlias(DEVICE_ALIAS)) throw e;
                        generate(DEVICE_ALIAS, false);
                    }
                } else {
                    generate(DEVICE_ALIAS, false);
                }
            }
            return describe(store, DEVICE_ALIAS);
        }
    }

    public PublicKeyInfo ensureRulesKey() throws GeneralSecurityException {
        synchronized (KEY_LOCK) {
            requireSecureLock();
            var store = openStore();
            if (!store.containsAlias(RULES_ALIAS)) generate(RULES_ALIAS, false);
            return describe(store, RULES_ALIAS);
        }
    }

    public byte[] signDeviceResult(byte[] payload) throws GeneralSecurityException {
        var message = LocalKeyRegistration.message(DEVICE_RESULT, payload);
        var store = openStore();
        var signer = createSigner(store, DEVICE_ALIAS);
        signer.update(message);
        return signer.sign();
    }

    /** One platform authentication authorizes one signature over these exact bytes. */
    public void authenticateAndSignRules(Activity activity, byte[] payload, CancellationSignal cancellation,
            RulesResult result) {
        Objects.requireNonNull(activity, "activity");
        Objects.requireNonNull(cancellation, "cancellation");
        Objects.requireNonNull(result, "result");
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Call from the main thread");
        byte[] message = LocalKeyRegistration.message(RULES, payload);
        if (cannotContinue(activity, cancellation)) {
            result.refused();
            return;
        }
        try {
            var biometrics = activity.getSystemService(BiometricManager.class);
            if (biometrics == null || biometrics.canAuthenticate(PROMPT_AUTH) != BiometricManager.BIOMETRIC_SUCCESS) {
                throw new InvalidKeyException("No eligible rules authenticator is available");
            }
            var signer = createSigner(openStore(), RULES_ALIAS);
            var prompt = new BiometricPrompt.Builder(activity)
                .setTitle("Sign local rules")
                .setDescription("Confirm this local rules signature")
                .setAllowedAuthenticators(PROMPT_AUTH)
                .build();
            prompt.authenticate(new BiometricPrompt.CryptoObject(signer), cancellation, activity.getMainExecutor(),
                new BiometricPrompt.AuthenticationCallback() {
                    private boolean finished;

                    @Override
                    public void onAuthenticationError(int errorCode, CharSequence errString) {
                        if (finished) return;
                        finished = true;
                        result.refused();
                    }

                    @Override
                    public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult authentication) {
                        if (finished) return;
                        finished = true;
                        var crypto = authentication.getCryptoObject();
                        if (crypto == null || crypto.getSignature() != signer || cannotContinue(activity, cancellation)) {
                            result.refused();
                            return;
                        }
                        byte[] signature;
                        try {
                            signer.update(message);
                            signature = signer.sign();
                        } catch (GeneralSecurityException | RuntimeException e) {
                            result.refused();
                            return;
                        }
                        if (cannotContinue(activity, cancellation)) {
                            result.refused();
                            return;
                        }
                        result.signed(signature);
                    }
                });
        } catch (GeneralSecurityException | RuntimeException e) {
            result.refused();
        }
    }

    private boolean cannotContinue(Activity activity, CancellationSignal cancellation) {
        return cancellation.isCanceled() || activity.isFinishing() || activity.isDestroyed() || !hasSecureLock();
    }

    private boolean hasSecureLock() {
        var keyguard = context.getSystemService(KeyguardManager.class);
        return keyguard != null && keyguard.isDeviceSecure();
    }

    private void requireSecureLock() throws InvalidKeyException {
        if (!hasSecureLock()) throw new InvalidKeyException("Rules signing requires a secure device lock");
    }

    private static KeyStore openStore() throws GeneralSecurityException {
        var store = KeyStore.getInstance(KEYSTORE);
        try {
            store.load(null);
        } catch (IOException e) {
            throw new GeneralSecurityException("Could not load Android Keystore", e);
        }
        return store;
    }

    private static void generate(String alias, boolean strongBox) throws GeneralSecurityException {
        var spec = new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256);
        if (strongBox) spec.setIsStrongBoxBacked(true);
        if (RULES_ALIAS.equals(alias)) {
            spec.setUserAuthenticationRequired(true).setUserAuthenticationParameters(0, KEY_AUTH);
        }
        var generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE);
        generator.initialize(spec.build());
        generator.generateKeyPair();
    }

    private static Signature createSigner(KeyStore store, String alias) throws GeneralSecurityException {
        var key = loadPrivateKey(store, alias);
        checkedKeyInfo(key, alias);
        var signer = Signature.getInstance(LocalKeyRegistration.SIGNATURE);
        signer.initSign(key);
        return signer;
    }

    private static PrivateKey loadPrivateKey(KeyStore store, String alias) throws GeneralSecurityException {
        if (!(store.getKey(alias, null) instanceof PrivateKey key) || key.getEncoded() != null || key.getFormat() != null) {
            throw new InvalidKeyException("Expected a non-exportable Android Keystore key");
        }
        return key;
    }

    private static KeyInfo checkedKeyInfo(PrivateKey key, String alias) throws GeneralSecurityException {
        var factory = KeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE);
        var info = factory.getKeySpec(key, KeyInfo.class);
        boolean rules = RULES_ALIAS.equals(alias);
        if (!alias.equals(info.getKeystoreAlias()) || info.getOrigin() != KeyProperties.ORIGIN_GENERATED
                || info.getKeySize() != 256 || info.getPurposes() != KeyProperties.PURPOSE_SIGN
                || !Arrays.equals(info.getDigests(), new String[]{KeyProperties.DIGEST_SHA256})
                || info.isUserAuthenticationRequired() != rules) {
            throw new InvalidKeyException("Unexpected Android Keystore key policy");
        }
        if (rules) {
            int timeout = info.getUserAuthenticationValidityDurationSeconds();
            // KeyInfo documents -1 for per-use keys. Keystore2 also returns 0 for the absent timeout tag.
            if ((timeout != -1 && timeout != 0) || info.getUserAuthenticationType() != KEY_AUTH) {
                throw new InvalidKeyException("Rules key must require strong biometric or device credential for each use");
            }
        }
        return info;
    }

    private static PublicKeyInfo describe(KeyStore store, String alias) throws GeneralSecurityException {
        var info = checkedKeyInfo(loadPrivateKey(store, alias), alias);
        var certificate = store.getCertificate(alias);
        if (certificate == null) throw new InvalidKeyException("Missing Android Keystore public certificate");
        byte[] spki = certificate.getPublicKey().getEncoded();
        LocalKeyRegistration.decodePublicKey(spki);
        var level = SecurityLevel.UNKNOWN;
        if (Build.VERSION.SDK_INT >= 31) {
            level = switch (info.getSecurityLevel()) {
                case KeyProperties.SECURITY_LEVEL_SOFTWARE -> SecurityLevel.SOFTWARE;
                case KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> SecurityLevel.TRUSTED_ENVIRONMENT;
                case KeyProperties.SECURITY_LEVEL_STRONGBOX -> SecurityLevel.STRONGBOX;
                default -> SecurityLevel.UNKNOWN;
            };
        }
        return new PublicKeyInfo(spki, level, info.isUserAuthenticationRequirementEnforcedBySecureHardware());
    }
}
