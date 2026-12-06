package io.github.mymayankyadav.lemma.gateway.keys;

import android.content.Context;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.util.Objects;
import java.util.UUID;

/** Registers the Android Keystore public key and signs results for that registration. */
public final class DeviceKeyGateway {
    private static final boolean DEFAULT_ENABLED = false;

    @FunctionalInterface
    interface RegistrationClient {
        UUID register(UUID accountId, String accessToken, String deviceKey, String label) throws IOException;

        default UUID registerApproval(UUID accountId, String accessToken, UUID deviceId, String deviceKey,
                String approvalKey, long revision) throws IOException {
            throw new IOException("Approval key registration is unavailable");
        }

        default UUID registerApproval(UUID accountId, String accessToken, UUID deviceId, String deviceKey,
                String approvalKey, long revision, ApprovalKeyCheck current) throws GeneralSecurityException, IOException {
            current.requireCurrent();
            return registerApproval(accountId, accessToken, deviceId, deviceKey, approvalKey, revision);
        }

        default ActiveApproval activeApproval(UUID accountId, String accessToken, UUID deviceId) throws IOException {
            throw new IOException("Approval key registration is unavailable");
        }
    }

    @FunctionalInterface
    interface ApprovalKeyCheck {
        void requireCurrent() throws GeneralSecurityException;
    }

    record ActiveApproval(long revision, String approvalKey) {}

    static final class StaleApprovalEnrollmentException extends IOException {
        StaleApprovalEnrollmentException() {
            super("stale approval enrollment");
        }
    }

    interface KeyOperations {
        byte[] ensurePublicKey() throws GeneralSecurityException;
        byte[] sign(byte[] payload) throws GeneralSecurityException;
    }

    public static final class Registration {
        private final DeviceKeyGateway gateway;
        private final UUID accountId;
        private final UUID deviceId;
        private final String deviceKey;

        private Registration(DeviceKeyGateway gateway, UUID accountId, UUID deviceId, String deviceKey) {
            this.gateway = gateway;
            this.accountId = accountId;
            this.deviceId = deviceId;
            this.deviceKey = deviceKey;
        }

        public UUID accountId() { return accountId; }
        public UUID deviceId() { return deviceId; }
        public String deviceKey() { return deviceKey; }
    }

    private final boolean enabled;
    private final KeyOperations keys;
    private final RegistrationClient registrationClient;

    /** The host must pass its configured Supabase project origin. The feature defaults off. */
    public static DeviceKeyGateway create(Context context, URI projectOrigin, String publishableKey) {
        return create(context, projectOrigin, publishableKey, DEFAULT_ENABLED);
    }

    public static DeviceKeyGateway create(Context context, URI projectOrigin, String publishableKey, boolean enabled) {
        return new DeviceKeyGateway(enabled, new AndroidDeviceKeys(context, enabled),
            new SupabaseAppDevices(projectOrigin, publishableKey));
    }

    DeviceKeyGateway(boolean enabled, AndroidDeviceKeys keys, RegistrationClient registrationClient) {
        this(enabled, new KeyOperations() {
            @Override
            public byte[] ensurePublicKey() throws GeneralSecurityException {
                return keys.ensureDeviceKey().spki();
            }

            @Override
            public byte[] sign(byte[] payload) throws GeneralSecurityException {
                return keys.signDeviceResult(payload);
            }
        }, registrationClient);
    }

    DeviceKeyGateway(boolean enabled, KeyOperations keys, RegistrationClient registrationClient) {
        this.enabled = enabled;
        this.keys = Objects.requireNonNull(keys, "keys");
        this.registrationClient = Objects.requireNonNull(registrationClient, "registrationClient");
    }

    /** Call on a worker thread with the host's current signed-in account and its short-lived access token. */
    public Registration register(UUID accountId, String accessToken, String label)
            throws GeneralSecurityException, IOException {
        requireEnabled();
        Objects.requireNonNull(accountId, "accountId");
        String name = Objects.requireNonNull(label, "label").trim();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 40 || name.indexOf('\0') >= 0
                || !StandardCharsets.UTF_8.newEncoder().canEncode(name)) {
            throw new IllegalArgumentException("The device label must have 1–40 characters");
        }
        String deviceKey = AppDevicePublicKey.encode(keys.ensurePublicKey());
        UUID deviceId = registrationClient.register(accountId, accessToken, deviceKey, name);
        if (deviceId == null) throw new IOException("Supabase did not return an app_devices ID");
        return new Registration(this, accountId, deviceId, deviceKey);
    }

    /** Signs the exact serialized Core result for the current account and command context. */
    public SignedDeviceResult signResult(Registration registration, SignedDeviceResult.Context context,
            byte[] coreResultUtf8) throws GeneralSecurityException {
        requireEnabled();
        Objects.requireNonNull(context, "context");
        if (registration == null || registration.gateway != this
                || !registration.accountId.equals(context.accountId()) || !registration.deviceId.equals(context.deviceId())) {
            throw new InvalidKeyException("The result context does not match this device key registration");
        }
        SignedDeviceResult.requireBoundedResult(coreResultUtf8);
        byte[] result = coreResultUtf8.clone();
        SignedDeviceResult.requireMatchingCommand(context, result);
        byte[] payload = SignedDeviceResult.signingPayload(context, result);
        byte[] signature = keys.sign(payload);
        if (!SignedDeviceResult.verifyProof(registration.deviceKey, payload, signature)) {
            throw new InvalidKeyException("The signature does not match the registered public key");
        }
        return new SignedDeviceResult(context, result, signature);
    }

    void requireCurrentRegistration(Registration registration) throws GeneralSecurityException {
        requireEnabled();
        if (registration == null || registration.gateway != this
                || !registration.deviceKey.equals(AppDevicePublicKey.encode(keys.ensurePublicKey()))) {
            throw new InvalidKeyException("Expected this gateway's current device registration");
        }
    }

    UUID registerApprovalKey(Registration device, String accessToken, byte[] approvalSpki, long revision)
            throws GeneralSecurityException, IOException {
        return registerApprovalKey(device, accessToken, AppDevicePublicKey.encode(approvalSpki), revision, () -> {});
    }

    UUID registerApprovalKey(Registration device, String accessToken, String publicKey, long revision,
            ApprovalKeyCheck current) throws GeneralSecurityException, IOException {
        requireCurrentRegistration(device);
        if (device.deviceKey.equals(publicKey)) throw new InvalidKeyException("The approval key must be separate");
        if (revision <= 0) throw new IllegalArgumentException("Approval enrollment revision must be positive");
        UUID id = registrationClient.registerApproval(device.accountId, accessToken, device.deviceId,
            device.deviceKey, publicKey, revision, current);
        if (id == null || id.equals(device.deviceId)) throw new IOException("Invalid approval registration receipt");
        return id;
    }

    ActiveApproval activeApproval(Registration device, String accessToken) throws GeneralSecurityException, IOException {
        requireCurrentRegistration(device);
        return registrationClient.activeApproval(device.accountId, accessToken, device.deviceId);
    }

    private void requireEnabled() {
        if (!enabled) throw new IllegalStateException("Gateway device keys are disabled");
    }
}
