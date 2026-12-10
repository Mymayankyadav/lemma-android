package io.github.mymayankyadav.lemma.gateway.keys;

import android.app.Activity;
import android.content.Context;
import android.os.Build;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.interfaces.ECPublicKey;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executor;

/** Enrollment and signing for the device's separate browser approval key. */
public final class ApprovalKeyGateway {
    public static final class Registration {
        private final ApprovalKeyGateway gateway;
        private final UUID accountId;
        private final UUID deviceId;
        private final UUID approvalRegistrationId;
        private final long revision;
        private final ECPublicKey publicKey;
        private final String keyId;

        private Registration(ApprovalKeyGateway gateway, DeviceKeyGateway.Registration device,
                ApprovalEnrollment.Receipt receipt, ECPublicKey publicKey) throws GeneralSecurityException {
            this.gateway = gateway;
            accountId = device.accountId();
            deviceId = device.deviceId();
            approvalRegistrationId = receipt.enrollmentId();
            revision = receipt.revision();
            this.publicKey = publicKey;
            keyId = LocalKeyRegistration.keyId(publicKey.getEncoded());
        }

        public UUID accountId() { return accountId; }
        public UUID deviceId() { return deviceId; }
        public UUID approvalRegistrationId() { return approvalRegistrationId; }
        public long revision() { return revision; }
        public byte[] publicKeySpki() { return publicKey.getEncoded(); }
        public String keyId() { return keyId; }
        public boolean verifies(byte[] bytes, byte[] signature) {
            return LocalKeyRegistration.verifySignature(publicKey, bytes, signature);
        }
        ECPublicKey publicKey() { return publicKey; }
    }

    private final DeviceKeyGateway devices;
    private final AndroidApprovalKeys keys;
    private final boolean enabled;

    public ApprovalKeyGateway(Context context, DeviceKeyGateway devices) {
        this(context, devices, false);
    }

    public ApprovalKeyGateway(Context context, DeviceKeyGateway devices, boolean enabled) {
        this.devices = Objects.requireNonNull(devices, "devices");
        keys = new AndroidApprovalKeys(context);
        this.enabled = enabled;
    }

    /** Call on a worker with the active signed-in account and its A5 registration. Retries reuse the key. */
    public Registration enroll(DeviceKeyGateway.Registration device, String accessToken)
            throws GeneralSecurityException, IOException {
        return enroll(device, accessToken, false);
    }

    /** Call on a worker after the owner chooses to re-enroll. An invalidated key is replaced before registration. */
    public Registration reenroll(DeviceKeyGateway.Registration device, String accessToken)
            throws GeneralSecurityException, IOException {
        return enroll(device, accessToken, true);
    }

    private Registration enroll(DeviceKeyGateway.Registration device, String accessToken, boolean replace)
            throws GeneralSecurityException, IOException {
        requireEnabled();
        devices.requireCurrentRegistration(device);
        ECPublicKey publicKey = keys.enroll(replace);
        var receipt = new ApprovalEnrollment(keys.storageDirectory(), devices).register(device, accessToken,
            publicKey.getEncoded(), () -> keys.requireCurrent(publicKey));
        return new Registration(this, device, receipt, publicKey);
    }

    /** The worker executor performs Keystore operations. Invoke the returned signer from the main thread. */
    public ApprovalSigner signer(Activity activity, Registration registration, Executor worker) {
        requireEnabled();
        if (registration == null || registration.gateway != this) {
            throw new IllegalArgumentException("Expected an approval key registered by this gateway");
        }
        return new AndroidApprovalSigner(Objects.requireNonNull(activity, "activity"), keys, registration,
            Objects.requireNonNull(worker, "worker"));
    }

    private void requireEnabled() {
        if (!enabled) throw new IllegalStateException("Approval keys are disabled");
        if (Build.VERSION.SDK_INT < 30) throw new UnsupportedOperationException("Approval keys require Android 11");
    }
}
