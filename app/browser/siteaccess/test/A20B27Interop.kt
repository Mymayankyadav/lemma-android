package io.github.mymayankyadav.lemma.browser.siteaccess

import io.github.mymayankyadav.lemma.browser.session.SiteAccessRuleEngine
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Decision
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.PhoneAuthority
import org.lemma.browser.rules.Preset
import org.lemma.browser.rules.RuleDefaults
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.RuleRequest
import org.lemma.browser.rules.RuleScope
import org.lemma.browser.rules.ScopedRule
import org.lemma.browser.rules.SiteGrant as EngineGrant
import org.lemma.browser.rules.SiteGrantDuration
import org.lemma.browser.rules.SiteGroup
import org.lemma.browser.rules.SignedSiteGrant as EngineProof
import org.lemma.browser.rules.UnlistedOriginBlockReason
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64

/** Runs A20's actual signed statements through the unmodified B27 engine and authority. */
object A20B27Interop {
    private const val NOW = 1_700_000_120L
    private const val OWNER = "owner-a20-fixture"
    private const val PHONE = "phone-a20-fixture"
    private const val SESSION = "session-a20-fixture"
    private const val APPROVAL_KEY_ID = "approval-a20-fixture"
    private val rulesKey = key()
    private val approvalKey = key()
    private val defaults = RuleDefaults.bundled()
    private val clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC)
    private val authority = checkNotNull(PhoneAuthority.fromPinnedKey(
        OWNER, PHONE, "rules-a20-fixture", rulesKey.public.encoded,
    )?.withPinnedPasskey(APPROVAL_KEY_ID, approvalKey.public.encoded))
    private val engine = RuleEngine(defaults, authority, clock, passkeyEnabled = true)

    @JvmStatic fun main(args: Array<String>) {
        val installed = checkNotNull(SiteAccessRuleEngine.installed)
        val request = request("https://reading.fixture.invalid:8443")
        check(engine.evaluateStep(request, null).blockedReason == UnlistedOriginBlockReason.NOT_LISTED)
        check(installed.evaluate(engine, request, null, null, null, emptyList(), emptySet()).unlisted)
        val reference = sign(claim("grant-read", request.origin.value, SiteGrant.REFERENCE))
        val supplied = listOf(toEngine(reference))
        check(engine.evaluate(request, grants = supplied) == Decision.SESSION_ONLY)
        check(installed.evaluate(engine, request, null, null, null, listOf(reference), emptySet()).decision == Decision.SESSION_ONLY)
        check(installed.evaluate(engine, request, null, null, null, listOf(reference),
            setOf(reference.statement().grantId())).decision == Decision.BLOCKED)
        check(engine.evaluate(request.copy(action = ActionClass.FIELD_EDIT), grants = supplied) == Decision.BLOCKED)
        check(engine.evaluate(request.copy(sessionId = "another-session"), grants = supplied) == Decision.BLOCKED)
        check(engine.evaluate(request.copy(ownerId = "another-owner"), grants = supplied) == Decision.BLOCKED)
        check(engine.evaluate(request.copy(phoneId = "another-phone"), grants = supplied) == Decision.BLOCKED)
        check(engine.evaluate(request.copy(origin = origin("https://reading.fixture.invalid")),
            grants = supplied) == Decision.BLOCKED)
        val expired = RuleEngine(defaults, authority,
            Clock.fixed(Instant.ofEpochSecond(NOW + 600), ZoneOffset.UTC), passkeyEnabled = true)
        check(expired.evaluate(request, grants = supplied) == Decision.BLOCKED)

        // Replaying the exact, still-valid signed proof cannot bypass the phone's revoked-ID set.
        check(engine.evaluate(request, grants = supplied,
            revokedGrantIds = setOf(reference.statement().grantId())) == Decision.BLOCKED)
        check(engine.evaluateStep(request, "read summary".toByteArray(), grants = supplied,
            revokedGrantIds = setOf(reference.statement().grantId())).decision == Decision.BLOCKED)

        for (name in listOf("never-ask.fixture.invalid", "sub.never-ask.fixture.invalid")) {
            val neverAsk = request("https://$name")
            check(!engine.requestable(neverAsk.origin))
            check(!installed.requestable(engine, neverAsk.origin))
            val proof = toEngine(sign(claim("grant-denied", neverAsk.origin.value, SiteGrant.REFERENCE)))
            check(engine.evaluateStep(neverAsk, null, grants = listOf(proof)).blockedReason ==
                UnlistedOriginBlockReason.NEVER_ASK)
        }

        val everyday = request("https://everyday.fixture.invalid")
        val persistent = claim("grant-everyday", everyday.origin.value, SiteGrant.GENERAL, persistent = true)
        val signedPersistent = sign(persistent)
        val persistentProof = toEngine(signedPersistent)
        check(engine.evaluate(everyday.copy(sessionId = "later-session"), grants = listOf(persistentProof)) ==
            Decision.SESSION_ONLY)
        check(installed.evaluate(engine, everyday.copy(sessionId = "later-session"), null, null, null,
            listOf(signedPersistent), emptySet()).decision == Decision.SESSION_ONLY)
        for (action in listOf(ActionClass.ORDER, ActionClass.SEND, ActionClass.DELETE,
                ActionClass.SECRET_FILL_CODE, ActionClass.SECRET_FILL_PASSWORD)) {
            check(engine.evaluateStep(everyday.copy(action = action), "exact step".toByteArray(),
                grants = listOf(persistentProof)).decision == Decision.PASSKEY)
        }
        check(engine.evaluateStep(everyday.copy(action = ActionClass.PAYMENT), "exact step".toByteArray(),
            grants = listOf(persistentProof)).decision == Decision.BLOCKED)

        // A grant cannot change an installed site's group, and installed Revoke tightens every step.
        val installedSite = request("https://reference.fixture.invalid")
        val regroup = toEngine(sign(claim("grant-installed", installedSite.origin.value, SiteGrant.GENERAL)))
        check(engine.evaluate(installedSite.copy(action = ActionClass.FIELD_EDIT), grants = listOf(regroup)) ==
            Decision.BLOCKED)
        val block = ScopedRule(OWNER, installedSite.origin, ActionClass.READ, RuleScope.SITE, null, Decision.BLOCKED)
        check(engine.evaluate(installedSite, siteRule = block, grants = listOf(regroup)) == Decision.BLOCKED)

        val tampered = supplied.single().copy(statement = supplied.single().statement.copy(group = SiteGroup.GENERAL))
        check(engine.evaluate(request, grants = listOf(tampered)) == Decision.BLOCKED)
        check(engine.evaluate(request, grants = listOf(supplied.single().copy(passkeySignatureBase64 = null))) ==
            Decision.BLOCKED)
        if (args.singleOrNull() == "installed") {
            // A signed site grant cannot turn an ordinary site's unlicensed media into an approved save.
            val save = everyday.copy(action = ActionClass.valueOf("MEDIA_SAVE"))
            check(installed.evaluate(engine, save, null, null, null, listOf(signedPersistent), emptySet()).decision ==
                Decision.BLOCKED)
            println("A25_INSTALLED_GRANT_INTEROP_PASS")
        } else {
            println("A20_B27_INTEROP_PASS")
        }
    }

    private fun claim(id: String, origin: String, group: String, persistent: Boolean = false) = SiteGrant(
        id, OWNER, PHONE, origin, group,
        if (persistent) SiteGrant.UNTIL_REVOKED else SiteGrant.SESSION,
        if (persistent) null else SESSION, NOW,
        if (persistent) SiteGrant.UNTIL_REVOKED_EXPIRES_AT_EPOCH_SECOND else NOW + 600,
        defaults.revision,
    )

    private fun sign(claims: SiteGrant) = SignedSiteGrant(claims,
        signature(rulesKey, claims.signingBytes()),
        signature(approvalKey, claims.approvalSigningBytes(APPROVAL_KEY_ID)))

    private fun toEngine(proof: SignedSiteGrant): EngineProof {
        val claims = proof.statement()
        val mapped = EngineGrant(claims.grantId(), claims.ownerId(), claims.phoneId(), origin(claims.origin()),
            if (claims.group() == SiteGrant.REFERENCE) SiteGroup.REFERENCE else SiteGroup.GENERAL,
            if (claims.duration() == SiteGrant.SESSION) SiteGrantDuration.Session(checkNotNull(claims.sessionId()))
            else SiteGrantDuration.UntilRevoked, claims.issuedAtEpochSecond(), claims.expiresAtEpochSecond(),
            claims.defaultsRevision())
        check(mapped.signingBytes().contentEquals(claims.signingBytes()))
        check(mapped.approvalSigningBytes(APPROVAL_KEY_ID).contentEquals(claims.approvalSigningBytes(APPROVAL_KEY_ID)))
        return EngineProof(mapped, proof.signatureBase64(), proof.passkeySignatureBase64())
    }

    private fun request(value: String) = RuleRequest(OWNER, PHONE, SESSION, defaults.revision,
        origin(value), ActionClass.READ, Preset.STANDARD)
    private fun origin(value: String) = checkNotNull(Origin.parse(value))
    private fun key() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        .generateKeyPair()
    private fun signature(key: KeyPair, bytes: ByteArray) = Base64.getEncoder().encodeToString(
        Signature.getInstance("SHA256withECDSA").run { initSign(key.private); update(bytes); sign() })
}
