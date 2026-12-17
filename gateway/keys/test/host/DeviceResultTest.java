package io.github.mymayankyadav.lemma.gateway.keys;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.InvalidKeyException;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public final class DeviceResultTest {
    private static final UUID OTHER_ACCOUNT = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");

    private DeviceResultTest() {}

    private record Vector(String name, SignedDeviceResult.Context context, byte[] result, byte[] signingBytes,
                          String deviceKey, byte[] spki, byte[] signature) {
        static Vector fromLine(String line) {
            String[] fields = line.split("\t", -1);
            check(fields.length == 10, "expected the verified vector fields");
            var context = new SignedDeviceResult.Context(UUID.fromString(fields[1]), UUID.fromString(fields[2]),
                UUID.fromString(fields[3]), fields[4].isEmpty() ? null : UUID.fromString(fields[4]));
            return new Vector(fields[0], context, base64(fields[5]), HexFormat.of().parseHex(fields[6]),
                fields[7], base64(fields[8]), base64(fields[9]));
        }
    }

    public static void main(String[] args) throws Exception {
        var vectors = Files.readAllLines(Path.of(args[0])).stream().map(Vector::fromLine).toList();
        for (var vector : vectors) {
            signedCoreVector(vector);
        }
        driveResultLimits();
        var first = vectors.get(0);
        compressedRegistrationRefusals(first.deviceKey());
        signatureRefusals(first);
        registrationScope(first);
        System.out.println("A5 host checks passed for app_devices encoding, registration scope and "
            + vectors.size() + " OpenSSL Core-result vectors");
    }

    private static void driveResultLimits() {
        var v1 = Set.of("protocol_version", "command_id", "completed_at", "outcome", "payload");
        var v2 = Set.of("protocol_version", "command_id", "completed_at", "result");
        var shot = Set.of("protocol_version", "command_id", "completed_at", "outcome", "payload", "image_base64");
        int legacy = 1024 * 1024;
        for (int version : List.of(1, 2, 3)) {
            var fields = version == 2 ? v2 : v1;
            check(SignedDeviceResult.permittedFields(version, true, fields, legacy), "valid envelope rejected");
            check(!SignedDeviceResult.permittedFields(version, true, fields, legacy + 1), "legacy limit changed");
            check(SignedDeviceResult.permittedFields(version, true, shot, 1_500_000) == (version == 3),
                "wrong image envelope version");
        }
        check(!SignedDeviceResult.permittedFields(3, true, shot, 1_500_001)
            && !SignedDeviceResult.permittedFields(3, false, shot, legacy), "invalid screenshot authority or bound");
        var jpeg = new byte[1_000_000];
        jpeg[0] = jpeg[jpeg.length - 2] = (byte) 0xff;
        jpeg[1] = (byte) 0xd8;
        jpeg[jpeg.length - 1] = (byte) 0xd9;
        String data = Base64.getEncoder().encodeToString(jpeg);
        check(SignedDeviceResult.validImage(data, jpeg.length), "maximum JPEG rejected");
        check(!SignedDeviceResult.validImage(data, jpeg.length - 1)
            && !SignedDeviceResult.validImage(data, jpeg.length + 1)
            && !SignedDeviceResult.validImage("!baddata", 4)
            && !SignedDeviceResult.validImage("iVBORw==", 4), "malformed screenshot accepted");
    }

    private static void compressedRegistrationRefusals(String registeredKey) throws Exception {
        expect(InvalidKeyException.class, () -> AppDevicePublicKey.decode(registeredKey + "="));
        expect(InvalidKeyException.class, () -> AppDevicePublicKey.decode(registeredKey.replace("p256v1:", "p256v2:")));
        expect(InvalidKeyException.class, () -> AppDevicePublicKey.decode(registeredKey.substring(0, registeredKey.length() - 1) + "/"));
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

    private static void signedCoreVector(Vector vector) throws Exception {
        byte[] payload = SignedDeviceResult.signingPayload(vector.context(), vector.result());
        byte[] frame = LocalKeyRegistration.message(LocalKeyRegistration.Purpose.DEVICE_RESULT, payload);
        check(Arrays.equals(frame, vector.signingBytes()), vector.name() + ": matches the published signing frame");
        check(vector.deviceKey().length() == 51 && vector.deviceKey().equals(AppDevicePublicKey.encode(vector.spki())),
            vector.name() + ": matches OpenSSL compressed SEC1");
        check(Arrays.equals(vector.spki(), AppDevicePublicKey.decode(vector.deviceKey()).getEncoded()),
            vector.name() + ": recovers the uncompressed SPKI");
        check(SignedDeviceResult.verifyProof(vector.deviceKey(), payload, vector.signature()),
            vector.name() + ": verifies the published OpenSSL P-256 signature");
    }

    private static void signatureRefusals(Vector vector) throws Exception {
        var original = vector.context();
        UUID account = original.accountId();
        UUID device = original.deviceId();
        UUID command = original.commandId();
        UUID session = original.sessionId();
        byte[] payload = SignedDeviceResult.signingPayload(original, vector.result());
        String registeredKey = vector.deviceKey();
        byte[] proof = vector.signature();
        for (var context : List.of(
                new SignedDeviceResult.Context(OTHER_ACCOUNT, device, command, session),
                new SignedDeviceResult.Context(account, command, command, session),
                new SignedDeviceResult.Context(account, device, device, session),
                new SignedDeviceResult.Context(account, device, command, null))) {
            check(!SignedDeviceResult.verifyProof(registeredKey, SignedDeviceResult.signingPayload(context, vector.result()), proof),
                "an altered account, device, command or session cannot verify");
        }
        byte[] differentResult = Arrays.copyOf(vector.result(), vector.result().length + 1);
        differentResult[differentResult.length - 1] = ' ';
        check(!SignedDeviceResult.verifyProof(registeredKey, SignedDeviceResult.signingPayload(original, differentResult), proof),
            "different exact result bytes cannot verify");
        byte[] oppositePoint = Base64.getUrlDecoder().decode(registeredKey.substring("p256v1:".length()));
        oppositePoint[0] ^= 1;
        check(!SignedDeviceResult.verifyProof(deviceKey(oppositePoint), payload, proof), "a different valid point cannot verify");
        check(!SignedDeviceResult.verifyProof(registeredKey, payload, Arrays.copyOf(proof, proof.length - 1)),
            "invalid DER cannot verify");
        check(!SignedDeviceResult.verifyProof(registeredKey, payload, null), "missing signature cannot verify");
    }

    private static void registrationScope(Vector vector) throws Exception {
        var context = vector.context();
        UUID account = context.accountId();
        UUID device = context.deviceId();
        var keys = new DeviceKeyGateway.KeyOperations() {
            @Override public byte[] ensurePublicKey() { return vector.spki().clone(); }
            @Override public byte[] sign(byte[] payload) { throw new AssertionError("invalid scope reached signing"); }
        };
        var disabled = new DeviceKeyGateway(false, keys, (owner, token, key, label) -> {
            throw new AssertionError("disabled feature attempted registration");
        });
        expect(IllegalStateException.class, () -> disabled.register(account, "fixture-token", "Fixture phone"));
        expect(IllegalStateException.class, () -> disabled.signResult(null, context, vector.result()));

        var gateway = new DeviceKeyGateway(true, keys, (owner, token, key, label) -> {
            check(owner.equals(account) && "fixture-token".equals(token) && vector.deviceKey().equals(key)
                && "Fixture phone".equals(label), "registration supplies the signed-in account and actual public key");
            return device;
        });
        var registration = gateway.register(account, "fixture-token", " Fixture phone ");
        expect(InvalidKeyException.class, () -> gateway.signResult(null, context, vector.result()));
        var other = new DeviceKeyGateway(true, keys, (owner, token, key, label) -> device);
        expect(InvalidKeyException.class, () -> other.signResult(registration, context, vector.result()));
        var wrongAccount = new SignedDeviceResult.Context(OTHER_ACCOUNT, device, context.commandId(), context.sessionId());
        expect(InvalidKeyException.class, () -> gateway.signResult(registration, wrongAccount, vector.result()));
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
