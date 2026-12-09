package io.github.mymayankyadav.lemma.browser.session

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.mymayankyadav.lemma.browser.securefill.ApprovalAuditProof
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Setup
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.Connection
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision as StoredDecision
import org.lemma.browser.agent.DriveAudit
import org.lemma.browser.agent.DriveRuleInputs
import org.lemma.browser.agent.StepTarget
import org.lemma.browser.core.InstalledRuleEvaluation
import org.lemma.browser.guard.NetworkAudit
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Decision
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.Preset
import org.lemma.browser.rules.RuleDefaults
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.RuleRequest
import org.lemma.browser.rules.RuleScope
import org.lemma.browser.rules.ScopedRule
import java.net.URI
import java.time.Clock
import java.util.UUID

/** Binds A8's verified rule snapshot to the Kit's exact owner, phone, session and preset. */
internal class BrowserSessionPolicy private constructor(
    val engine: RuleEngine,
    private val owner: String,
    private val phone: String,
    private val session: UUID,
    private val preset: Preset,
    private val snapshot: BrowserRuleSnapshot,
    private val journal: BrowserSessionAudit,
    private val passkeys: BrowserSafetyPolicy,
    val siteAccess: SiteAccessBinding.Binding?,
) {
    val audit = DriveAudit { event ->
        journal.record(session.toString(), event.kind.name, event.outcome.name, ApprovalAuditProof.fromEvent(event))
    }
    val networkAudit = NetworkAudit { journal.record("guard-" + it.epoch, "network", it.phase.name) }

    fun recordPayment(status: String) = journal.record(session, "payment", status)

    fun recordWatch(phase: String, count: Int, applied: Boolean) =
        journal.record(session, "watch", "$phase:$count:$applied")

    fun inputs(origin: Origin, action: ActionClass): DriveRuleInputs {
        val request = RuleRequest(owner, phone, session.toString(), snapshot.revision(), origin, action, preset)
        return DriveRuleInputs(request, scoped(origin, action, RuleScope.SITE), scoped(origin, action, RuleScope.SESSION),
            approvedInSetup = action == ActionClass.READ)
    }

    fun permitsRead(origin: Origin): Boolean {
        val rules = inputs(origin, ActionClass.READ)
        return InstalledRuleEvaluation.evaluate(engine, rules.request, rules.site, rules.session, rules.relaxation) in
            setOf(Decision.ALLOW, Decision.SESSION_ONLY)
    }

    fun classify(target: StepTarget): ActionClass? = classifyBrowserTarget(target)

    private fun scoped(origin: Origin, action: ActionClass, scope: RuleScope): ScopedRule? {
        if (scope == RuleScope.SITE && siteAccess?.installedSiteBlocked(origin.value) == true) {
            return ScopedRule(owner, origin, action, scope, null, Decision.BLOCKED)
        }
        if (action.requiresPasskey) {
            if (scope == RuleScope.SESSION) return null
            return ScopedRule(owner, origin, action, scope, null,
                if (passkeys.allowsPasskey(origin.value, action.wireName)) Decision.PASSKEY else Decision.BLOCKED)
        }
        val stored = io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Action.values()
            .firstOrNull { it.wireName() == action.wireName } ?: return null
        val useSession = scope == RuleScope.SESSION
        val decision = snapshot.scoped(origin.value, stored, useSession)?.let { row ->
            Decision.entries.first { it.wireName == row.wireName() }
        } ?: return null
        return ScopedRule(owner, origin, action, scope, session.toString().takeIf { useSession }, decision)
    }

    companion object {
        fun load(context: Context, gateway: AndroidLifeGateway, connection: Connection, session: UUID,
                 setup: Setup, openSiteAccess: (RuleDefaults, RuleStore) -> SiteAccessBinding.Binding?): BrowserSessionPolicy {
            val defaults = RuleDefaults.bundled()
            check(defaults.revision == connection.defaultsRevision())
            val engine = RuleEngine(defaults, passkeyEnabled = BrowserSafetySettings.featureEnabled(context))
            val owner = connection.phone().owner().toString()
            val phone = connection.phone().device().toString()
            val preset = if (setup.mode() == Mode.WATCH || setup.preset() == "research") Preset.READ_ONLY else Preset.STANDARD
            val journal = BrowserSessionAudit(context.applicationContext)
            val keys = connection.keys()
            val enrollment = RuleStore.Enrollment(owner, phone, keys.rulesKey(), defaults.revision, keys.rulesSpki())
            val stores = RuleStore(enrollment, AndroidRuleStore(context), Clock.systemUTC(), { key ->
                val origin = Origin.parse(key.target())
                val action = ActionClass.entries.firstOrNull { it.wireName == key.action().wireName() }
                if (origin == null || action == null) StoredDecision.BLOCKED else {
                    val baseline = engine.evaluate(RuleRequest(owner, phone, session.toString(), defaults.revision,
                        origin, action, if (key.session() == null) Preset.STANDARD else preset))
                    StoredDecision.values().firstOrNull { it.wireName() == baseline.wireName } ?: StoredDecision.BLOCKED
                }
            }, { refusal -> journal.record(session, "rule", refusal.reason().name) })
            val observation = stores.observe()
            val response = gateway.rules(connection)
            val safety = runCatching { BrowserSafetyPolicy.parse(response.policy(), session, defaults.revision) }
                .getOrDefault(BrowserSafetyPolicy.denied())
            val snapshot = BrowserRuleSnapshot.importPolicy(response, session, defaults.revision, stores, observation)
            val siteAccess = openSiteAccess(defaults, stores)
            return BrowserSessionPolicy(siteAccess?.engine ?: engine, owner, phone, session, preset, snapshot, journal, safety, siteAccess)
                .also { if (siteAccess != null) InstalledRuleEvaluation.bindOriginInputs(it.engine, it::inputs) }
        }

        fun origin(uri: URI): Origin? = SessionPage.origin(uri)
    }
}

/** Commits the redacted phone audit before a step, history item, or network approval is published. */
private class BrowserSessionAudit(context: Context) : SQLiteOpenHelper(context, "lemma-browser-session-audit", null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE audit (timestamp INTEGER NOT NULL, session TEXT NOT NULL, kind TEXT NOT NULL, " +
            "outcome TEXT NOT NULL, approval_frame_sha256 TEXT, approval_signature_der BLOB)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE audit ADD COLUMN approval_frame_sha256 TEXT")
            db.execSQL("ALTER TABLE audit ADD COLUMN approval_signature_der BLOB")
        }
    }

    fun record(session: UUID, kind: String, outcome: String) = record(session.toString(), kind, outcome)

    @Synchronized
    fun record(session: String, kind: String, outcome: String, approval: ApprovalAuditProof? = null) {
        writableDatabase.insertOrThrow("audit", null, ContentValues().apply {
            put("timestamp", System.currentTimeMillis())
            put("session", session)
            put("kind", kind)
            put("outcome", outcome)
            if (approval != null) {
                put("approval_frame_sha256", approval.frameSha256)
                put("approval_signature_der", approval.signatureDer())
            }
        })
    }
}
