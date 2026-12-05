package io.github.mymayankyadav.lemma.gateway.keys;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.Properties;

import static io.github.mymayankyadav.lemma.gateway.keys.LocalKeyRegistration.Purpose.DEVICE_RESULT;
import static io.github.mymayankyadav.lemma.gateway.keys.LocalKeyRegistration.Purpose.RULES;
import static io.github.mymayankyadav.lemma.gateway.keys.LocalKeyRegistration.VERSION;
import static io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Action.READ;
import static io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision.ALLOW;
import static io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision.SESSION_ONLY;
import static io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Preset.STANDARD;

public final class RulesSignatureTest {
    private static final String REVISION = "3b3efeb237e7c9c4b19e6d996d2b48b59bfab1a86acc5f33c0a41c14732af103";
    private static final long ISSUED = 1699999970L;
    private static final long EXPIRES = 1700000060L;

    public static void main(String[] args) throws Exception {
        var vector = new Properties();
        try (var file = Files.newInputStream(Path.of(args[0]))) {
            vector.load(file);
        }
        var decoder = Base64.getDecoder();
        byte[] spki = decoder.decode(vector.getProperty("public_spki_base64"));
        byte[] golden = decoder.decode(vector.getProperty("statement_base64"));
        String signatureBase64 = vector.getProperty("signature_der_base64");
        byte[] signature = decoder.decode(signatureBase64);
        var statement = statement(LocalKeyRegistration.keyId(spki), "owner-a5-fixture", ISSUED, EXPIRES);
        var key = LocalKeyRegistration.decodePublicKey(spki);
        require(Arrays.equals(statement.signingBytes(), golden), "Android serializer differs from the golden statement");
        byte[] callerBytes = statement.signingBytes();
        callerBytes[0] = 0;
        require(Arrays.equals(statement.signingBytes(), golden), "Caller mutated the statement's signed bytes");

        var registry = new LocalKeyRegistration();
        require(!registry.verifyRules(statement, signatureBase64), "An unregistered key verified");
        registry.register(VERSION, RULES, spki);
        registry.register(VERSION, RULES, spki);
        require(registry.verifyRules(statement, signatureBase64), "Golden signature failed");
        expectInvalid(() -> registry.register(VERSION, DEVICE_RESULT, spki), "Cross-purpose key reuse");
        expectInvalid(() -> registry.register(VERSION + 1, RULES, spki), "Unknown registration version");

        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        var other = generator.generateKeyPair().getPublic();
        expectInvalid(() -> registry.register(VERSION, RULES, other.getEncoded()), "Pinned key replacement");
        require(!LocalKeyRegistration.verifySignature(LocalKeyRegistration.decodePublicKey(other.getEncoded()), golden,
            signature), "Signature verified under a different key");
        generator.initialize(new ECGenParameterSpec("secp384r1"));
        expectInvalid(() -> LocalKeyRegistration.decodePublicKey(generator.generateKeyPair().getPublic().getEncoded()),
            "Other curve");
        expectInvalid(() -> LocalKeyRegistration.decodePublicKey(Arrays.copyOf(spki, spki.length + 1)), "Trailing SPKI byte");
        byte[] badPoint = spki.clone();
        Arrays.fill(badPoint, badPoint.length - 64, badPoint.length, (byte) 0);
        expectInvalid(() -> LocalKeyRegistration.decodePublicKey(badPoint), "Point outside P-256");

        require(!registry.verifyRules(statement, signatureBase64.replace("=", "")), "Unpadded Base64 verified");
        require(!registry.verifyRules(statement, signatureBase64 + "\n"), "Base64 with whitespace verified");
        require(!LocalKeyRegistration.verifySignature(key, golden, Arrays.copyOf(signature, signature.length - 1)),
            "Truncated DER signature verified");
        require(!LocalKeyRegistration.verifySignature(key, golden, Arrays.copyOf(signature, signature.length + 1)),
            "DER signature with trailing bytes verified");
        require(!LocalKeyRegistration.verifySignature(key, golden, new byte[]{0x30, 6, 2, 1, 0, 2, 1, 1}),
            "DER signature with zero scalar verified");

        String[] lines = new String(golden, StandardCharsets.US_ASCII).split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String[] changed = lines.clone();
            changed[i] += "x";
            byte[] input = String.join("\n", changed).getBytes(StandardCharsets.US_ASCII);
            require(!LocalKeyRegistration.verifySignature(key, input, signature), "Changed field verified at line " + i);
        }
        require(!LocalKeyRegistration.verifySignature(key, Arrays.copyOf(golden, golden.length - 1), signature),
            "Statement without its final LF verified");
        var otherPurpose = new LocalKeyRegistration();
        otherPurpose.register(VERSION, DEVICE_RESULT, spki);
        require(!otherPurpose.verifyDeviceResult(VERSION, golden, signature), "Rules proof verified as a result");

        require(statement.isCurrent(ISSUED) && statement.isCurrent(EXPIRES - 1), "Rule lifetime bounds");
        require(!statement.isCurrent(ISSUED - 1) && !statement.isCurrent(EXPIRES), "Expired or future rule allowed");
        expectInvalid(() -> statement(statement.keyId(), "owner\nphone", ISSUED, EXPIRES), "LF in rule ID");
        expectInvalid(() -> statement(statement.keyId(), "\u00f6wner", ISSUED, EXPIRES), "Non-ASCII rule ID");
        expectInvalid(() -> statement(statement.keyId(), statement.ownerId(), ISSUED, ISSUED + 301), "Overlong lifetime");
        expectInvalid(() -> statement(statement.keyId(), statement.ownerId(), Long.MAX_VALUE, 0), "Wrapped expiry");
        System.out.println("A5_RULES_HOST_PASS golden purpose field_mutations der spki pinned_key lifetime");
    }

    private static RulesRelaxationStatement statement(String keyId, String ownerId, long issued, long expires) {
        return new RulesRelaxationStatement(keyId, ownerId, "phone-a5-fixture", "session-a5-fixture", "a".repeat(64),
            REVISION, "https://general.fixture.invalid", READ, STANDARD, SESSION_ONLY, ALLOW, issued, expires);
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }

    private static void expectInvalid(Checked operation, String reason) {
        try {
            operation.run();
        } catch (GeneralSecurityException | IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Expected rejection for " + reason);
    }

    @FunctionalInterface
    private interface Checked {
        void run() throws GeneralSecurityException;
    }
}
