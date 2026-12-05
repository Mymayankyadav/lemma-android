package org.lemma.browser.rules

import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.Properties

/** Runs the pinned browser's own RuleEngine and PhoneAuthority with A5 public proofs. */
object B11Interop {
    private val decoder = Base64.getDecoder()
    private val encoder = Base64.getEncoder()

    @JvmStatic
    fun main(args: Array<String>) {
        val vector = Properties().apply { Files.newInputStream(Path.of(args[0])).use(::load) }
        checkVector("golden", vector.getProperty("public_spki_base64"), vector.getProperty("statement_base64"),
            vector.getProperty("signature_der_base64"))
        checkOriginBoundaries()
        if (args.size == 2) {
            val log = Files.readString(Path.of(args[1]))
            val matches = Regex("""A5_VECTOR purpose=rules spki=(\S+) payload=(\S+) signature=(\S+)""").findAll(log).toList()
            val (spki, statement, signature) = matches.single().destructured
            checkVector("Android Keystore", spki, statement, signature)
        }
    }

    private fun checkVector(label: String, spkiBase64: String, statementBase64: String, signatureBase64: String) {
        val spki = decoder.decode(spkiBase64)
        val bytes = decoder.decode(statementBase64)
        val fields = bytes.toString(Charsets.US_ASCII).split('\n')
        check(fields.size == 15 && fields.last().isEmpty())
        val request = RuleRequest(fields[2], fields[3], fields[4], fields[5], checkNotNull(Origin.parse(fields[7])),
            ActionClass.entries.single { it.wireName == fields[8] }, Preset.entries.single { it.wireName == fields[9] })
        val statement = RelaxationStatement(fields[1], request, fields[6],
            Decision.entries.single { it.wireName == fields[10] }, Decision.entries.single { it.wireName == fields[11] },
            fields[12].toLong(), fields[13].toLong())
        check(statement.signingBytes().contentEquals(bytes)) { "$label differs from the browser canonical statement" }
        check(androidStatement(statement).signingBytes().contentEquals(bytes)) { "$label differs from Android canonical bytes" }

        val defaults = RuleDefaults.bundled()
        val now = statement.issuedAtEpochSecond + 1
        val clock = Clock.fixed(Instant.ofEpochSecond(now), ZoneOffset.UTC)
        val authority = pin(statement, spki)
        val engine = RuleEngine(defaults, authority, clock)
        val proof = SignedRelaxation(statement, signatureBase64)
        check(engine.evaluate(request) == Decision.SESSION_ONLY)
        check(engine.evaluate(request, relaxation = proof) == Decision.ALLOW) { "Browser refused $label signature" }
        val siteBlock = ScopedRule(request.ownerId, request.origin, request.action, RuleScope.SITE, null, Decision.BLOCKED)
        check(engine.evaluate(request, siteRule = siteBlock, relaxation = proof) == Decision.BLOCKED)
        check(engine.evaluate(request.copy(phoneId = "other-phone"), relaxation = proof) == Decision.BLOCKED)
        check(engine.evaluate(request.copy(policyRevision = "7".repeat(64)), relaxation = proof) == Decision.BLOCKED)
        check(!authority.verifies(proof, request, defaults.revision, statement.from, statement.issuedAtEpochSecond - 1))
        check(!authority.verifies(proof, request, defaults.revision, statement.from, statement.expiresAtEpochSecond))

        val alteredClaims = listOf(
            statement.copy(keyId = "other-key"),
            statement.copy(request = request.copy(ownerId = "other-owner")),
            statement.copy(request = request.copy(phoneId = "other-phone")),
            statement.copy(request = request.copy(sessionId = "other-session")),
            statement.copy(request = request.copy(policyRevision = "b".repeat(64))),
            statement.copy(defaultsRevision = "c".repeat(64)),
            statement.copy(request = request.copy(origin = checkNotNull(Origin.parse("https://reference.fixture.invalid")))),
            statement.copy(request = request.copy(action = ActionClass.NAVIGATE)),
            statement.copy(request = request.copy(preset = Preset.READ_ONLY)),
            statement.copy(from = Decision.ASK_EVERY_TIME),
            statement.copy(to = Decision.SESSION_ONLY),
            statement.copy(issuedAtEpochSecond = statement.issuedAtEpochSecond - 1),
            statement.copy(expiresAtEpochSecond = statement.expiresAtEpochSecond + 1),
        )
        for (changed in alteredClaims) {
            // Supply a matching verification context so altered signed claims cannot pass by changing the request too.
            val changedProof = proof.copy(statement = changed)
            check(!pin(changed, spki).verifies(changedProof, changed.request, changed.defaultsRevision, changed.from, now)) {
                "Browser accepted altered $label claim: $changed"
            }
        }
        val otherKey = KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"))
            generateKeyPair().public.encoded
        }
        check(RuleEngine(defaults, pin(statement, otherKey), clock).evaluate(request, relaxation = proof) == Decision.BLOCKED)
        val signature = decoder.decode(signatureBase64)
        val badSignatures = mutableListOf(signatureBase64 + "\n", encoder.encodeToString(signature.copyOf(signature.size - 1)),
            encoder.encodeToString(signature + byteArrayOf(0)))
        if (signatureBase64.endsWith('=')) badSignatures.add(signatureBase64.trimEnd('='))
        for (bad in badSignatures) {
            check(engine.evaluate(request, relaxation = proof.copy(signatureBase64 = bad)) == Decision.BLOCKED)
        }
        println("A5_B11_INTEROP_PASS $label actual_rule_engine context=${alteredClaims.size} encoding=${badSignatures.size} key expiry")
    }

    private fun pin(statement: RelaxationStatement, spki: ByteArray): PhoneAuthority = checkNotNull(
        PhoneAuthority.fromPinnedKey(statement.request.ownerId, statement.request.phoneId, statement.keyId, spki),
    )

    private fun androidStatement(statement: RelaxationStatement, origin: String = statement.request.origin.value) =
        RulesRelaxationStatement(statement.keyId, statement.request.ownerId, statement.request.phoneId,
            statement.request.sessionId, statement.request.policyRevision, statement.defaultsRevision, origin,
            RulesRelaxationStatement.Action.entries.single { it.wireName() == statement.request.action.wireName },
            RulesRelaxationStatement.Preset.entries.single { it.wireName() == statement.request.preset.wireName },
            RulesRelaxationStatement.Decision.entries.single { it.wireName() == statement.from.wireName },
            RulesRelaxationStatement.Decision.entries.single { it.wireName() == statement.to.wireName },
            statement.issuedAtEpochSecond, statement.expiresAtEpochSecond)

    private fun checkOriginBoundaries() {
        val defaults = RuleDefaults.bundled()
        val origin = checkNotNull(Origin.parse("https://general.fixture.invalid"))
        val request = RuleRequest("owner-fixture", "phone-fixture", "session-fixture", "a".repeat(64), origin,
            ActionClass.READ, Preset.STANDARD)
        val statement = RelaxationStatement("key-fixture", request, defaults.revision, Decision.SESSION_ONLY, Decision.ALLOW, 0, 60)
        val cases = checkNotNull(B11Interop::class.java.getResource("/site-origin-boundaries.tsv"))
            .readText().lineSequence().filter { it.isNotEmpty() }.toList()
        for (line in cases) {
            val (name, expectation, value) = line.split('\t', limit = 3)
            check(runCatching { androidStatement(statement, value) }.isSuccess == (expectation == "accept")) {
                "Android origin differs from the B11 corpus for $name"
            }
        }
        println("A5_B11_ORIGINS_PASS ${cases.size} B11 origin cases")
    }
}
