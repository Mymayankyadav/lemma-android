package io.github.mymayankyadav.lemma.gateway.keys;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.util.Arrays;
import java.util.Base64;

/** A reversible P-256 public key in the existing app_devices.device_key field. */
final class AppDevicePublicKey {
    private static final String PREFIX = "p256v1:";
    private static final int ENCODED_LENGTH = 44;

    private AppDevicePublicKey() {}

    static String encode(byte[] spki) throws GeneralSecurityException {
        var point = LocalKeyRegistration.decodePublicKey(spki).getW();
        byte[] x = point.getAffineX().toByteArray();
        byte[] compressed = new byte[33];
        compressed[0] = (byte) (point.getAffineY().testBit(0) ? 3 : 2);
        int length = Math.min(x.length, 32);
        System.arraycopy(x, x.length - length, compressed, compressed.length - length, length);
        return encodeCompressed(compressed);
    }

    static ECPublicKey decode(String deviceKey) throws GeneralSecurityException {
        if (deviceKey == null || deviceKey.length() != PREFIX.length() + ENCODED_LENGTH
                || !deviceKey.startsWith(PREFIX)) {
            throw new InvalidKeyException("Expected a p256v1 app_devices public key");
        }
        byte[] compressed;
        try {
            compressed = Base64.getUrlDecoder().decode(deviceKey.substring(PREFIX.length()));
        } catch (IllegalArgumentException e) {
            throw new InvalidKeyException("Invalid app_devices public key encoding", e);
        }
        if (compressed.length != 33 || (compressed[0] != 2 && compressed[0] != 3)
                || !deviceKey.equals(encodeCompressed(compressed))) {
            throw new InvalidKeyException("Expected a compressed SEC1 public key");
        }
        var params = LocalKeyRegistration.p256Parameters();
        var curve = params.getCurve();
        var prime = ((ECFieldFp) curve.getField()).getP();
        var x = new BigInteger(1, Arrays.copyOfRange(compressed, 1, compressed.length));
        if (x.compareTo(prime) >= 0) throw new InvalidKeyException("P-256 coordinate is out of range");

        // P-256's prime is 3 mod 4, so this power gives a square-root candidate.
        var square = x.pow(3).add(curve.getA().multiply(x)).add(curve.getB()).mod(prime);
        var y = square.modPow(prime.add(BigInteger.ONE).shiftRight(2), prime);
        if (!y.pow(2).mod(prime).equals(square)) throw new InvalidKeyException("Point is outside P-256");
        if (y.testBit(0) != (compressed[0] == 3)) y = prime.subtract(y);
        if (y.compareTo(prime) >= 0) throw new InvalidKeyException("Invalid P-256 coordinate parity");
        var spec = new ECPublicKeySpec(new ECPoint(x, y), params);
        return (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(spec);
    }

    private static String encodeCompressed(byte[] compressed) {
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(compressed);
    }
}
