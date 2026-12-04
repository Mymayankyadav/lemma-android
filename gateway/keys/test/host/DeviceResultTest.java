package io.github.mymayankyadav.lemma.gateway.keys;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

public final class DeviceResultTest {
    private static final UUID ACCOUNT = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    private static final UUID OTHER_ACCOUNT = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
    private static final UUID DEVICE = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID COMMAND = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID SESSION = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final SignedDeviceResult.Context CONTEXT = new SignedDeviceResult.Context(ACCOUNT, DEVICE, COMMAND, SESSION);

    // Core 2ed68a65593d contracts/v1/device-result.fixtures.json valid[0]. Python constructed the frame and OpenSSL signed it.
    private static final byte[] RESULT = ("{\"protocol_version\":1,\"command_id\":\"" + COMMAND
        + "\",\"completed_at\":\"2026-12-03T10:00:00Z\",\"outcome\":\"done\",\"payload\":{\"kind\":\"steps\","
        + "\"results\":[{\"step_index\":0,\"outcome\":\"applied\"}]}}").getBytes(StandardCharsets.UTF_8);
    private static final String DEVICE_KEY = "p256v1:A971yzeev0-TW4-XJIH0Cebj5XUytIJ_t8MrKPdfcceC";
    private static final byte[] SPKI = base64("MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE3vXLN56/T5Nbj5ckgfQJ5uPldTK0gn+3wyso919xx4JCBhK8cQNGCNdmQPPQgo0CH1tr3RRXYBlDeOOkPO5ZEw==");
    private static final byte[] PROOF = base64("MEYCIQCqY880pQVtSbGTYoBmpsGKDJrzJuMmWzdCSY/d4m7x0AIhAMct/SSvssWFZVBiRJWFmSk5SSP1A7jpCisqHGx9j4GL");
    private static final byte[] PAYLOAD = base64("bGVtbWEuZGV2aWNlLXJlc3VsdC52MQCqqqqqqqpKqoqqqqqqqqqqIiIiIiIiQiKCIiIiIiIiIhEREREREUERgREREREREREBMzMzMzMzQzODMzMzMzMzMxSzC2FHYFBOBKdoN2Z8Zl7R6RS9mLUxxA2Nsm+ul3wi");

    private DeviceResultTest() {}

    public static void main(String[] args) throws Exception {
        compressedRegistration();
        signedCoreVector();
        registrationScope();
        System.out.println("A5 host checks passed for app_devices encoding, registration scope and the OpenSSL Core-result vector");
    }

    private static void compressedRegistration() throws Exception {
        check(DEVICE_KEY.length() == 51 && DEVICE_KEY.equals(AppDevicePublicKey.encode(SPKI)), "matches OpenSSL compressed SEC1");
        check(Arrays.equals(SPKI, AppDevicePublicKey.decode(DEVICE_KEY).getEncoded()), "recovers the uncompressed SPKI");
        expect(InvalidKeyException.class, () -> AppDevicePublicKey.decode(DEVICE_KEY + "="));
        expect(InvalidKeyException.class, () -> AppDevicePublicKey.decode(DEVICE_KEY.replace("p256v1:", "p256v2:")));
        expect(InvalidKeyException.class, () -> AppDevicePublicKey.decode(DEVICE_KEY.replace('_', '/')));
        byte[] x = new byte[33];
        x[0] = 2;
        x[32] = 1; // P-256 has no Y for X = 1.
        expect(InvalidKeyException.class, () -> AppDevicePublicKey.decode(deviceKey(x)));
        Arrays.fill(x, 1, x.length, (byte) 0xff);
        expect(InvalidKeyException.class, () -> AppDevicePublicKey.decode(deviceKey(x)));
        var otherCurve = KeyPairGenerator.getInstance("EC");
        otherCurve.initialize(new ECGenParameterSpec("secp384r1"));
        expect(InvalidKeyException.class, () -> AppDevicePublicKey.encode(otherCurve.generateKeyPair().getPublic().getEncoded()));
    }

    private static void signedCoreVector() throws Exception {
        byte[] payload = SignedDeviceResult.signingPayload(CONTEXT, RESULT);
        check(Arrays.equals(payload, PAYLOAD), "matches independently encoded result proof bytes");
        check(SignedDeviceResult.verifyProof(DEVICE_KEY, payload, PROOF), "matches the OpenSSL P-256 signature");
        for (var context : List.of(
                new SignedDeviceResult.Context(OTHER_ACCOUNT, DEVICE, COMMAND, SESSION),
                new SignedDeviceResult.Context(ACCOUNT, COMMAND, COMMAND, SESSION),
                new SignedDeviceResult.Context(ACCOUNT, DEVICE, SESSION, SESSION),
                new SignedDeviceResult.Context(ACCOUNT, DEVICE, COMMAND, null))) {
            check(!SignedDeviceResult.verifyProof(DEVICE_KEY, SignedDeviceResult.signingPayload(context, RESULT), PROOF),
                "an altered account, device, command or session cannot verify");
        }
        byte[] differentResult = RESULT.clone();
        differentResult[differentResult.length - 1] ^= 1;
        check(!SignedDeviceResult.verifyProof(DEVICE_KEY, SignedDeviceResult.signingPayload(CONTEXT, differentResult), PROOF),
            "different exact result bytes cannot verify");
        byte[] oppositePoint = Base64.getUrlDecoder().decode(DEVICE_KEY.substring("p256v1:".length()));
        oppositePoint[0] ^= 1;
        check(!SignedDeviceResult.verifyProof(deviceKey(oppositePoint), payload, PROOF), "a different valid point cannot verify");
        check(!SignedDeviceResult.verifyProof(DEVICE_KEY, payload, Arrays.copyOf(PROOF, PROOF.length - 1)),
            "invalid DER cannot verify");
        check(!SignedDeviceResult.verifyProof(DEVICE_KEY, payload, null), "missing signature cannot verify");
    }

    private static void registrationScope() throws Exception {
        var keys = new DeviceKeyGateway.KeyOperations() {
            @Override public byte[] ensurePublicKey() { return SPKI.clone(); }
            @Override public byte[] sign(byte[] payload) { throw new AssertionError("invalid scope reached signing"); }
        };
        var disabled = new DeviceKeyGateway(false, keys, (owner, token, key, label) -> {
            throw new AssertionError("disabled feature attempted registration");
        });
        expect(IllegalStateException.class, () -> disabled.register(ACCOUNT, "fixture-token", "Fixture phone"));
        expect(IllegalStateException.class, () -> disabled.signResult(null, CONTEXT, RESULT));

        var gateway = new DeviceKeyGateway(true, keys, (owner, token, key, label) -> {
            check(owner.equals(ACCOUNT) && "fixture-token".equals(token) && DEVICE_KEY.equals(key)
                && "Fixture phone".equals(label), "registration supplies the signed-in account and actual public key");
            return DEVICE;
        });
        var registration = gateway.register(ACCOUNT, "fixture-token", " Fixture phone ");
        expect(InvalidKeyException.class, () -> gateway.signResult(null, CONTEXT, RESULT));
        var other = new DeviceKeyGateway(true, keys, (owner, token, key, label) -> DEVICE);
        expect(InvalidKeyException.class, () -> other.signResult(registration, CONTEXT, RESULT));
        var wrongAccount = new SignedDeviceResult.Context(OTHER_ACCOUNT, DEVICE, COMMAND, SESSION);
        expect(InvalidKeyException.class, () -> gateway.signResult(registration, wrongAccount, RESULT));
    }

    private static byte[] base64(String value) {
        return Base64.getDecoder().decode(value);
    }

    private static String deviceKey(byte[] compressed) {
        return "p256v1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(compressed);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    @FunctionalInterface
    private interface Attempt { void run() throws Exception; }

    private static void expect(Class<? extends Exception> type, Attempt attempt) throws Exception {
        try {
            attempt.run();
        } catch (Exception error) {
            if (type.isInstance(error)) return;
            throw error;
        }
        throw new AssertionError("Expected " + type.getSimpleName());
    }
}
