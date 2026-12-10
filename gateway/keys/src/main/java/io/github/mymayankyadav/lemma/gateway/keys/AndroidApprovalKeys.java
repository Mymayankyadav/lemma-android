package io.github.mymayankyadav.lemma.gateway.keys;

import android.app.KeyguardManager;
import android.content.Context;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.InvalidAlgorithmParameterException;
import java.security.InvalidKeyException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.util.Objects;

/** Owns the approval alias and its biometric enrollment guard. All operations run on a worker. */
final class AndroidApprovalKeys {
    static final String APPROVAL_ALIAS = "lemma.a18.local.v1.approval";
    static final String GUARD_ALIAS = "lemma.a18.local.v1.enrollment-guard";
    private static final String PROBE_ALIAS = "lemma.a18.local.v1.enrollment-probe";
    private static final String NO_BIOMETRIC_SIDS =
        "At least one biometric must be enrolled to create keys requiring user authentication for every use";
    static final int BIOMETRIC = KeyProperties.AUTH_BIOMETRIC_STRONG;
    static final int CREDENTIAL = KeyProperties.AUTH_DEVICE_CREDENTIAL;
    private static final Object KEY_LOCK = new Object();

    private final Context context;

    AndroidApprovalKeys(Context context) {
        this.context = Objects.requireNonNull(context, "context").getApplicationContext();
    }

    private record KeyMaterial(PrivateKey privateKey, ECPublicKey publicKey) {}

    record Operation(Signature signature, ECPublicKey publicKey) implements AutoCloseable {
        @Override public void close() {
            // Reinitializing the provider releases an unfinished Keystore signing operation.
            try {
                signature.initVerify(publicKey);
            } catch (InvalidKeyException | RuntimeException ignored) {
                // This is cleanup of a detached operation. No proof is derived from it again.
            }
        }
    }

    ECPublicKey enroll(boolean replaceInvalidated) throws GeneralSecurityException {
        return locked(store -> {
            Path marker = enrollmentMarker();
            if (Files.exists(marker)) {
                try (var operation = openOperation(store, currentKey(store))) {
                    return operation.publicKey();
                } catch (ApprovalEnrollmentRequiredException e) {
                    if (!replaceInvalidated) throw e;
                }
            }
            if (!hasSecureLock()) throw new InvalidKeyException("Approval keys require a secure device lock");
            boolean strongBiometrics = needsGuard(store, false);
            if (!Files.exists(marker)) Files.createFile(marker);
            // The marker survives a deleted alias or an interrupted enrollment. A later retry is explicit.
            store.deleteEntry(APPROVAL_ALIAS);
            store.deleteEntry(GUARD_ALIAS);
            if (strongBiometrics) AndroidDeviceKeys.generateSigningKey(context, store, GUARD_ALIAS, BIOMETRIC);
            AndroidDeviceKeys.generateSigningKey(context, store, APPROVAL_ALIAS,
                strongBiometrics ? BIOMETRIC | CREDENTIAL : CREDENTIAL);
            try (var operation = openOperation(store, currentKey(store))) {
                return operation.publicKey();
            }
        });
    }

    void requireCurrent(ECPublicKey expected) throws GeneralSecurityException {
        try (var operation = prepare(expected)) {
            // A public certificate can remain after the underlying signing key becomes invalid.
        }
    }

    Operation prepare(ECPublicKey expected) throws GeneralSecurityException {
        return locked(store -> openOperation(store, requireCurrent(store, expected)));
    }

    private static Operation openOperation(KeyStore store, KeyMaterial key) throws GeneralSecurityException {
        try {
            var signature = Signature.getInstance(LocalKeyRegistration.SIGNATURE);
            signature.initSign(key.privateKey());
            return new Operation(signature, key.publicKey());
        } catch (KeyPermanentlyInvalidatedException e) {
            throw invalidate(store);
        }
    }

    byte[] sign(Operation operation, byte[] message) throws GeneralSecurityException {
        return locked(store -> {
            requireCurrent(store, operation.publicKey());
            operation.signature().update(message);
            byte[] result = operation.signature().sign();
            requireCurrent(store, operation.publicKey());
            if (!LocalKeyRegistration.verifySignature(operation.publicKey(), message, result)) {
                throw new InvalidKeyException("Approval signature does not match the enrolled key");
            }
            return result;
        });
    }

    private KeyMaterial requireCurrent(KeyStore store, ECPublicKey expected) throws GeneralSecurityException {
        if (!Files.exists(enrollmentMarker())) throw new ApprovalEnrollmentRequiredException();
        KeyMaterial key = currentKey(store);
        if (!key.publicKey().equals(expected)) throw new ApprovalEnrollmentRequiredException();
        return key;
    }

    private KeyMaterial currentKey(KeyStore store) throws GeneralSecurityException {
        if (!store.containsAlias(APPROVAL_ALIAS)) throw new ApprovalEnrollmentRequiredException();
        if (!hasSecureLock()) throw invalidate(store);
        boolean guarded = store.containsAlias(GUARD_ALIAS);
        if (guarded != needsGuard(store, guarded)) throw invalidate(store);
        var key = AndroidDeviceKeys.loadPrivateKey(store, APPROVAL_ALIAS);
        try {
            AndroidDeviceKeys.checkedSigningKey(key, APPROVAL_ALIAS, guarded ? BIOMETRIC | CREDENTIAL : CREDENTIAL);
        } catch (InvalidKeyException e) {
            throw invalidate(store);
        }
        try {
            if (guarded) checkBiometricGuard(store);
            return new KeyMaterial(key, AndroidDeviceKeys.loadPublicKey(store, APPROVAL_ALIAS));
        } catch (KeyPermanentlyInvalidatedException e) {
            throw invalidate(store);
        }
    }

    private static void checkBiometricGuard(KeyStore store) throws GeneralSecurityException {
        // Android binds a key that allows credentials to the lock credential SID. The
        // biometric-only guard is bound to the enrolled strong authenticator SIDs instead.
        var key = AndroidDeviceKeys.loadPrivateKey(store, GUARD_ALIAS);
        AndroidDeviceKeys.checkedSigningKey(key, GUARD_ALIAS, BIOMETRIC);
        var publicKey = AndroidDeviceKeys.loadPublicKey(store, GUARD_ALIAS);
        try (var guard = new Operation(Signature.getInstance(LocalKeyRegistration.SIGNATURE), publicKey)) {
            guard.signature().initSign(key);
        }
    }

    private static ApprovalEnrollmentRequiredException invalidate(KeyStore store) throws GeneralSecurityException {
        store.deleteEntry(APPROVAL_ALIAS);
        return new ApprovalEnrollmentRequiredException();
    }

    private boolean hasSecureLock() throws InvalidKeyException {
        var keyguard = context.getSystemService(KeyguardManager.class);
        if (keyguard == null) throw new InvalidKeyException("Device lock state is unavailable");
        return keyguard.isDeviceSecure();
    }

    private boolean needsGuard(KeyStore store, boolean guarded) throws GeneralSecurityException {
        var manager = context.getSystemService(BiometricManager.class);
        if (manager == null) throw new InvalidKeyException("Biometric enrollment state is unavailable");
        return needsGuard(manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG), guarded,
            Build.VERSION.SDK_INT, () -> probeEnrollment(store));
    }

    static boolean needsGuard(int status, boolean guarded, int sdk, EnrollmentProbe probe)
            throws GeneralSecurityException {
        // An unused sensor can report NONE_ENROLLED while another strong sensor is enrolled.
        // On Android 13+ Keystore checks the current SIDs on the existing guard.
        if (guarded && sdk >= 33) return true;
        // Lockout and app opt-out still indicate an enrolled strong biometric.
        // Android can route the prompt to the device credential while the guard protects enrollment.
        if (status == BiometricManager.BIOMETRIC_SUCCESS
                || status == BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT
                || status == BiometricManager.BIOMETRIC_ERROR_NOT_ENABLED_FOR_APPS) return true;
        // Legacy guard checks can accept an empty SID list. An unguarded key also needs
        // this probe to detect a first enrollment on a currently unavailable sensor.
        if (probe.hasEnrollment()) return true;
        // A legacy guard with no remaining biometric SID must be retired even during a sensor outage.
        if (guarded && status == BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE) return false;
        if (status == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED
                || status == BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE
                || status == BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED) return false;
        throw new InvalidKeyException("Strong biometric enrollment state is unavailable");
    }

    @FunctionalInterface
    interface EnrollmentProbe {
        boolean hasEnrollment() throws GeneralSecurityException;
    }

    private boolean probeEnrollment(KeyStore store) throws GeneralSecurityException {
        store.deleteEntry(PROBE_ALIAS);
        try {
            AndroidDeviceKeys.generateSigningKey(context, store, PROBE_ALIAS, BIOMETRIC);
            return true;
        } catch (InvalidAlgorithmParameterException | IllegalStateException e) {
            // AOSP wraps the no-SID error during key initialization.
            Throwable cause = e instanceof InvalidAlgorithmParameterException ? e.getCause() : e;
            if (cause instanceof IllegalStateException && NO_BIOMETRIC_SIDS.equals(cause.getMessage())) return false;
            throw new InvalidKeyException("Could not confirm a current strong biometric enrollment", e);
        } finally {
            store.deleteEntry(PROBE_ALIAS);
        }
    }

    Path storageDirectory() {
        return context.getNoBackupFilesDir().toPath();
    }

    private Path enrollmentMarker() {
        return storageDirectory().resolve("lemma.a18.approval.enrolled");
    }

    @FunctionalInterface
    private interface LockedOperation<T> {
        T run(KeyStore store) throws GeneralSecurityException, IOException;
    }

    private <T> T locked(LockedOperation<T> operation) throws GeneralSecurityException {
        synchronized (KEY_LOCK) {
            var path = storageDirectory().resolve("lemma.a18.approval.lock");
            try (var channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    var lock = channel.lock()) {
                return operation.run(AndroidDeviceKeys.openStore());
            } catch (IOException e) {
                throw new GeneralSecurityException("Could not access approval key enrollment", e);
            }
        }
    }
}
