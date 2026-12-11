package io.github.mymayankyadav.lemma.browser.features

import io.github.mymayankyadav.lemma.browser.session.BrowserRuleSnapshot
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteGrant
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteGrantStore
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.RulesSnapshot
import io.github.mymayankyadav.lemma.gateway.CompanionGrantReads
import io.github.mymayankyadav.lemma.gateway.SiteAccessLease
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Action
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.lookups.ProvenancePublisherPolicy
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Decision
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.Preset
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.RuleRequest
import org.lemma.browser.rules.RuleScope
import org.lemma.browser.rules.ScopedRule
import org.lemma.browser.rules.SignedSiteGrant
import org.lemma.browser.rules.SiteGrant as KitGrant
import java.util.UUID

/** One enrolled account and pin. refresh() has one worker; every release callback only reads memory. */
internal class BrowserProvenancePolicy(
    private val lease: SiteAccessLease,
    private val pin: SiteGrantStore.Enrollment,
    private val engine: RuleEngine,
    private val local: (RulesSnapshot) -> Local,
) {
    class Local(
        val policy: BrowserRuleSnapshot,
        val grants: SiteGrantStore.Snapshot,
        val current: () -> Boolean,
        val pending: (String, Set<String>) -> Boolean,
    )

    private class Parsed(val epoch: Long, val revision: String, val rules: RulesSnapshot, val mirrors: Map<String, JSONObject>)
    private class Prepared(val parsed: Parsed, val local: Local, val grants: Map<String, List<SignedSiteGrant>>)
    private var parsed: Parsed? = null
    @Volatile private var prepared: Prepared? = null

    fun needsRefresh(): Boolean {
        val snapshot = lease.current() ?: return false
        return matchesPhone(snapshot) && prepared?.let { live(it, snapshot) } != true
    }

    /** Called off main, on a single worker. A stale projection can never pass live() during refresh. */
    fun refresh() {
        val snapshot = lease.current() ?: return
        if (!matchesPhone(snapshot)) return
        if (prepared?.let { live(it, snapshot) } == true) return
        val rows = parsed?.takeIf { sameEpoch(it, snapshot) } ?: parse(snapshot).also { parsed = it }
        val state = local(rows.rules)
        check(state.policy.revision() == rows.revision)
        val verified = state.grants.grants().mapNotNull { proof ->
            val grant = proof.statement()
            if (grant.duration() != SiteGrant.UNTIL_REVOKED || grant.sessionId() != null ||
                grant.ownerId() != pin.ownerId() || grant.phoneId() != pin.phoneId() ||
                grant.grantId() in state.grants.revokedGrantIds()) return@mapNotNull null
            val mirror = rows.mirrors[grant.grantId()] ?: return@mapNotNull null
            if (!CompanionGrantReads.matchesProof(mirror, proof, pin.rulesKeyId(), pin.approvalKeyId())) return@mapNotNull null
            SignedSiteGrant(checkNotNull(KitGrant.fromSigningBytes(grant.signingBytes())),
                proof.signatureBase64(), proof.passkeySignatureBase64())
        }.groupBy { it.statement.origin.value }
        prepared = Prepared(rows, state, verified)
    }

    private fun matchesPhone(s: SiteAccessLease.Snapshot) = s.epoch() >= 1 &&
        s.owner().toString() == pin.ownerId() && s.phone().toString() == pin.phoneId()
    private fun sameEpoch(p: Parsed, s: SiteAccessLease.Snapshot) = p.epoch == s.epoch() && p.revision == s.revision()
    private fun live(p: Prepared, s: SiteAccessLease.Snapshot?) =
        s != null && matchesPhone(s) && sameEpoch(p.parsed, s) && p.local.current()

    private fun parse(s: SiteAccessLease.Snapshot): Parsed {
        val rules = RulesSnapshot(JSONObject(s.policyJson()), JSONArray(s.groupsJson()))
        check(rules.policy().getString("revision") == s.revision() && rules.policy().get("sessionId") == JSONObject.NULL)
        val rows = JSONArray(s.grantsJson())
        val mirrors = buildMap {
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                check(row.getString("user_id") == pin.ownerId() && row.getString("phone_id") == pin.phoneId() &&
                    row.get("revoked_at") == JSONObject.NULL)
                check(put(row.getString("grant_id"), row) == null)
            }
        }
        return Parsed(s.epoch(), s.revision(), rules, mirrors)
    }

    class Run(val policy: ProvenancePublisherPolicy, val current: () -> Boolean)

    /** A new owner gesture is required after Stop, a new epoch, or a changed local rule/grant generation. */
    fun begin(currentMount: () -> Boolean): Run? {
        val state = prepared ?: return null
        val session = UUID.randomUUID().toString()
        fun current() = currentMount() && live(state, lease.current())
        if (!current()) return null
        val policy = ProvenancePublisherPolicy(engine) { origin: Origin, action: ActionClass ->
            if (!current()) return@ProvenancePublisherPolicy null
            val stored = when (action) {
                ActionClass.READ -> Action.READ
                ActionClass.UPLOAD -> Action.UPLOAD
                else -> return@ProvenancePublisherPolicy null
            }
            val grants = state.grants[origin.value].orEmpty()
            val ids = grants.map { it.statement.grantId }.toSet()
            if (state.local.pending(origin.value, ids)) return@ProvenancePublisherPolicy null
            val site = state.local.policy.scoped(origin.value, stored, false)?.let { restriction ->
                ScopedRule(pin.ownerId(), origin, action, RuleScope.SITE, null,
                    Decision.entries.single { it.wireName == restriction.wireName() })
            }
            val request = RuleRequest(pin.ownerId(), pin.phoneId(), session, state.parsed.revision, origin, action,
                if (action == ActionClass.READ) Preset.READ_ONLY else Preset.STANDARD)
            // The explicit lookup tap covers session-only reads. Only Kit's one-use Lens vote can upload.
            ProvenancePublisherPolicy.Rules(request, approvedInSession = action == ActionClass.READ,
                siteRule = site, grants = grants, revokedGrantIds = state.local.grants.revokedGrantIds())
        }
        return Run(policy, ::current)
    }
}
