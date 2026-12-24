package io.github.mymayankyadav.lemma.gateway.keys;

import android.util.JsonReader;
import android.util.JsonToken;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static io.github.mymayankyadav.lemma.gateway.keys.LocalKeyRegistration.Purpose.DEVICE_RESULT;

/** A detached A5 proof over an existing Core DeviceResult payload. */
public record SignedDeviceResult(Context context, byte[] resultUtf8, byte[] signatureDer) {
    private static final byte[] DOMAIN = "lemma.device-result.v1\0".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_RESULT_BYTES = 1024 * 1024;
    private static final int MAX_SCREENSHOT_RESULT_BYTES = 1_500_000;
    private static final Set<String> SCREENSHOT_FIELDS = Set.of("protocol_version", "command_id", "completed_at",
        "outcome", "payload", "image_base64");
    private static final Set<String> RESULT_V1_FIELDS = Set.of("protocol_version", "command_id", "completed_at", "outcome", "payload");
    private static final Set<String> RESULT_V2_FIELDS = Set.of("protocol_version", "command_id", "completed_at", "result");

    public record Context(UUID accountId, UUID deviceId, UUID commandId, UUID sessionId) {
        public Context {
            Objects.requireNonNull(accountId, "accountId");
            Objects.requireNonNull(deviceId, "deviceId");
            Objects.requireNonNull(commandId, "commandId");
        }
    }

    public SignedDeviceResult {
        Objects.requireNonNull(context, "context");
        requireBoundedResult(resultUtf8);
        resultUtf8 = resultUtf8.clone();
        signatureDer = signatureDer.clone();
    }

    @Override
    public byte[] resultUtf8() {
        return resultUtf8.clone();
    }

    @Override
    public byte[] signatureDer() {
        return signatureDer.clone();
    }

    /** The expected context and public key come from the command and its authenticated app_devices row. */
    public boolean verify(Context expected, String registeredDeviceKey) {
        if (!context.equals(expected)) return false;
        try {
            requireMatchingCommand(context, resultUtf8);
            return verifyProof(registeredDeviceKey, signingPayload(context, resultUtf8), signatureDer);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    static boolean verifyProof(String deviceKey, byte[] payload, byte[] signature) throws GeneralSecurityException {
        return LocalKeyRegistration.verifySignature(AppDevicePublicKey.decode(deviceKey),
            LocalKeyRegistration.message(DEVICE_RESULT, payload), signature);
    }

    static byte[] signingPayload(Context context, byte[] resultUtf8) throws GeneralSecurityException {
        requireBoundedResult(resultUtf8);
        byte[] resultDigest = MessageDigest.getInstance("SHA-256").digest(resultUtf8);
        UUID session = context.sessionId();
        var payload = ByteBuffer.allocate(DOMAIN.length + 3 * 16 + 1 + (session == null ? 0 : 16)
            + resultDigest.length).put(DOMAIN);
        putUuid(payload, context.accountId());
        putUuid(payload, context.deviceId());
        putUuid(payload, context.commandId());
        payload.put((byte) (session == null ? 0 : 1));
        if (session != null) putUuid(payload, session);
        return payload.put(resultDigest).array();
    }

    static void requireMatchingCommand(Context context, byte[] resultUtf8) {
        validateResult(Objects.requireNonNull(context), resultUtf8);
    }

    private static void validateResult(Context context, byte[] resultUtf8) {
        requireSize(resultUtf8);
        var source = new InputStreamReader(new ByteArrayInputStream(resultUtf8), StandardCharsets.UTF_8.newDecoder());
        try (var json = new JsonReader(source)) {
            int version = 0;
            String commandId = null;
            String image = null;
            var fields = new HashSet<String>();
            json.beginObject();
            while (json.hasNext()) {
                String field = json.nextName();
                if (!fields.add(field)) throw new IllegalArgumentException("Duplicate Core DeviceResult field");
                switch (field) {
                    case "protocol_version" -> {
                        requireToken(json, JsonToken.NUMBER);
                        version = json.nextInt();
                    }
                    case "command_id" -> {
                        requireToken(json, JsonToken.STRING);
                        commandId = json.nextString();
                    }
                    case "image_base64" -> {
                        requireToken(json, JsonToken.STRING);
                        image = json.nextString();
                    }
                    case "completed_at", "outcome" -> {
                        requireToken(json, JsonToken.STRING);
                        json.skipValue();
                    }
                    case "payload", "result" -> {
                        requireToken(json, JsonToken.BEGIN_OBJECT);
                        json.skipValue();
                    }
                    default -> throw new IllegalArgumentException("Unknown Core DeviceResult field");
                }
            }
            json.endObject();
            boolean session = context == null || context.sessionId() != null;
            boolean matches = context == null || context.commandId().toString().equals(commandId);
            if (json.peek() == JsonToken.END_DOCUMENT && matches
                    && permittedFields(version, session, fields, resultUtf8.length)) {
                if (version == 3) validateImage(resultUtf8, image);
                return;
            }
        } catch (IOException | IllegalStateException e) {
            throw new IllegalArgumentException("Invalid Core DeviceResult JSON", e);
        }
        throw new IllegalArgumentException("The Core DeviceResult does not match the command context");
    }

    static boolean permittedFields(int version, boolean session, Set<String> fields, int bytes) {
        if (bytes <= 0 || bytes > MAX_SCREENSHOT_RESULT_BYTES) return false;
        if (version == 3 && session && fields.equals(SCREENSHOT_FIELDS)) return true;
        return bytes <= MAX_RESULT_BYTES && (version == 1 && fields.equals(RESULT_V1_FIELDS)
            || version == 2 && session && fields.equals(RESULT_V2_FIELDS)
            || version == 3 && session && fields.equals(RESULT_V1_FIELDS));
    }

    private static void validateImage(byte[] result, String encoded) {
        try {
            var envelope = new org.json.JSONObject(new String(result, StandardCharsets.UTF_8));
            var payload = envelope.getJSONObject("payload");
            boolean screenshot = "screenshot".equals(payload.opt("kind"));
            if (!screenshot && encoded == null) return;
            if (!screenshot || encoded == null || !"done".equals(envelope.opt("outcome"))
                    || payload.optJSONObject("screenshot") == null) throw new IllegalArgumentException("Unexpected image");
            var meta = payload.getJSONObject("image");
            if (!"image/jpeg".equals(meta.opt("mime")) || meta.length() != 2
                    || !(meta.opt("bytes") instanceof Integer bytes) || !validImage(encoded, bytes)) {
                throw new IllegalArgumentException("Invalid screenshot");
            }
        } catch (org.json.JSONException invalid) {
            throw new IllegalArgumentException("Invalid screenshot envelope", invalid);
        }
    }

    static boolean validImage(String encoded, int bytes) {
        if (bytes < 4 || bytes > 1_000_000 || encoded.length() != 4 * ((bytes + 2) / 3)) return false;
        try {
            byte[] jpeg = Base64.getDecoder().decode(encoded);
            return jpeg.length == bytes && jpeg[0] == (byte) 0xff && jpeg[1] == (byte) 0xd8
                && jpeg[bytes - 2] == (byte) 0xff && jpeg[bytes - 1] == (byte) 0xd9;
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    static void requireBoundedResult(byte[] resultUtf8) {
        requireSize(resultUtf8);
        // Only a signed v3 screenshot may exceed the legacy bound. All calls that sign
        // or verify additionally require the exact command id and a non-null session.
        if (resultUtf8.length > MAX_RESULT_BYTES) validateResult(null, resultUtf8);
    }

    private static void requireSize(byte[] resultUtf8) {
        if (resultUtf8 == null || resultUtf8.length == 0 || resultUtf8.length > MAX_SCREENSHOT_RESULT_BYTES) {
            throw new IllegalArgumentException("The Core DeviceResult exceeds the supported byte bounds");
        }
    }

    private static void requireToken(JsonReader json, JsonToken expected) throws IOException {
        if (json.peek() != expected) throw new IllegalArgumentException("Invalid Core DeviceResult field type");
    }

    private static void putUuid(ByteBuffer bytes, UUID uuid) {
        bytes.putLong(uuid.getMostSignificantBits()).putLong(uuid.getLeastSignificantBits());
    }
}
