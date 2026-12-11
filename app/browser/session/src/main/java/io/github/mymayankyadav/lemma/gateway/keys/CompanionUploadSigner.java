package io.github.mymayankyadav.lemma.gateway.keys;

import android.content.Context;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** A5 device signature restricted to an explicit Companion upload and the current enrolled phone. */
public final class CompanionUploadSigner {
    private static final byte[] DOMAIN = "lemma.cobrowse-upload.v2\0".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_UPLOAD = 2 * 1024 * 1024;

    private CompanionUploadSigner() {}

    public static String sign(Context context, AndroidLifeGateway gateway, AndroidLifeGateway.Connection connection,
            UUID uploadId, UUID sessionId, String exactJson, BooleanSupplier allowed)
            throws GeneralSecurityException, CharacterCodingException {
        var phone = connection.phone();
        var enrolled = connection.keys();
        if (!gateway.current(connection) || !allowed.getAsBoolean() || !phone.device().equals(enrolled.device())
                || !phone.key().equals(enrolled.deviceKey())) throw new InvalidKeyException("Device enrollment changed");
        var publicKey = AppDevicePublicKey.decode(enrolled.appDeviceKey());
        var payload = statement(phone.owner(), phone.device(), uploadId, sessionId, exactJson);
        var keys = new AndroidDeviceKeys(context, true);
        if (!gateway.current(connection) || !allowed.getAsBoolean()) throw new InvalidKeyException("Send ended");
        // AndroidDeviceKeys supplies the A5 outer frame exactly once.
        byte[] der = keys.signDeviceResult(payload);
        if (!LocalKeyRegistration.verifySignature(publicKey, frame(payload), der)
                || !gateway.current(connection) || !allowed.getAsBoolean()) {
            throw new InvalidKeyException("The signature does not match the active enrollment");
        }
        return Base64.getEncoder().encodeToString(der);
    }

    static byte[] statement(UUID owner, UUID device, UUID uploadId, UUID session, String exactJson)
            throws GeneralSecurityException, CharacterCodingException {
        if (exactJson.length() > MAX_UPLOAD) throw new IllegalArgumentException("Upload too large");
        // REPORT malformed UTF-16. String.getBytes silently replaces an unpaired surrogate.
        var utf8 = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(exactJson));
        if (utf8.remaining() > MAX_UPLOAD) throw new IllegalArgumentException("Upload too large");
        var hash = MessageDigest.getInstance("SHA-256");
        hash.update(utf8);
        var payload = ByteBuffer.allocate(DOMAIN.length + 16 * 4 + 1 + 32);
        payload.put(DOMAIN);
        putUuid(payload, owner);
        putUuid(payload, device);
        putUuid(payload, uploadId);
        payload.put((byte) 1);
        putUuid(payload, session);
        return payload.put(hash.digest()).array();
    }

    static byte[] frame(byte[] statement) {
        return LocalKeyRegistration.message(LocalKeyRegistration.Purpose.DEVICE_RESULT, statement);
    }

    private static void putUuid(ByteBuffer bytes, UUID id) {
        bytes.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
    }
}
