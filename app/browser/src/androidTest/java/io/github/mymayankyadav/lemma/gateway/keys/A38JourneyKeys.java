package io.github.mymayankyadav.lemma.gateway.keys;

import android.content.Context;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

/** Only the enrollment server is local. Both signing keys are owned by Android Keystore in the test APK. */
public final class A38JourneyKeys {
    private final AndroidDeviceKeys deviceKeys;
    private final DeviceKeyGateway.Registration device;
    public final ApprovalKeyGateway.Registration approval;

    public A38JourneyKeys(Context context, UUID owner, UUID phone) throws Exception {
        if (!context.getPackageName().equals("io.github.mymayankyadav.lemma.browser.test"))
            throw new IllegalStateException("Test application required");
        deviceKeys = new AndroidDeviceKeys(context, true);
        var registrations = new DeviceKeyGateway.RegistrationClient() {
            @Override public UUID register(UUID account, String token, String key, String label) {
                if (!owner.equals(account)) throw new AssertionError("Wrong account");
                return phone;
            }
            @Override public UUID registerApproval(UUID account, String token, UUID id, String key,
                    String approvalKey, long revision) {
                if (!owner.equals(account) || !phone.equals(id) || key.equals(approvalKey) || revision < 1)
                    throw new AssertionError("Invalid enrollment");
                return UUID.randomUUID();
            }
        };
        var devices = new DeviceKeyGateway(true, deviceKeys, registrations);
        device = devices.register(owner, "fixture", "Test device");
        approval = new ApprovalKeyGateway(context, devices, true).enroll(device, "fixture");
    }

    /** Independently encode the protocol payload, then check the production device frame and registered public key. */
    public byte[] sign(UUID id, String body) throws Exception {
        var domain = "lemma.drive-device.v1\0".getBytes(StandardCharsets.US_ASCII);
        var digest = MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8));
        var payload = ByteBuffer.allocate(domain.length + 48 + 1 + digest.length).put(domain);
        for (UUID value : new UUID[] {device.accountId(), device.deviceId(), id})
            payload.putLong(value.getMostSignificantBits()).putLong(value.getLeastSignificantBits());
        return deviceKeys.signDeviceResult(payload.put((byte) 0).put(digest).array());
    }

    public boolean verifies(UUID owner, UUID phone, UUID id, String body, byte[] signature) throws Exception {
        return owner.equals(device.accountId()) && phone.equals(device.deviceId()) &&
            LocalKeyRegistration.verifySignature(AppDevicePublicKey.decode(device.deviceKey()),
                DriveDeviceSigner.deviceFrame(DriveDeviceSigner.Channel.TASK, owner, phone, id, body), signature);
    }
}
