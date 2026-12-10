package io.github.mymayankyadav.lemma.gateway.keys;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;

import java.nio.charset.CharacterCodingException;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.UUID;
import org.junit.Test;

public final class CompanionUploadSignerTest {
    private static final UUID OWNER = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff");
    private static final UUID DEVICE = UUID.fromString("10203040-5060-7080-90a0-b0c0d0e0f001");
    private static final UUID EVENT = UUID.fromString("ffeeddcc-bbaa-9988-7766-554433221100");
    private static final UUID SESSION = UUID.fromString("12345678-9abc-def0-8123-456789abcdef");
    private static final String JSON = "{\"text\":\"π 🌱\",\"n\":1}\n";
    // Core life-device-signature.ts deviceStatementFrame over the exact UTF-8 request including LF.
    private static final String CORE_FRAME =
            "6c656d6d612e61352e6c6f63616c0001010000007a6c656d6d612e636f62726f7773652d75706c6f61642e763200"
            + "00112233445566778899aabbccddeeff102030405060708090a0b0c0d0e0f001ffeeddccbbaa99887766554433221100"
            + "01123456789abcdef08123456789abcdefadcbd497f2bf9c8e02bb8c526437fd0856d13454e38fd98efb272272c16ec775";

    @Test public void coreAndPhoneSignIdenticalUtf8Frame() throws Exception {
        var expected = new byte[CORE_FRAME.length() / 2];
        for (int i = 0; i < expected.length; i++) {
            expected[i] = (byte) Integer.parseInt(CORE_FRAME.substring(2 * i, 2 * i + 2), 16);
        }
        var actual = frame(JSON);
        assertArrayEquals(expected, actual);
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        var keys = generator.generateKeyPair();
        var signature = Signature.getInstance("SHA256withECDSA");
        signature.initSign(keys.getPrivate());
        signature.update(actual);
        var der = signature.sign();
        signature.initVerify(keys.getPublic());
        signature.update(expected);
        org.junit.Assert.assertTrue(signature.verify(der));
        signature.update(frame(JSON.trim()));
        assertFalse(signature.verify(der));
        assertFalse(Arrays.equals(actual, CompanionUploadSigner.frame(
                CompanionUploadSigner.statement(OWNER, DEVICE, SESSION, EVENT, JSON))));
    }

    @Test public void malformedUnicodeIsRefused() throws Exception {
        try {
            frame(String.valueOf((char) 0xd800));
            fail("Unpaired surrogate was signed");
        } catch (CharacterCodingException expected) {
            // Core rejects strings that are not well-formed Unicode.
        }
    }

    private static byte[] frame(String exact) throws Exception {
        return CompanionUploadSigner.frame(CompanionUploadSigner.statement(OWNER, DEVICE, EVENT, SESSION, exact));
    }
}
