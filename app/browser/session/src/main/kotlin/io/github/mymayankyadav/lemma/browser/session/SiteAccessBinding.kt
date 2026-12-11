package io.github.mymayankyadav.lemma.browser.session

import android.app.Activity
import android.app.Dialog
import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.FrameLayout
import android.widget.Toast
import io.github.mymayankyadav.lemma.browser.features.BrowserProvenancePolicy
import io.github.mymayankyadav.lemma.browser.siteaccess.AndroidSiteAccessAudit
import io.github.mymayankyadav.lemma.browser.siteaccess.AndroidSiteGrantStore
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessApprovalSheet
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator.*
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteGrant
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteGrantStore
import io.github.mymayankyadav.lemma.browser.siteaccess.SignedSiteGrant
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.Connection
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Queued
import io.github.mymayankyadav.lemma.gateway.CommandGateway.SiteAccessWork
import io.github.mymayankyadav.lemma.gateway.CompanionGrantReads
import io.github.mymayankyadav.lemma.gateway.CoreAccess
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Action as StoredAction
import org.lemma.browser.rules.RuleScope
import io.github.mymayankyadav.lemma.gateway.OwnerIntentFence
import io.github.mymayankyadav.lemma.gateway.WireValues
import io.github.mymayankyadav.lemma.gateway.keys.AndroidSiteGrantSigner
import io.github.mymayankyadav.lemma.gateway.keys.ApprovalKeyGateway
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision as StoredDecision
import io.github.mymayankyadav.lemma.gateway.keys.SignedDeviceResult
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.core.InstalledRuleEvaluation
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Decision
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.PhoneAuthority
import org.lemma.browser.rules.Preset
import org.lemma.browser.rules.RuleDefaults
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.RuleRequest
import org.lemma.browser.rules.ScopedRule
import org.lemma.browser.rules.SignedRelaxation
import java.io.IOException
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.function.BooleanSupplier
import java.util.function.Function

/** Installs the authenticated phone receiver independently of the optional Drive window. */
object SiteAccessBinding {
    // Core's command deadline includes transport time. Finish the native decision before that deadline.
    private const val REPLY_SECONDS = 8L
    private const val SETTINGS_REPLY_MILLIS = 15_000L
    private val accounts = ConcurrentHashMap<Connection, AccountAccess>()
    private val historyWorker by lazy {
        Executors.newSingleThreadExecutor { task -> Thread(task, "lemma-site-access-history").apply { isDaemon = true } }
    }

    @JvmStatic
    fun attachSettings(context: Context, gateway: AndroidLifeGateway, connection: Connection,
                       worker: Executor): AutoCloseable? {
        if (Build.VERSION.SDK_INT < 30 || !gateway.siteAccessEnabled() || !gateway.current(connection)) return null
        val defaults = RuleDefaults.bundled()
        check(defaults.revision == connection.defaultsRevision())
        val approval = gateway.approvalKeyRegistration(connection)
        val account = AccountAccess(context, SiteAccessTransport(gateway, connection), enrollment(connection, approval),
            defaults, installedSince(context, defaults.revision), worker, SiteAccessRuleEngine.installed)
        check(accounts.putIfAbsent(connection, account) == null)
        return try {
            account.attach()
            val watch = connection.approvals().observe { registration -> account.rotate(enrollment(connection, registration)) }
            AutoCloseable {
                watch.close()
                accounts.remove(connection, account)
                account.close()
            }
        } catch (failure: Exception) {
            accounts.remove(connection, account)
            account.close()
            throw failure
        }
    }

    @JvmStatic
    fun readSettings(gateway: AndroidLifeGateway, connection: Connection): CompletableFuture<JSONObject> {
        check(gateway.current(connection))
        val account = checkNotNull(accounts[connection])
        return account.list().thenApply { sites ->
            check(account.current())
            JSONObject().put("ok", true).put("owner_id", account.owner.toString())
                .put("sites", JSONArray(sites.map(::siteJson)))
        }
    }

    @JvmStatic
    fun revokeSettings(gateway: AndroidLifeGateway, connection: Connection, request: JSONObject): CompletableFuture<JSONObject> {
        check(gateway.current(connection))
        val account = checkNotNull(accounts[connection])
        check(request.length() == 4 && WireValues.uuid(request, "expected_owner") == account.owner &&
            WireValues.text(request, "revoked_from") == Source.PHONE.wireName)
        val operation = WireValues.uuid(request, "operation_id")
        return account.revokeFromSettings(operation, selector(request.getJSONObject("target"))).thenApply {
            check(account.current())
            JSONObject().put("ok", true).put("owner_id", account.owner.toString())
                .put("operation_id", operation.toString()).put("status", "revoked")
        }
    }

    @JvmStatic
    fun auditAvailable(): Boolean {
        val gateway = AndroidLifeGateway.instance()?.takeIf { it.siteAccessEnabled() } ?: return false
        return runCatching { gateway.beginOwnerIntent().asBoolean }.getOrDefault(false)
    }

    @JvmStatic
    fun openAudit(activity: Activity) {
        val gateway = AndroidLifeGateway.instance()?.takeIf { it.siteAccessEnabled() } ?: return
        val lock = activity.getSystemService(KeyguardManager::class.java) ?: return
        fun visible() = activity.hasWindowFocus() && !activity.isFinishing && !activity.isDestroyed &&
            !lock.isDeviceLocked && !lock.isKeyguardLocked
        val intent = runCatching { gateway.beginOwnerIntent() }.getOrNull() ?: return
        if (!visible()) return
        OwnerIntentFence.submit(intent, historyWorker) {
            checkNotNull(accounts[gateway.connect()]).also { check(it.current()) }
        }.whenComplete { account, failure ->
            activity.runOnUiThread {
                if (!intent.asBoolean || !visible()) return@runOnUiThread
                if (failure != null) {
                    Toast.makeText(activity, "Site access history is unavailable", Toast.LENGTH_SHORT).show()
                } else if (account.current() && account.window.get()?.obscuresPage() != true) {
                    account.openHistory(activity)
                }
            }
        }
    }

    /** Off-main admission for explicit owner capture. Never borrow a guarded session or its temporary grants. */
    internal fun companionRead(core: CoreAccess, gateway: AndroidLifeGateway, connection: Connection,
                               session: UUID, origins: Set<Origin>, watch: InstalledBrowserGateway.BrowserBinding? = null): BooleanSupplier =
        checkNotNull(accounts[connection]).companionRead(core, gateway, session, origins, watch)

    /** The settings receiver owns the only enrolled Personal account. A transition can briefly have none. */
    internal fun personalAccount() = accounts.values.singleOrNull()

    internal interface InstalledRules {
        fun blockSite(origin: String)
        fun siteBlocked(origin: String): Boolean
    }

    internal fun open(activity: Activity, gateway: AndroidLifeGateway, connection: Connection, sessionId: UUID,
                      ends: Instant, defaults: RuleDefaults, localRules: InstalledRules, task: String, canRequest: Boolean,
                      current: () -> Boolean, worker: Executor): Binding? {
        if (!gateway.current(connection)) return null
        val account = accounts[connection]?.takeIf(AccountAccess::current) ?: return null
        check(account.defaults.revision == defaults.revision)
        var signing: AndroidSiteGrantSigner? = null
        val sign = connection.approvals().bindSigner<SiteGrant, CompletableFuture<SignedSiteGrant>> { registration, statement ->
            AndroidSiteGrantSigner(activity, enrollment(connection, registration), registration, worker).let {
                signing = it
                it.sign(statement)
            }
        }
        return Binding(account, sessionId, ends, localRules, task, canRequest, current, Signer(sign::apply),
            { signing?.ownsPromptFocus() == true }, NativeApproval(activity, account.clock), BrowserSafetySettings.featureEnabled(activity))
    }

    private fun enrollment(connection: Connection, approval: ApprovalKeyGateway.Registration): SiteGrantStore.Enrollment {
        val phone = connection.phone()
        check(approval.accountId() == phone.owner() && approval.deviceId() == phone.device())
        val keys = connection.keys()
        return SiteGrantStore.Enrollment(phone.owner().toString(), phone.device().toString(), keys.rulesKey(),
            keys.rulesSpki(), approval.keyId(), approval.publicKeySpki())
    }

    internal class AccountAccess(
        context: Context,
        val transport: SiteAccessTransport,
        initialPin: SiteGrantStore.Enrollment,
        val defaults: RuleDefaults,
        private val installedSince: Instant,
        val worker: Executor,
        val rules: SiteAccessRuleEngine?,
    ) : AutoCloseable {
        private class RevokeReceipt(val selector: Revocation, val expires: Instant) {
            val confirmed = CompletableFuture<Void>()
            @Volatile var settingsPending = false
        }

        @Volatile var pin = initialPin
            private set
        val connection = transport.connection
        val owner: UUID = connection.phone().owner()
        val phone: UUID = connection.phone().device()
        val clock = transport.clock
        val audit = AndroidSiteAccessAudit(context, owner.toString(), phone.toString())
        val store = AndroidSiteGrantStore.open(context, pin, audit)
        val window = AtomicReference<Binding?>()
        // Settings can queue a revoke before its authenticated phone command arrives. Keep its
        // selector fenced even after a UI timeout, until this account commits the revocation.
        private val personalRevocations = ConcurrentHashMap<UUID, Revocation>()
        private val revocationGeneration = java.util.concurrent.atomic.AtomicLong()

        private val receipts = ConcurrentHashMap<UUID, RevokeReceipt>()
        private val closed = AtomicBoolean(false)
        private val history = AtomicReference<Dialog?>()
        private var receiver: AutoCloseable? = null
        private val installed = installedSites(defaults)

        private val rulePersistence = AndroidRuleStore(context)
        private val permanentRules = run {
            val engine = engine()
            val ruleEnrollment = RuleStore.Enrollment(pin.ownerId(), pin.phoneId(), pin.rulesKeyId(),
                defaults.revision, pin.rulesSpki())
            RuleStore(ruleEnrollment, rulePersistence, clock, { key ->
                val origin = Origin.parse(key.target())
                val action = ActionClass.entries.firstOrNull { it.wireName == key.action().wireName() }
                val decision = if (origin == null || action == null) Decision.BLOCKED else engine.evaluate(
                    RuleRequest(pin.ownerId(), pin.phoneId(), "site-access-settings", defaults.revision, origin, action, Preset.STANDARD))
                StoredDecision.values().firstOrNull { it.wireName() == decision.wireName } ?: StoredDecision.BLOCKED
            }, {})
        }
        private val settings = run {
            val engine = engine()
            val localRules = permanentRules
            val mutations = mutations(object : InstalledRules {
                override fun blockSite(origin: String) = localRules.blockSite(origin)
                override fun siteBlocked(origin: String) = localRules.siteBlocked(origin)
            }, null)
            SiteAccessCoordinator.forSettings(pin.ownerId(), pin.phoneId(), policy(engine), store, mutations, audit, clock, worker)
        }

        fun rotate(pin: SiteGrantStore.Enrollment) {
            store.useApprovalKey(pin.approvalKeyId(), pin.approvalSpki())
            this.pin = pin
            val attached = window.get()
            attached?.cancelPending()
            (attached?.coordinator ?: settings).synchronize(attached?.session)
        }

        fun current() = !closed.get() && transport.current()

        fun attach() {
            check(receiver == null && current())
            receiver = connection.commands().installSiteAccess(::sessionless)
            settings.synchronize(null)
        }

        fun engine(passkeyEnabled: Boolean = false, pin: SiteGrantStore.Enrollment = this.pin): RuleEngine {
            val authority = checkNotNull(PhoneAuthority.fromPinnedKey(pin.ownerId(), pin.phoneId(), pin.rulesKeyId(),
                pin.rulesSpki())?.withPinnedPasskey(pin.approvalKeyId(), pin.approvalSpki()))
            return RuleEngine(defaults, authority, passkeyEnabled = passkeyEnabled)
        }

        fun policy(engine: RuleEngine) = object : Policy {
            override fun defaultsRevision() = defaults.revision
            override fun installedSites() = installed
            override fun requestable(origin: String) = Origin.parse(origin)?.let { rules?.requestable(engine, it) } == true
        }

        fun mutations(local: InstalledRules, window: Binding?) = object : Gateway {
            override fun prepareGrant(requestId: String, sessionId: String, grant: SignedSiteGrant,
                                      current: BooleanSupplier): SiteGrantStore.GrantResult? {
                check(this@AccountAccess.current() && current.asBoolean)
                return checkNotNull(window).prepareGrant(requestId, sessionId, grant, current)
            }

            override fun mirrorGrant(delivery: SiteGrantStore.Delivery, current: BooleanSupplier): Boolean {
                val proof = delivery.proof().statement()
                check(proof.ownerId() == owner.toString() && proof.phoneId() == phone.toString())
                check(this@AccountAccess.current() && current.asBoolean)
                return window?.mirrorGrant(delivery, current) == true
            }

            override fun synchronizeGrants(grants: SiteGrantStore.Snapshot, installed: List<SiteEntry>, current: BooleanSupplier) {
                check(this@AccountAccess.current() && current.asBoolean)
                // Claim on this worker. The coordinator is already serializing grant recovery and mutations.
                sendInventory(transport.claimInventory(), grants, installed) { this@AccountAccess.current() && current.asBoolean }
            }

            override fun mirrorRevocation(selector: Revocation, source: Source) {
                error("Production revocations start in Core")
            }

            override fun blockInstalledSite(origin: String) = local.blockSite(origin)
            override fun installedSiteBlocked(origin: String) = local.siteBlocked(origin)
        }

        /** Worker only. Import the lease into a detached copy, never commit an old lease to AndroidRuleStore. */
        fun personalInputs(response: AndroidLifeGateway.RulesSnapshot, enrollment: SiteGrantStore.Enrollment):
                BrowserProvenancePolicy.Local {
            val observation = permanentRules.observe()
            val generation = store.generation()
            val revocations = revocationGeneration.get()
            val policy = BrowserRuleSnapshot.personalPolicy(response, defaults.revision, permanentRules.detached())
            val grants = store.snapshot(null, defaults.revision, clock.instant().epochSecond)
            return BrowserProvenancePolicy.Local(policy, grants,
                current = { !closed.get() && pin === enrollment && window.get() == null && history.get() == null &&
                    permanentRules.stillObserved(observation) && generation == store.generation() &&
                    revocations == revocationGeneration.get() },
                pending = { origin, ids -> personalRevocations.values.any {
                    it.installedOrigin() == origin || it.grantId() in ids
                } })
        }

        private fun fencePersonalRevoke(operation: UUID, selector: Revocation) {
            if (personalRevocations.putIfAbsent(operation, selector) == null) revocationGeneration.incrementAndGet()
        }

        fun list(): CompletableFuture<List<SiteEntry>> = CompletableFuture.supplyAsync({
            check(current())
            val active = window.get()
            val sites = (active?.coordinator ?: settings).list(active?.session)
            check(current())
            withInstalledSince(sites)
        }, worker)

        fun openHistory(activity: Activity) {
            val dialog = SiteAccessHistoryDialog(activity, ::current) { limit, before ->
                CompletableFuture.supplyAsync({
                    check(current())
                    audit.historyRows(limit, before).also { check(current()) }
                }, worker)
            }
            history.getAndSet(dialog)?.dismiss()
            dialog.setOnDismissListener { history.compareAndSet(dialog, null) }
            if (current()) dialog.show() else history.compareAndSet(dialog, null)
        }

        fun revokeFromSettings(operation: UUID, selector: Revocation): CompletableFuture<Void> {
            check(current())
            val receipt = receipt(operation, selector)
            fencePersonalRevoke(operation, selector)
            receipt.settingsPending = true
            transport.wake()
            // A queued delivery may have been applied before the bridge call arrived.
            val reply = receipt.confirmed.thenRun { check(current()) }
            val main = Handler(Looper.getMainLooper())
            val timeout = Runnable { reply.completeExceptionally(IOException("Site access revocation is pending")) }
            main.postDelayed(timeout, SETTINGS_REPLY_MILLIS)
            reply.whenComplete { _, _ -> main.removeCallbacks(timeout) }
            return reply
        }

        fun companionRead(core: CoreAccess, gateway: AndroidLifeGateway, session: UUID,
                          origins: Set<Origin>, watch: InstalledBrowserGateway.BrowserBinding? = null): BooleanSupplier {
            val windowSession = watch?.permit?.session()
            fun ownsWindow(): Boolean {
                val installed = window.get()
                if (watch == null) return installed == null
                return installed != null && !installed.obscuresPage() && watch.gateway === gateway && watch.connection === connection &&
                    CompanionGrantReads.watchWindow(session, watch.permit, installed, watch.policy.siteAccess, watch.commandsActive())
            }
            check(origins.isNotEmpty() && current() && ownsWindow() && history.get() == null)
            val enrollment = pin
            val engine = engine(pin = enrollment)
            val verifier = checkNotNull(rules)
            val before = permanentRules.observe()
            val initial = gateway.rules(connection)
            val sites = CompanionGrantReads.sites(core, connection)
            val local = settings.snapshot(null)
            val proofs = origins.associateWith { origin ->
                check(verifier.requestable(engine, origin))
                val entry = (0 until sites.length()).map(sites::getJSONObject).single { it.get("origin") == origin.value }
                check(entry.get("status") == "active")
                if (installed.any { it.origin() == origin.value }) {
                    check(entry.get("source") == "installed" && entry.get("grant_id") === JSONObject.NULL)
                    null
                } else {
                    check(entry.get("source") == "granted" && entry.get("duration") == "until-revoked")
                    val proof = local.grants().single { it.statement().origin() == origin.value &&
                        it.statement().grantId() == entry.get("grant_id") && it.statement().duration() == SiteGrant.UNTIL_REVOKED }
                    check(CompanionGrantReads.mirrored(core, connection, proof, enrollment.rulesKeyId(), enrollment.approvalKeyId()))
                    proof
                }
            }
            // Core advances revision on membership edits. Refuse a site or group change during grant reads.
            val fresh = gateway.rules(connection)
            check(ownsWindow() && history.get() == null)
            CompanionGrantReads.requireSamePolicy(initial.policy(), fresh.policy(), windowSession)
            val (policy, observation) = synchronized(rulePersistence.transactionLock()) {
                BrowserRuleSnapshot.importPolicy(fresh, windowSession, defaults.revision, permanentRules, before) to permanentRules.observe()
            }
            return BooleanSupplier {
                if (!current() || pin !== enrollment || !ownsWindow() || history.get() != null ||
                    permanentRules.observe() !== observation) return@BooleanSupplier false
                val grants = settings.snapshot(null)
                proofs.all { (origin, proof) ->
                    if (settings.installedSiteBlocked(origin.value) || tightening(origin.value, grants.grants()) ||
                        proof != null && (proof !in grants.grants() || proof.statement().grantId() in grants.revokedGrantIds())) {
                        return@all false
                    }
                    // An attached Watch can tighten an upload's READ. Session choices and temporary grants
                    // cannot supply an allowance missing from the permanent Personal source decision below.
                    if (windowSession != null && policy.scoped(origin.value, StoredAction.READ, true)?.let {
                            it != StoredDecision.ALLOW && it != StoredDecision.SESSION_ONLY
                        } == true) return@all false
                    val request = RuleRequest(owner.toString(), phone.toString(), session.toString(), policy.revision(),
                        origin, ActionClass.READ, Preset.STANDARD)
                    val site = policy.scoped(origin.value, StoredAction.READ, false)?.let { stored ->
                        ScopedRule(request.ownerId, origin, request.action, RuleScope.SITE, null,
                            Decision.entries.single { it.wireName == stored.wireName() })
                    }
                    // Only the source READ is a page operation. The Send itself is a separately signed Core upload.
                    verifier.evaluate(engine, request, site, null, null, listOfNotNull(proof), grants.revokedGrantIds())
                        .decision in setOf(Decision.ALLOW, Decision.SESSION_ONLY)
                }
            }
        }

        fun tightening(origin: String, grants: List<SignedSiteGrant> = emptyList()): Boolean {
            val now = clock.instant()
            return receipts.values.any { receipt ->
                receipt.settingsPending && !receipt.confirmed.isDone && now.isBefore(receipt.expires) &&
                    (receipt.selector.installedOrigin() == origin || grants.any {
                        val grant = it.statement()
                        grant.origin() == origin && grant.grantId() == receipt.selector.grantId()
                    })
            }
        }

        private fun sessionless(work: SiteAccessWork): CompletableFuture<Void> = when (work.claim().kind()) {
            Kind.SITE_ACCESS_LIST -> CompletableFuture.runAsync({ pendingInventory(work) }, worker)
            Kind.SITE_ACCESS_REVOKE -> applyRevocation(work)
            else -> failed(IllegalArgumentException("Unsupported site access command"))
        }

        private fun pendingInventory(work: SiteAccessWork) {
            val active = window.get()
            val coordinator = active?.coordinator ?: settings
            val session = active?.session
            fun snapshot(): SiteGrantStore.Snapshot {
                val state = coordinator.snapshot(session)
                return SiteGrantStore.Snapshot(state.grants().filter { it.statement().grantId() !in state.revokedGrantIds() },
                    state.revokedGrantIds())
            }
            fun sites() = coordinator.list(session).filter { it.source() == SiteSource.INSTALLED && it.status() == SiteStatus.ACTIVE }
            val grants = snapshot()
            val installed = sites()
            sendInventory(work, grants, installed) { current() && active === window.get() && grants == snapshot() && installed == sites() }
        }

        private fun sendInventory(work: SiteAccessWork, grants: SiteGrantStore.Snapshot, installed: List<SiteEntry>,
                                  current: () -> Boolean) {
            val claim = transport.claim(work, Kind.SITE_ACCESS_LIST)
            check(work.claim().args().length() == 0)
            val result = claim.sign(current) { completed ->
                SiteAccessResultEnvelope.list(claim.id, completed, defaults.revision, withInstalledSince(installed),
                    grants, pin.approvalKeyId())
            }
            check(claim.deliver(result, current)) { "Core did not accept the site access inventory" }
        }

        private fun applyRevocation(work: SiteAccessWork): CompletableFuture<Void> {
            val claim = transport.claim(work, Kind.SITE_ACCESS_REVOKE)
            val args = work.claim().args()
            check(current() && args.length() == 3)
            val operation = WireValues.uuid(args, "operation_id")
            val target = selector(args.getJSONObject("target"))
            val from = WireValues.text(args, "revoked_from")
            val source = listOf(Source.PHONE, Source.WEB, Source.IPAD).single { it.wireName == from }
            val receipt = receipt(operation, target)
            fencePersonalRevoke(operation, target)
            val active = window.get()
            val coordinator = active?.coordinator ?: settings
            return coordinator.revokeFromCommand(operation.toString(), target, source, active?.session).thenAcceptAsync({ result ->
                check(result.revoked())
                personalRevocations.remove(operation, target)
                val signed = claim.sign(::current) { completed -> SiteAccessResultEnvelope.revoke(claim.id, completed, operation) }
                check(claim.deliver(signed, ::current)) { "Core did not accept the site access revocation" }
                receipt.confirmed.complete(null)
            }, worker)
        }

        private fun receipt(operation: UUID, selector: Revocation): RevokeReceipt {
            val now = clock.instant()
            receipts.entries.removeIf { !now.isBefore(it.value.expires) }
            return receipts.computeIfAbsent(operation) { RevokeReceipt(selector, now.plusSeconds(120)) }
                .also { check(it.selector == selector) }
        }

        private fun withInstalledSince(entries: List<SiteEntry>) = entries.map { entry ->
            if (entry.source() == SiteSource.INSTALLED) {
                SiteEntry(entry.origin(), entry.source(), entry.level(), entry.duration(), installedSince, entry.grantId(), entry.status())
            } else entry
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            history.getAndSet(null)?.let { dialog -> Handler(Looper.getMainLooper()).post(dialog::dismiss) }
            try {
                receiver?.close()
            } finally {
                try {
                    window.getAndSet(null)?.close()
                } finally {
                    receipts.values.forEach { it.confirmed.completeExceptionally(IOException("The account changed")) }
                    receipts.clear()
                    audit.close()
                }
            }
        }
    }

    internal class Binding(
        private val account: AccountAccess,
        private val sessionId: UUID,
        ends: Instant,
        localRules: InstalledRules,
        private val task: String,
        private val canRequest: Boolean,
        current: () -> Boolean,
        signer: Signer,
        private val ownsPromptFocus: () -> Boolean,
        private val approval: NativeApproval,
        private val passkeyEnabled: Boolean = false,
    ) : AutoCloseable {
        private class RequestDelivery(val command: Queued, val request: Request, @Volatile var claim: SiteAccessTransport.Claim) {
            var decision: CompletableFuture<Result>? = null
            var reporting: CompletableFuture<Void>? = null
            var refusal: SignedDeviceResult? = null
            @Volatile var delivered = false
        }

        private val ended = AtomicBoolean(false)
        private val closed = AtomicBoolean(false)
        private val requested = mutableSetOf<String>()
        private val claims = ConcurrentHashMap<String, RequestDelivery>()
        private val localRequests = ConcurrentHashMap.newKeySet<String>()
        internal val session = Session(sessionId.toString(), ends) { !ended.get() && account.current() && current() }
        private val main = Handler(Looper.getMainLooper())
        private var receiver: AutoCloseable? = null
        private val initialKey = account.pin
        val engine = account.engine(passkeyEnabled, initialKey)
        internal val coordinator = SiteAccessCoordinator(account.owner.toString(), account.phone.toString(),
            account.policy(engine), account.store, signer, approval, account.mutations(localRules, this), account.audit,
            account.clock, Executor { main.post(it) }, account.worker)

        init { InstalledRuleEvaluation.bind(engine, ::evaluate, ::authenticating, ::effectsAvailable) }

        fun attach() {
            if (ended.get() || !account.current()) return
            check(account.window.get() === this || account.window.compareAndSet(null, this))
            try {
                if (canRequest && receiver == null) {
                    receiver = account.connection.commands().openSiteAccessRequest(sessionId, ::receive)
                }
            } catch (failure: RuntimeException) {
                account.window.compareAndSet(this, null)
                throw failure
            }
            coordinator.synchronize(session)
        }

        fun cancelPending() = coordinator.cancelPending()
        fun authenticating() = ownsPromptFocus()
        fun obscuresPage() = approval.obscuresPage()
        fun installedSiteBlocked(origin: String) = account.tightening(origin) || coordinator.installedSiteBlocked(origin)
        private fun effectsAvailable() = !obscuresPage() && runCatching { session.current().asBoolean }.getOrDefault(false)

        private fun receive(work: SiteAccessWork): CompletableFuture<Void> {
            val claim = account.transport.claim(work, Kind.SITE_ACCESS_REQUEST, sessionId)
            check(canRequest && session.current().asBoolean)
            val args = work.claim().args()
            val request = WireValues.uuid(args, "request_id")
            val level = listOf(Level.READ_ONLY, Level.EVERYDAY).singleOrNull { it.wireName == args.opt("level") }
            val input = Request(request.toString(), args.opt("origin") as? String,
                level.takeIf { args.length() == 4 && account.rules != null }, args.opt("reason") as? String, Source.CHAT)
            val now = account.clock.instant()
            claims.entries.removeIf { !now.isBefore(it.value.claim.expires) }
            val delivery = claims.computeIfAbsent(input.id()) { RequestDelivery(work.command(), input, claim) }
            synchronized(delivery) {
                check(delivery.command == work.command() && delivery.request == input)
                delivery.reporting?.takeUnless { it.isCompletedExceptionally }?.let { return it }
                delivery.claim = claim
                val live = Session(session.id(), session.expires()) { requestCurrent(delivery) }
                val decision = delivery.decision ?: coordinator.request(input, live, claim.expires.minusSeconds(REPLY_SECONDS))
                    .also { delivery.decision = it }
                val result = decision.handle { value, failure -> value to failure }.thenComposeAsync({ (reply, failure) ->
                    when {
                        delivery.delivered -> done()
                        failure != null || reply.granted() -> {
                            // A durable grant whose transport was interrupted can only replay its persisted bytes.
                            coordinator.synchronize(session).thenRun { check(delivery.delivered) }
                        }
                        else -> {
                            val verified = delivery.claim
                            val exact = delivery.refusal ?: verified.sign({ requestCurrent(delivery) }) { completed ->
                                SiteAccessResultEnvelope.refused(verified.id, completed, request, checkNotNull(reply.refusal()))
                            }.also { delivery.refusal = it }
                            check(verified.deliver(exact) { requestCurrent(delivery) }) { "Core did not accept the site access refusal" }
                            delivery.delivered = true
                            done()
                        }
                    }
                }, account.worker)
                delivery.reporting = result
                return result
            }
        }

        private fun requestCurrent(delivery: RequestDelivery) =
            session.current().asBoolean && account.window.get() === this && delivery.claim.current()

        internal fun prepareGrant(requestId: String, sessionId: String, grant: SignedSiteGrant,
                                  current: BooleanSupplier): SiteGrantStore.GrantResult? {
            check(session.id() == sessionId)
            if (requestId in localRequests) return null
            val delivery = checkNotNull(claims[requestId])
            val claim = delivery.claim
            val signed = claim.sign({ current.asBoolean && requestCurrent(delivery) }) { completed ->
                SiteAccessResultEnvelope.granted(claim.id, completed, UUID.fromString(requestId), grant, account.pin.approvalKeyId())
            }
            return SiteGrantStore.GrantResult(signed.resultUtf8(), signed.signatureDer())
        }

        internal fun mirrorGrant(delivery: SiteGrantStore.Delivery, current: BooleanSupplier): Boolean {
            val request = claims[delivery.requestId()] ?: return false
            if (delivery.sessionId() != session.id() || !requestCurrent(request)) return false
            val exact = checkNotNull(delivery.result())
            return request.claim.deliver(exact.resultUtf8(), exact.signatureDer()) {
                requestCurrent(request) && current.asBoolean
            }.also { if (it) request.delivered = true }
        }

        private fun evaluate(engine: RuleEngine, request: RuleRequest, site: ScopedRule?, sessionRule: ScopedRule?,
                             relaxation: SignedRelaxation?, forStep: Boolean): Decision {
            if (!effectsAvailable() || installedSiteBlocked(request.origin.value)) return Decision.BLOCKED
            val rules = account.rules ?: return engine.evaluate(request, site, sessionRule, relaxation)
            val snapshot = try { coordinator.snapshot(session) } catch (_: IllegalStateException) { return Decision.BLOCKED }
            if (account.tightening(request.origin.value, snapshot.grants())) return Decision.BLOCKED
            val key = account.pin
            val grantEngine = if (key === initialKey) engine else account.engine(passkeyEnabled, key)
            val evaluation = rules.evaluate(grantEngine, request, site, sessionRule, relaxation, snapshot.grants(), snapshot.revokedGrantIds())
            if (canRequest && forStep && evaluation.unlisted && session.current().asBoolean) requestForStep(request.origin.value)
            return evaluation.decision
        }

        private fun requestForStep(origin: String) {
            if (!synchronized(requested) { requested.add(origin) }) return
            fun release() { synchronized(requested) { requested.remove(origin) } }
            try {
                account.worker.execute {
                    if (!session.current().asBoolean) { release(); return@execute }
                    val id = UUID.randomUUID().toString()
                    localRequests.add(id)
                    try {
                        coordinator.request(Request(id, origin, Level.READ_ONLY, task, Source.STEP), session)
                            .whenComplete { _, _ -> localRequests.remove(id); release() }
                    } catch (_: Exception) {
                        localRequests.remove(id)
                        release()
                    }
                }
            } catch (_: RejectedExecutionException) { release() }
        }

        fun end() {
            if (!ended.compareAndSet(false, true)) return
            account.window.compareAndSet(this, null)
            receiver?.close()
            receiver = null
            try {
                coordinator.endSession(session)
                if (account.current() && account.window.get() == null) coordinator.synchronize(null)
            } finally {
                claims.clear()
                localRequests.clear()
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try { end() } finally { InstalledRuleEvaluation.unbind(engine) }
        }
    }

    internal class NativeApproval(private val activity: Activity, private val clock: Clock) : Approval {
        private var sheet: SiteAccessApprovalSheet? = null
        private val covered = AtomicBoolean(false)

        fun obscuresPage() = covered.get()

        override fun show(origin: String, reason: String, current: BooleanSupplier,
                          sign: Function<Selection, CompletableFuture<SignedSiteGrant>>): CompletableFuture<ApprovalResult> =
            show(origin, reason, null, current, sign)

        override fun show(origin: String, reason: String, answerBy: Instant?, current: BooleanSupplier,
                          sign: Function<Selection, CompletableFuture<SignedSiteGrant>>): CompletableFuture<ApprovalResult> {
            val content = checkNotNull(activity.findViewById<FrameLayout>(android.R.id.content))
            val ui = sheet ?: SiteAccessApprovalSheet(content, covered::set).also { sheet = it }
            val deadline = answerBy?.let {
                SystemClock.elapsedRealtime() + java.time.Duration.between(clock.instant(), it).toMillis().coerceAtLeast(0)
            } ?: Long.MAX_VALUE
            return ui.show(origin, reason, current, { sign.apply(it.selection()) }, deadline).thenApply { result ->
                ApprovalResult(result.selection()?.selection(), result.approval(), result.refusal()?.let { Refusal.valueOf(it.name) })
            }
        }

        override fun dismiss() { sheet?.dismiss() }

        private fun SiteAccessApprovalSheet.Selection.selection() = Selection(
            Level.values().single { it.wireName == level() }, Duration.values().single { it.wireName == duration() })
    }

    private fun selector(target: JSONObject): Revocation {
        check(target.length() == 2)
        return when (WireValues.text(target, "kind")) {
            "grant" -> Revocation(WireValues.text(target, "grant_id").also { check(SiteGrant.validId(it)) }, null)
            "installed" -> Revocation(null, WireValues.text(target, "origin").also { check(SiteGrant.isCanonicalOrigin(it)) })
            else -> throw IllegalArgumentException("Invalid site access target")
        }
    }

    private fun siteJson(site: SiteEntry) = JSONObject()
        .put("origin", site.origin()).put("source", site.source().name.lowercase(java.util.Locale.ROOT))
        .put("level", site.level().wireName).put("duration", site.duration().wireName).put("since", site.since().toString())
        .put("grant_id", site.grantId() ?: JSONObject.NULL).put("status", site.status().wireName)

    @Synchronized
    @Suppress("DEPRECATION")
    private fun installedSince(context: Context, revision: String): Instant {
        val prefs = context.getSharedPreferences("lemma.site-access.installed", Context.MODE_PRIVATE)
        val saved = prefs.getLong(revision, -1)
        if (saved >= 0) return Instant.ofEpochSecond(saved)
        val updated = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime / 1_000
        val since = minOf(updated, Instant.now().epochSecond)
        check(prefs.edit().putLong(revision, since).commit())
        return Instant.ofEpochSecond(since)
    }

    // RuleDefaults has no installed-site enumeration. Use the same validated and pinned bundled table.
    private fun installedSites(defaults: RuleDefaults): List<InstalledSite> {
        val bytes = checkNotNull(RuleDefaults::class.java.getResourceAsStream("/site-rules.defaults.yaml")).use { it.readBytes() }
        val revision = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        check(defaults.revision == revision)
        return bytes.toString(Charsets.US_ASCII).lineSequence().dropWhile { it != "sites:" }.drop(1)
            .takeWhile { it.isEmpty() || it.startsWith("  ") || it.startsWith("# ") }
            .filter { it.startsWith("  ") }.map { row ->
                val origin = checkNotNull(Origin.parse(row.trimStart().substringBeforeLast(": "))).value
                val level = when (row.substringAfterLast(": ")) {
                    "reference" -> Level.READ_ONLY
                    "general" -> Level.EVERYDAY
                    "transaction" -> Level.TRANSACTION
                    else -> error("Unknown installed site group")
                }
                InstalledSite(origin, level)
            }.toList()
    }

    private fun done() = CompletableFuture.completedFuture<Void>(null)
    private fun <T> failed(failure: Throwable) = CompletableFuture<T>().apply { completeExceptionally(failure) }
}
