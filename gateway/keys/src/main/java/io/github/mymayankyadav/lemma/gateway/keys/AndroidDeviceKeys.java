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
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

import static io.github.mymayankyadav.lemma.gateway.keys.LocalKeyRegistration.Purpose.DEVICE_RESULT;

/** Android Keystore operations enabled explicitly by the gateway or the native test fixture. */
public final class AndroidDeviceKeys {
    static final String KEYSTORE = "AndroidKeyStore";
    static final String DEVICE_ALIAS = "lemma.a5.local.v1.device-result";
    static final String RULES_ALIAS = "lemma.a5.local.v1.rules";
    private static final Object KEY_LOCK = new Object();
    private static final int KEY_AUTH = KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL;
    private static final int PROMPT_AUTH = BiometricManager.Authenticators.BIOMETRIC_STRONG
        | BiometricManager.Authenticators.DEVICE_CREDENTIAL;

    private final Context context;
    private final boolean enabled;

    public AndroidDeviceKeys(Context context) {
        this(context, false);
    }

    public AndroidDeviceKeys(Context context, boolean enabled) {
        if (enabled && Build.VERSION.SDK_INT < 30) throw new UnsupportedOperationException("A5 keys require Android 11");
        this.context = Objects.requireNonNull(context, "context").getApplicationContext();
        this.enabled = enabled;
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

        /** Identifier to pin with the rules SPKI in B11's trusted phone enrollment. */
        public String keyId() throws GeneralSecurityException {
            return LocalKeyRegistration.keyId(spki);
        }
    }

    /** Invoked on the main thread. Refusal never carries a signature. */
    public interface RulesResult {
        void signed(String signatureBase64);
        void refused();
    }

    public PublicKeyInfo ensureDeviceKey() throws GeneralSecurityException {
        return ensureKey(DEVICE_ALIAS);
    }

    public PublicKeyInfo ensureRulesKey() throws GeneralSecurityException {
        return ensureKey(RULES_ALIAS);
    }

    private PublicKeyInfo ensureKey(String alias) throws GeneralSecurityException {
        requireEnabled();
        synchronized (KEY_LOCK) {
            // The file lock also protects the shared Keystore aliases if the app has multiple processes.
            var lockPath = context.getNoBackupFilesDir().toPath().resolve("lemma.a5.keys.lock");
            try (var channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    var lock = channel.lock()) {
                boolean rules = RULES_ALIAS.equals(alias);
                if (rules) requireSecureLock();
                var store = openStore();
                if (!store.containsAlias(alias)) generateSigningKey(context, store, alias, rules ? KEY_AUTH : 0);
                var publicKey = describe(store, alias);
                if (rules) requireSecureLock();
                return publicKey;
            } catch (IOException e) {
                throw new GeneralSecurityException("Could not lock Android Keystore setup", e);
            }
        }
    }

    static void generateSigningKey(Context context, KeyStore store, String alias, int authentication)
            throws GeneralSecurityException {
        if (context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)) {
            try {
                generate(alias, authentication, true);
                return;
            } catch (StrongBoxUnavailableException e) {
                if (store.containsAlias(alias)) throw e;
            }
        }
        generate(alias, authentication, false);
    }

    byte[] signDeviceResult(byte[] payload) throws GeneralSecurityException {
        requireEnabled();
        var message = LocalKeyRegistration.message(DEVICE_RESULT, payload);
        var store = openStore();
        var signer = createSigner(store, DEVICE_ALIAS);
        signer.update(message);
        return signer.sign();
    }

    /** One platform authentication authorizes one B11 signature over this immutable statement. */
    public void authenticateAndSignRules(Activity activity, RulesRelaxationStatement statement, CancellationSignal cancellation,
            RulesResult result) {
        Objects.requireNonNull(activity, "activity");
        Objects.requireNonNull(statement, "statement");
        Objects.requireNonNull(cancellation, "cancellation");
        Objects.requireNonNull(result, "result");
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Call from the main thread");
        if (!enabled || cannotContinue(activity, statement, cancellation)) {
            result.refused();
            return;
        }
        byte[] message = statement.signingBytes();
        Signature signer;
        ECPublicKey publicKey;
        BiometricPrompt prompt;
        try {
            var biometrics = activity.getSystemService(BiometricManager.class);
            if (biometrics == null || biometrics.canAuthenticate(PROMPT_AUTH) != BiometricManager.BIOMETRIC_SUCCESS) {
                throw new InvalidKeyException("No eligible rules authenticator is available");
            }
            var store = openStore();
            publicKey = loadPublicKey(store, RULES_ALIAS);
            if (!statement.keyId().equals(LocalKeyRegistration.keyId(publicKey.getEncoded()))) {
                throw new InvalidKeyException("Rules statement names a different signing key");
            }
            signer = createSigner(store, RULES_ALIAS);
            prompt = new BiometricPrompt.Builder(activity)
                .setTitle("Authorize a browser rules exception")
                .setSubtitle(statement.origin())
                .setDescription(statement.action().wireName() + " · " + statement.from().wireName()
                    + " → " + statement.to().wireName())
                .setAllowedAuthenticators(PROMPT_AUTH)
                .build();
        } catch (GeneralSecurityException | RuntimeException e) {
            result.refused();
            return;
        }
        var callback = new BiometricPrompt.AuthenticationCallback() {
            private boolean finished;

            @Override
            public void onAuthenticationError(int errorCode, CharSequence errString) {
                refuse();
            }

            void refuse() {
                if (finished) return;
                finished = true;
                result.refused();
            }

            @Override
            public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult authentication) {
                if (finished) return;
                var crypto = authentication.getCryptoObject();
                if (crypto == null || crypto.getSignature() != signer || cannotContinue(activity, statement, cancellation)) {
                    refuse();
                    return;
                }
                byte[] signature;
                try {
                    signer.update(message);
                    signature = signer.sign();
                } catch (GeneralSecurityException | RuntimeException e) {
                    refuse();
                    return;
                }
                if (!LocalKeyRegistration.verifySignature(publicKey, message, signature)
                        || cannotContinue(activity, statement, cancellation)) {
                    refuse();
                    return;
                }
                finished = true;
                result.signed(Base64.getEncoder().encodeToString(signature));
            }
        };
        try {
            prompt.authenticate(new BiometricPrompt.CryptoObject(signer), cancellation, activity.getMainExecutor(), callback);
        } catch (RuntimeException e) {
            callback.refuse();
            return;
        }
        // The platform can return without a callback if cancellation won during prompt setup.
        if (cancellation.isCanceled()) callback.refuse();
    }

    private boolean cannotContinue(Activity activity, RulesRelaxationStatement statement, CancellationSignal cancellation) {
        return cancellation.isCanceled() || activity.isFinishing() || activity.isDestroyed() || !hasSecureLock()
            || !statement.isCurrent(Instant.now().getEpochSecond());
    }

    private void requireEnabled() throws InvalidKeyException {
        if (!enabled) throw new InvalidKeyException("A5 key operations are disabled");
    }

    private boolean hasSecureLock() {
        var keyguard = context.getSystemService(KeyguardManager.class);
        return keyguard != null && keyguard.isDeviceSecure();
    }

    private void requireSecureLock() throws InvalidKeyException {
        if (!hasSecureLock()) throw new InvalidKeyException("Rules signing requires a secure device lock");
    }

    static KeyStore openStore() throws GeneralSecurityException {
        var store = KeyStore.getInstance(KEYSTORE);
        try {
            store.load(null);
        } catch (IOException e) {
            throw new GeneralSecurityException("Could not load Android Keystore", e);
        }
        return store;
    }

    private static void generate(String alias, int authentication, boolean strongBox) throws GeneralSecurityException {
        var spec = new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256);
        if (strongBox) spec.setIsStrongBoxBacked(true);
        if (authentication != 0) {
            spec.setUserAuthenticationRequired(true).setUserAuthenticationParameters(0, authentication);
            if (authentication == KeyProperties.AUTH_BIOMETRIC_STRONG) {
                spec.setInvalidatedByBiometricEnrollment(true);
            }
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

    static PrivateKey loadPrivateKey(KeyStore store, String alias) throws GeneralSecurityException {
        if (!(store.getKey(alias, null) instanceof PrivateKey key) || key.getEncoded() != null || key.getFormat() != null) {
            throw new InvalidKeyException("Expected a non-exportable Android Keystore key");
        }
        return key;
    }

    private static KeyInfo checkedKeyInfo(PrivateKey key, String alias) throws GeneralSecurityException {
        return checkedSigningKey(key, alias, RULES_ALIAS.equals(alias) ? KEY_AUTH : 0);
    }

    static KeyInfo checkedSigningKey(PrivateKey key, String alias, int authentication) throws GeneralSecurityException {
        var factory = KeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE);
        var info = factory.getKeySpec(key, KeyInfo.class);
        if (!alias.equals(info.getKeystoreAlias()) || info.getOrigin() != KeyProperties.ORIGIN_GENERATED
                || info.getKeySize() != 256 || info.getPurposes() != KeyProperties.PURPOSE_SIGN
                || !Arrays.equals(info.getDigests(), new String[]{KeyProperties.DIGEST_SHA256})
                || info.isUserAuthenticationRequired() != (authentication != 0)) {
            throw new InvalidKeyException("Unexpected Android Keystore key policy");
        }
        if (authentication != 0) {
            int timeout = info.getUserAuthenticationValidityDurationSeconds();
            // KeyInfo documents -1 for per-use keys. Keystore2 also returns 0 for the absent timeout tag.
            if ((timeout != -1 && timeout != 0) || info.getUserAuthenticationType() != authentication
                    || info.isUserAuthenticationValidWhileOnBody()) {
                throw new InvalidKeyException("Unexpected per-use Android Keystore authentication policy");
            }
        }
        return info;
    }

    private static PublicKeyInfo describe(KeyStore store, String alias) throws GeneralSecurityException {
        var info = checkedKeyInfo(loadPrivateKey(store, alias), alias);
        byte[] spki = loadPublicKey(store, alias).getEncoded();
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

    static ECPublicKey loadPublicKey(KeyStore store, String alias) throws GeneralSecurityException {
        var certificate = store.getCertificate(alias);
        if (certificate == null) throw new InvalidKeyException("Missing Android Keystore public certificate");
        return LocalKeyRegistration.decodePublicKey(certificate.getPublicKey().getEncoded());
    }
}
