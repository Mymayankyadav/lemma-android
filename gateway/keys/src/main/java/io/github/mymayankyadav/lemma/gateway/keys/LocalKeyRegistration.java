package io.github.mymayankyadav.lemma.gateway.keys;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/** In-memory fixture pins and the shared A5 P-256 verification primitives. */
final class LocalKeyRegistration {
    public static final int VERSION = 1;
    static final String SIGNATURE = "SHA256withECDSA";
    private static final byte[] DOMAIN = "lemma.a5.local".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_PAYLOAD = 64 * 1024;
    private static final BigInteger ORDER = new BigInteger(
        "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551", 16);
    // id-ecPublicKey with prime256v1 and an uncompressed 65-byte point in a BIT STRING.
    private static final byte[] P256_SPKI_PREFIX = {
        0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x02, 0x01,
        0x06, 0x08, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00, 0x04,
    };

    public enum Purpose {
        DEVICE_RESULT(1), RULES(2);

        private final int tag;

        Purpose(int tag) {
            this.tag = tag;
        }
    }

    private final Map<Purpose, ECPublicKey> keys = new EnumMap<>(Purpose.class);

    public synchronized void register(int version, Purpose purpose, byte[] spki) throws GeneralSecurityException {
        if (version != VERSION) throw new IllegalArgumentException("Unknown offline key format version");
        Objects.requireNonNull(purpose, "purpose");
        ECPublicKey key = decodePublicKey(spki);
        ECPublicKey existing = keys.get(purpose);
        if (existing != null && !existing.getW().equals(key.getW())) {
            throw new InvalidKeyException("Offline registration cannot replace a key");
        }
        for (var entry : keys.entrySet()) {
            if (entry.getKey() != purpose && entry.getValue().getW().equals(key.getW())) {
                throw new InvalidKeyException("Key reuse across purposes is prohibited");
            }
        }
        keys.put(purpose, key);
    }

    public synchronized boolean verifyDeviceResult(int version, byte[] payload, byte[] signature) {
        if (version != VERSION || payload == null || payload.length > MAX_PAYLOAD) return false;
        return verifySignature(keys.get(Purpose.DEVICE_RESULT), message(Purpose.DEVICE_RESULT, payload), signature);
    }

    public synchronized boolean verifyRules(RulesRelaxationStatement statement, String signatureBase64) {
        if (statement == null || signatureBase64 == null || signatureBase64.length() < 12
                || signatureBase64.length() > 96) return false;
        byte[] signature;
        try {
            signature = Base64.getDecoder().decode(signatureBase64);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (!Base64.getEncoder().encodeToString(signature).equals(signatureBase64)) return false;
        return verifySignature(keys.get(Purpose.RULES), statement.signingBytes(), signature);
    }

    static boolean verifySignature(ECPublicKey key, byte[] message, byte[] signature) {
        if (key == null || signature == null || signature.length > 72) return false;
        byte[] encoded = signature.clone();
        if (!isDerSignature(encoded)) return false;
        try {
            Signature verifier = Signature.getInstance(SIGNATURE);
            verifier.initVerify(key);
            verifier.update(message);
            return verifier.verify(encoded);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    static byte[] message(Purpose purpose, byte[] payload) {
        if (purpose != Purpose.DEVICE_RESULT) throw new IllegalArgumentException("Expected the device-result purpose");
        Objects.requireNonNull(payload, "payload");
        if (payload.length > MAX_PAYLOAD) throw new IllegalArgumentException("Offline payload exceeds limit");
        return ByteBuffer.allocate(DOMAIN.length + 7 + payload.length)
            .put(DOMAIN).put((byte) 0).put((byte) VERSION).put((byte) purpose.tag)
            .putInt(payload.length).put(payload).array();
    }

    static ECPublicKey decodePublicKey(byte[] spki) throws GeneralSecurityException {
        if (spki == null || spki.length != P256_SPKI_PREFIX.length + 64) throw new InvalidKeyException("Invalid P-256 SPKI");
        byte[] encoded = spki.clone();
        if (!Arrays.equals(P256_SPKI_PREFIX, Arrays.copyOf(encoded, P256_SPKI_PREFIX.length))) {
            throw new InvalidKeyException("Expected named-curve P-256 SPKI with an uncompressed public point");
        }
        var key = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(encoded));
        if (!(key instanceof ECPublicKey ec) || !Arrays.equals(encoded, key.getEncoded())) {
            throw new InvalidKeyException("Expected canonical EC SPKI");
        }
        var p256 = p256Parameters();
        var actual = ec.getParams();
        if (actual == null || !actual.getCurve().equals(p256.getCurve())
                || !actual.getGenerator().equals(p256.getGenerator())
                || !actual.getOrder().equals(p256.getOrder()) || actual.getCofactor() != p256.getCofactor()) {
            throw new InvalidKeyException("Expected secp256r1");
        }
        var point = ec.getW();
        var x = point.getAffineX();
        var y = point.getAffineY();
        var curve = p256.getCurve();
        var prime = ((ECFieldFp) curve.getField()).getP();
        if (x == null || y == null || x.signum() < 0 || y.signum() < 0
                || x.compareTo(prime) >= 0 || y.compareTo(prime) >= 0
                || !y.pow(2).mod(prime).equals(x.pow(3).add(curve.getA().multiply(x)).add(curve.getB()).mod(prime))) {
            throw new InvalidKeyException("Invalid P-256 public point");
        }
        return ec;
    }

    static ECParameterSpec p256Parameters() throws GeneralSecurityException {
        var parameters = AlgorithmParameters.getInstance("EC");
        parameters.init(new ECGenParameterSpec("secp256r1"));
        return parameters.getParameterSpec(ECParameterSpec.class);
    }

    static String keyId(byte[] spki) throws GeneralSecurityException {
        return sha256Hex(spki);
    }

    static String sha256Hex(byte[] bytes) throws GeneralSecurityException {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        var fingerprint = new StringBuilder(digest.length * 2);
        for (byte value : digest) {
            fingerprint.append(Character.forDigit((value & 0xf0) >>> 4, 16));
            fingerprint.append(Character.forDigit(value & 0x0f, 16));
        }
        return fingerprint.toString();
    }

    private static boolean isDerSignature(byte[] signature) {
        if (signature == null || signature.length < 8 || signature.length > 72
                || signature[0] != 0x30 || signature[1] != signature.length - 2) {
            return false;
        }
        int offset = 2;
        for (int component = 0; component < 2; component++) {
            if (offset + 2 > signature.length || signature[offset++] != 0x02) return false;
            int size = signature[offset++];
            if (size < 1 || size > 33 || offset + size > signature.length || signature[offset] < 0
                    || (size > 1 && signature[offset] == 0 && signature[offset + 1] >= 0)) return false;
            var scalar = new BigInteger(1, Arrays.copyOfRange(signature, offset, offset + size));
            if (scalar.signum() == 0 || scalar.compareTo(ORDER) >= 0) return false;
            offset += size;
        }
        return offset == signature.length;
    }
}
