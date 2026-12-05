package io.github.mymayankyadav.lemma.bridge;

import static io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.Scope.PERMANENT;
import static io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.Scope.SESSION;
import static io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.TargetKind.GROUP;
import static io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.TargetKind.SITE;
import static io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Action.READ;
import static io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision.BLOCKED;
import static io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision.SESSION_ONLY;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.Scope;
import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.TargetKind;
import io.github.mymayankyadav.lemma.gateway.keys.PolicyEditVerifier;
import io.github.mymayankyadav.lemma.gateway.keys.PolicyEditVerifier.Expected;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Properties;
import org.junit.Test;

public class PolicyEditVerifierTest {
    private static final String OWNER = "owner-policy-fixture";
    private static final String PHONE = "phone-policy-fixture";
    private static final String POLICY = "a".repeat(64);
    private static final String DEFAULTS = "b".repeat(64);
    private static final String ORIGIN = "https://general.fixture.invalid:8443";
    private static final long ISSUED = 1_700_000_000L;
    private static final long EXPIRES = 1_700_000_180L;

    @Test
    public void publishedVectorMatchesTheCanonicalBytesAndPinnedKey() throws Exception {
        Vector vector = loadVector();
        Expected expected = vector.expected();
        byte[] canonical = statement(expected).signingBytes();
        assertArrayEquals(vector.statement(), canonical);
        assertArrayEquals(canonical, PolicyEditStatement.parse(vector.statement()).signingBytes());
        assertTrue(PolicyEditVerifier.verify(expected, vector.spki(), canonical, vector.signature(), ISSUED));
        assertTrue(PolicyEditVerifier.acceptsEdit(expected, vector.spki(), canonical, vector.signature(), EXPIRES - 1));
    }

    @Test
    public void refusesAChangedLineEvenWhenTheAttemptedEditMatchesIt() throws Exception {
        Vector vector = loadVector();
        Expected otherSite = expected(vector.keyId(), POLICY, SITE, "https://general.fixture.invalid:9443",
            PERMANENT, BLOCKED, SESSION_ONLY);
        byte[] changed = statement(otherSite).signingBytes();
        assertFalse(PolicyEditVerifier.verify(otherSite, vector.spki(), changed, vector.signature(), ISSUED));
        assertFalse(PolicyEditVerifier.verify(otherSite, vector.spki(), vector.statement(), vector.signature(), ISSUED));
    }

    @Test
    public void refusesTheWrongKeyAndAKeyIdThatDoesNotMatchThePin() throws Exception {
        Vector vector = loadVector();
        KeyPair other = generateRulesKey();
        byte[] otherSpki = other.getPublic().getEncoded();
        assertFalse(PolicyEditVerifier.verify(vector.expected(), otherSpki, vector.statement(), vector.signature(),
            ISSUED));
        assertFalse(PolicyEditVerifier.verify(vector.expected(), vector.spki(), vector.statement(),
            sign(other, vector.statement()), ISSUED));

        // Here the signature and the supplied public key agree, but the statement names a different key.
        assertFalse(PolicyEditVerifier.verify(vector.expected(), otherSpki, vector.statement(),
            sign(other, vector.statement()), ISSUED));
        byte[] noncanonicalSpki = Arrays.copyOf(vector.spki(), vector.spki().length + 1);
        assertFalse(PolicyEditVerifier.verify(vector.expected(), noncanonicalSpki, vector.statement(),
            vector.signature(), ISSUED));
    }

    @Test
    public void refusesExpiredProofsAndReuseAfterThePolicyRevisionAdvances() throws Exception {
        Vector vector = loadVector();
        assertFalse(PolicyEditVerifier.verify(vector.expected(), vector.spki(), vector.statement(), vector.signature(),
            ISSUED - 1));
        assertFalse(PolicyEditVerifier.verify(vector.expected(), vector.spki(), vector.statement(), vector.signature(),
            EXPIRES));
        Expected advanced = expected(vector.keyId(), "c".repeat(64), SITE, ORIGIN, PERMANENT, BLOCKED, SESSION_ONLY);
        assertFalse(PolicyEditVerifier.verify(advanced, vector.spki(), vector.statement(), vector.signature(),
            ISSUED + 1));
    }

    @Test
    public void refusesNoncanonicalFramingBase64AndDer() throws Exception {
        Vector vector = loadVector();
        String text = new String(vector.statement(), StandardCharsets.US_ASCII);
        for (String malformed : new String[] {
            text.replace("\n", "\r\n"),
            text.substring(0, text.length() - 1),
            text + "\n",
            text.replace("\n1700000000\n", "\n01700000000\n"),
            text.replace(OWNER, OWNER + "\nextra-line"),
        }) {
            assertFalse(PolicyEditVerifier.verify(vector.expected(), vector.spki(),
                malformed.getBytes(StandardCharsets.US_ASCII), vector.signature(), ISSUED));
        }

        String alteredBase64 = vector.signature().endsWith("=")
            ? vector.signature().substring(0, vector.signature().length() - 1)
            : vector.signature() + "=";
        assertFalse(PolicyEditVerifier.verify(vector.expected(), vector.spki(), vector.statement(), alteredBase64,
            ISSUED));

        byte[] der = Base64.getDecoder().decode(vector.signature());
        byte[] paddedInteger = new byte[der.length + 1];
        System.arraycopy(der, 0, paddedInteger, 0, 4);
        paddedInteger[1]++;
        paddedInteger[3]++;
        System.arraycopy(der, 4, paddedInteger, 5, der.length - 4);
        assertFalse(PolicyEditVerifier.verify(vector.expected(), vector.spki(), vector.statement(),
            Base64.getEncoder().encodeToString(paddedInteger), ISSUED));
    }

    @Test
    public void acceptsTighteningWithoutAnAppLockProof() throws Exception {
        Vector vector = loadVector();
        Expected tightening = expected(vector.keyId(), POLICY, SITE, ORIGIN, PERMANENT, SESSION_ONLY, BLOCKED);
        assertTrue(PolicyEditVerifier.acceptsEdit(tightening, null, null, null, ISSUED));
        assertFalse(PolicyEditVerifier.acceptsEdit(tightening, vector.spki(), vector.statement(), vector.signature(),
            ISSUED));
        assertFalse(PolicyEditVerifier.acceptsEdit(vector.expected(), null, null, null, ISSUED));
    }

    @Test
    public void verifiesSiteAndGroupEditsInBothScopes() throws Exception {
        KeyPair key = generateRulesKey();
        byte[] spki = key.getPublic().getEncoded();
        String keyId = fingerprint(spki);
        for (TargetKind kind : TargetKind.values()) {
            String target = kind == SITE ? ORIGIN : "shopping-fixture";
            for (Scope scope : Scope.values()) {
                Expected expected = expected(keyId, POLICY, kind, target, scope, BLOCKED, SESSION_ONLY);
                byte[] canonical = statement(expected).signingBytes();
                assertTrue(PolicyEditVerifier.verify(expected, spki, canonical, sign(key, canonical), ISSUED));
            }
        }
    }

    @Test
    public void acceptsOnlyCanonicalTargetsAndLifetimes() throws Exception {
        String keyId = loadVector().keyId();
        for (String invalidOrigin : new String[] {
            "https://LOCALHOST.fixture.invalid", "https://fixture.invalid:443", "https://fixture.invalid:08443",
            "https://fixture.invalid:65536", "https://*.fixture.invalid", "https://user@fixture.invalid",
            "https://fixture.invalid/path", "https://fixture.invalid#fragment", "https://127.0.0.1",
            "https://fixture.1invalid", "https://fixture.invalid\nread",
        }) {
            Expected invalid = expected(keyId, POLICY, SITE, invalidOrigin, SESSION, BLOCKED, SESSION_ONLY);
            assertThrows(invalidOrigin, IllegalArgumentException.class, () -> statement(invalid));
        }
        Expected invalidGroup = expected(keyId, POLICY, GROUP, "Shopping\nsite", PERMANENT, BLOCKED, SESSION_ONLY);
        assertThrows(IllegalArgumentException.class, () -> statement(invalidGroup));
        assertThrows(IllegalArgumentException.class, () -> new PolicyEditStatement(keyId, OWNER, PHONE, POLICY,
            DEFAULTS, SITE, ORIGIN, READ, SESSION, BLOCKED, SESSION_ONLY, ISSUED, ISSUED + 301));
    }

    private static PolicyEditStatement statement(Expected expected) {
        return new PolicyEditStatement(expected.keyId(), expected.ownerId(), expected.phoneId(),
            expected.policyRevision(), expected.defaultsRevision(), expected.targetKind(), expected.target(),
            expected.action(), expected.scope(), expected.from(), expected.to(), ISSUED, EXPIRES);
    }

    private static Expected expected(String keyId, String policy, TargetKind kind, String target, Scope scope,
            Decision from, Decision to) {
        return new Expected(keyId, OWNER, PHONE, policy, DEFAULTS, kind, target, READ, scope, from, to);
    }

    private static Vector loadVector() throws Exception {
        Path bridgeDirectory = Path.of(System.getProperty("lemma.life.fixtures")).getParent().getParent();
        var properties = new Properties();
        try (var input = Files.newInputStream(bridgeDirectory.resolve("test/vectors/policy-edit-v1.properties"))) {
            properties.load(input);
        }
        var decoder = Base64.getDecoder();
        byte[] spki = decoder.decode(properties.getProperty("public_spki_base64"));
        return new Vector(spki, fingerprint(spki), decoder.decode(properties.getProperty("statement_base64")),
            properties.getProperty("signature_der_base64"));
    }

    private static KeyPair generateRulesKey() throws Exception {
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    private static String fingerprint(byte[] spki) throws Exception {
        byte[] sha256 = MessageDigest.getInstance("SHA-256").digest(spki);
        return String.format(Locale.ROOT, "%064x", new BigInteger(1, sha256));
    }

    private static String sign(KeyPair pair, byte[] canonical) throws Exception {
        var signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(pair.getPrivate());
        signer.update(canonical);
        return Base64.getEncoder().encodeToString(signer.sign());
    }

    private record Vector(byte[] spki, String keyId, byte[] statement, String signature) {
        Expected expected() {
            return PolicyEditVerifierTest.expected(keyId, POLICY, SITE, ORIGIN, PERMANENT, BLOCKED, SESSION_ONLY);
        }
    }
}
