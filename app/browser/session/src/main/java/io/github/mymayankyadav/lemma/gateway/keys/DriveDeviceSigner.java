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

/** The ordinary device key can report support and transport task data, never sign an owner operation. */
public final class DriveDeviceSigner {
    public enum Channel {
        REPORT("lemma.device-capabilities.v1"),
        TASK("lemma.drive-device.v1");

        final String domain;
        Channel(String domain) { this.domain = domain; }
    }

    private DriveDeviceSigner() {}

    private static byte[] payload(String domain, UUID owner, UUID device, UUID request, String exact)
            throws GeneralSecurityException, CharacterCodingException {
        if (exact.length() > 64 * 1024) throw new IllegalArgumentException("Drive statement too large");
        var bytes = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(exact));
        var digest = MessageDigest.getInstance("SHA-256");
        digest.update(bytes);
        var prefix = (domain + "\0").getBytes(StandardCharsets.US_ASCII);
        var frame = ByteBuffer.allocate(prefix.length + 3 * 16 + 1 + 32).put(prefix);
        for (UUID value : new UUID[] {owner, device, request}) {
            frame.putLong(value.getMostSignificantBits()).putLong(value.getLeastSignificantBits());
        }
        return frame.put((byte) 0).put(digest.digest()).array();
    }

    /** Exact outer A5 frame for independent verification of ordinary device statements. */
    public static byte[] deviceFrame(Channel channel, UUID owner, UUID device, UUID request, String exact)
            throws GeneralSecurityException, CharacterCodingException {
        return CompanionUploadSigner.frame(payload(channel.domain, owner, device, request, exact));
    }

    public static String sign(Context context, AndroidLifeGateway gateway, AndroidLifeGateway.Connection connection,
            Channel channel, UUID request, String exact, BooleanSupplier allowed)
            throws GeneralSecurityException, CharacterCodingException {
        var phone = connection.phone();
        var enrolled = connection.keys();
        if (!gateway.current(connection) || !allowed.getAsBoolean() || !phone.device().equals(enrolled.device())
                || !phone.key().equals(enrolled.deviceKey())) throw new InvalidKeyException("Device enrollment changed");
        var publicKey = AppDevicePublicKey.decode(enrolled.appDeviceKey());
        byte[] statement = payload(channel.domain, phone.owner(), phone.device(), request, exact);
        var keys = new AndroidDeviceKeys(context, true);
        if (!allowed.getAsBoolean()) throw new InvalidKeyException("Task retired");
        byte[] der = keys.signDeviceResult(statement);
        if (!LocalKeyRegistration.verifySignature(publicKey, CompanionUploadSigner.frame(statement), der)
                || !gateway.current(connection) || !allowed.getAsBoolean()) {
            throw new InvalidKeyException("The signature does not match the active enrollment");
        }
        return Base64.getEncoder().encodeToString(der);
    }

    /** Prepares bytes for the separately enrolled, per-use authenticated approval key. */
    public static byte[] approvalFrame(String domain, UUID owner, UUID device, UUID request, String exact)
            throws GeneralSecurityException, CharacterCodingException {
        return switch (domain) {
            case "drive-decision-v1", "drive-participant-v1",
                    "security-appointment-v1", "security-case-release-v1" ->
                CompanionUploadSigner.frame(payload(domain, owner, device, request, exact));
            default -> throw new IllegalArgumentException("Unknown operation");
        };
    }
}
