package io.github.mymayankyadav.lemma.gateway.keys;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/** Offline prototype registration and verification. This format has no server or approval authority. */
public final class LocalKeyRegistration {
    public static final int VERSION = 1;
    static final String SIGNATURE = "SHA256withECDSA";
    private static final byte[] DOMAIN = "lemma.a5.local".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_PAYLOAD = 64 * 1024;
    private static final BigInteger ORDER = new BigInteger(
        "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551", 16);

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

    public synchronized boolean verify(int version, Purpose purpose, byte[] payload, byte[] signature) {
        if (version != VERSION || purpose == null || payload == null || payload.length > MAX_PAYLOAD
                || signature == null || signature.length > 72) return false;
        byte[] encoded = signature.clone();
        ECPublicKey key = keys.get(purpose);
        if (key == null || !isDerSignature(encoded)) return false;
        try {
            Signature verifier = Signature.getInstance(SIGNATURE);
            verifier.initVerify(key);
            verifier.update(message(purpose, payload));
            return verifier.verify(encoded);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    static byte[] message(Purpose purpose, byte[] payload) {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(payload, "payload");
        if (payload.length > MAX_PAYLOAD) throw new IllegalArgumentException("Offline payload exceeds limit");
        return ByteBuffer.allocate(DOMAIN.length + 7 + payload.length)
            .put(DOMAIN).put((byte) 0).put((byte) VERSION).put((byte) purpose.tag)
            .putInt(payload.length).put(payload).array();
    }

    static ECPublicKey decodePublicKey(byte[] spki) throws GeneralSecurityException {
        if (spki == null || spki.length > 120) throw new InvalidKeyException("Invalid P-256 SPKI");
        byte[] encoded = spki.clone();
        var key = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(encoded));
        if (!(key instanceof ECPublicKey ec) || !Arrays.equals(encoded, key.getEncoded())) {
            throw new InvalidKeyException("Expected canonical EC SPKI");
        }
        var parameters = AlgorithmParameters.getInstance("EC");
        parameters.init(new ECGenParameterSpec("secp256r1"));
        var p256 = parameters.getParameterSpec(ECParameterSpec.class);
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

    private static boolean isDerSignature(byte[] signature) {
        if (signature.length < 8 || signature[0] != 0x30 || signature[1] != signature.length - 2) {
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
