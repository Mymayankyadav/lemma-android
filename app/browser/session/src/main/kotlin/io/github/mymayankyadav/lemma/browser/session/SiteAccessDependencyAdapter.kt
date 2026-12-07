package io.github.mymayankyadav.lemma.browser.session

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Build
import android.os.Looper
import android.widget.FrameLayout
import io.github.mymayankyadav.lemma.browser.siteaccess.AndroidSiteAccessAudit
import io.github.mymayankyadav.lemma.browser.siteaccess.AndroidSiteGrantStore
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessApprovalSheet
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator.*
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteGrantStore
import io.github.mymayankyadav.lemma.browser.siteaccess.SignedSiteGrant
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.Connection
import io.github.mymayankyadav.lemma.gateway.keys.AndroidSiteGrantSigner
import io.github.mymayankyadav.lemma.gateway.keys.ApprovalKeyGateway
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision as StoredDecision
import io.github.mymayankyadav.lemma.gateway.keys.SignedDeviceResult
import org.lemma.browser.core.InstalledRuleEvaluation
import org.lemma.browser.rules.Decision
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.Preset
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.PhoneAuthority
import org.lemma.browser.rules.RuleDefaults
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.RuleRequest
import org.lemma.browser.rules.ScopedRule
import org.lemma.browser.rules.SignedRelaxation
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.BooleanSupplier
import java.util.function.Function

/** Pending B27, A19 and OS-L38 bindings. A Kit without these capabilities keeps A8's installed policy. */
internal object SiteAccessDependencyAdapter {
    interface B27 {
        fun requestable(engine: RuleEngine, origin: Origin): Boolean
        fun evaluateStep(engine: RuleEngine, request: RuleRequest, canonicalStepSummary: ByteArray?,
                         site: ScopedRule?, session: ScopedRule?, relaxation: SignedRelaxation?,
                         grants: List<SignedSiteGrant>, revokedGrantIds: Set<String>): Evaluation
    }

    enum class UnlistedOriginBlockReason { NOT_LISTED, NEVER_ASK, GRANT_INVALID }
    data class Evaluation(val decision: Decision, val blockedReason: UnlistedOriginBlockReason?)

    fun interface A19 {
        /** The A18 registration pinned to this verified connection. */
        fun approvalRegistration(connection: Connection): ApprovalKeyGateway.Registration
    }

    /** The verified claim stays bound to the local owner context through device-result acknowledgment. */
    data class QueuedCommand(val commandId: UUID, val deviceId: UUID, val issuedAt: Instant, val expiresAt: Instant,
                             val protocolVersion: Int, val sessionId: UUID?, val current: BooleanSupplier)

    data class RequestClaim(val command: QueuedCommand, val requestId: UUID, val sessionId: UUID)

    data class QueuedRequest(val claim: RequestClaim, val origin: String, val level: Level, val reason: String)

    data class QueuedRevoke(val command: QueuedCommand, val operationId: UUID, val selector: Revocation, val source: Source)
    data class PhoneRevoke(val operationId: UUID, val selector: Revocation)
    data class RevokeReceipt(val operationId: UUID, val status: String = "revoked")

    interface OsL38 {
        fun enabled(connection: Connection): Boolean
        fun attach(connection: Connection, session: UUID, receiver: Receiver): AutoCloseable
        fun attachSettings(connection: Connection, receiver: Settings): AutoCloseable
        /** Replay exact persisted bytes. True means HTTP 204; false means the command needs inventory reconciliation.
         * Transport ambiguity throws. Never regenerate a signature or treat HTTP 409 as acknowledgment. */
        fun mirrorGrant(connection: Connection, delivery: SiteGrantStore.Delivery, current: BooleanSupplier): Boolean
        /** Apply queued revokes first, then claim the sessionless protocol-1 inventory command via
         * life_site_access_sync and life_phone_command. Send the callback's exact result and require HTTP 204. */
        fun synchronizeSiteAccess(connection: Connection, current: BooleanSupplier,
                                  signResult: (QueuedCommand) -> SignedDeviceResult)
        fun mirrorPhoneRevocation(connection: Connection, selector: Revocation)
        /** Resolve the already-created owner operation to its authenticated queued device command. */
        fun resolvePhoneRevocation(connection: Connection, request: PhoneRevoke): CompletableFuture<QueuedRevoke>
        /** Upload the exact signed result for this claim while current and require HTTP 204. */
        fun acknowledgeRevocation(connection: Connection, command: QueuedRevoke, result: SignedDeviceResult,
                                  current: BooleanSupplier): CompletableFuture<Unit>
        fun installedSiteSince(connection: Connection, defaultsRevision: String): Map<String, Instant>
        fun publishWhatItSaw(connection: Connection, rowId: Long, row: AuditRow)

    }

    /** OS-L38 binds these to authenticated device commands and the same-account native settings bridge. */
    interface Settings {
        fun siteAccessList(): CompletableFuture<List<SiteEntry>>
        fun siteAccessRevoke(request: PhoneRevoke): CompletableFuture<RevokeReceipt>
        fun deviceSiteAccessRevoke(command: QueuedRevoke): CompletableFuture<RevokeReceipt>
    }

    interface Receiver : Settings {
        /** This request uses the Drive session and protocol 2 for both granted and refused results. */
        fun siteAccessRequest(command: QueuedRequest): CompletableFuture<Result>
    }

    data class Dependencies(val rules: B27, val approvals: A19, val gateway: OsL38)

    @Volatile private var installed: Dependencies? = null
    private val windows = ConcurrentHashMap<Connection, Binding>()

    // The continuation supplies the real B27/A19/OS-L38 calls here. Site access defaults off.
    fun install(dependencies: Dependencies, siteAccessEnabled: Boolean = false) {
        installed = dependencies.takeIf { siteAccessEnabled }
    }

    interface InstalledRules {
        fun blockSite(origin: String)
        fun siteBlocked(origin: String): Boolean
    }

    fun open(activity: Activity, gateway: AndroidLifeGateway, connection: Connection, sessionId: UUID,
             ends: Instant, defaults: RuleDefaults, localRules: InstalledRules, task: String, canRequest: Boolean, current: () -> Boolean,
             worker: Executor): Binding? {
        val ports = installed ?: return null
        if (Build.VERSION.SDK_INT < 30 || !ports.gateway.enabled(connection) || !gateway.current(connection)) return null
        check(defaults.revision == connection.defaultsRevision())
        val approvalKey = ports.approvals.approvalRegistration(connection)
        val pin = enrollment(connection, approvalKey)
        val engine = engine(defaults, pin)
        val approval = NativeApproval(activity)
        val signer = AndroidSiteGrantSigner(activity, pin, approvalKey, worker)
        val store = AndroidSiteGrantStore.open(activity, pin)
        val isConnectionCurrent = { installed === ports && gateway.current(connection) && ports.gateway.enabled(connection) }
        return Binding(ports, connection, sessionId, ends, defaults, engine, localRules, task, canRequest, current,
            isConnectionCurrent, Signer(signer::sign), signer::ownsPromptFocus, approvalKey.keyId(), approval, store,
            Journal(activity, ports, connection, isConnectionCurrent, worker), worker)
    }

    /** The first-party owner bridge and device listener can tighten access with no Drive window. */
    fun attachSettings(context: Context, gateway: AndroidLifeGateway, connection: Connection,
                       worker: Executor): AutoCloseable? {
        val ports = installed ?: return null
        if (!ports.gateway.enabled(connection) || !gateway.current(connection)) return null
        val defaults = RuleDefaults.bundled()
        check(defaults.revision == connection.defaultsRevision())
        val pin = enrollment(connection, ports.approvals.approvalRegistration(connection))
        val engine = engine(defaults, pin)
        val connected = { installed === ports && gateway.current(connection) && ports.gateway.enabled(connection) }
        val store = AndroidSiteGrantStore.open(context, pin)
        val journal = Journal(context, ports, connection, connected, worker)
        val ruleEnrollment = RuleStore.Enrollment(pin.ownerId(), pin.phoneId(), pin.rulesKeyId(), defaults.revision, pin.rulesSpki())
        val localRules = RuleStore(ruleEnrollment, AndroidRuleStore(context), Clock.systemUTC(), { key ->
            val origin = Origin.parse(key.target())
            val action = ActionClass.entries.firstOrNull { it.wireName == key.action().wireName() }
            if (origin == null || action == null) StoredDecision.BLOCKED else {
                val decision = engine.evaluate(RuleRequest(pin.ownerId(), pin.phoneId(), "site-access-settings",
                    defaults.revision, origin, action, Preset.STANDARD))
                StoredDecision.values().first { it.wireName() == decision.wireName }
            }
        }, {})
        val installedRules = object : InstalledRules {
            override fun blockSite(origin: String) = localRules.blockSite(origin)
            override fun siteBlocked(origin: String) = localRules.siteBlocked(origin)
        }
        val coordinator = SiteAccessCoordinator.forSettings(pin.ownerId(), pin.phoneId(), policy(ports, defaults, engine), store,
            mutations(ports, connection, installedRules, connected, approvalKeyId = pin.approvalKeyId()),
            journal, Clock.systemUTC(), worker)
        val receiver = object : Settings {
            override fun siteAccessList(): CompletableFuture<List<SiteEntry>> {
                check(connected())
                journal.flush()
                return windows[connection]?.siteAccessList() ?: coordinator.synchronize(null).thenApply {
                    check(connected())
                    withInstalledSince(ports, connection, coordinator.list(null))
                }
            }

            override fun siteAccessRevoke(request: PhoneRevoke): CompletableFuture<RevokeReceipt> {
                check(connected())
                return windows[connection]?.siteAccessRevoke(request)
                    ?: phoneRevoke(ports, connection, coordinator, request, null, connected)
            }

            override fun deviceSiteAccessRevoke(command: QueuedRevoke): CompletableFuture<RevokeReceipt> {
                check(connected())
                return windows[connection]?.deviceSiteAccessRevoke(command)
                    ?: revokeCommand(ports, connection, coordinator, command, null, connected)
            }
        }
        return try {
            val settings = ports.gateway.attachSettings(connection, receiver)
            receiver.siteAccessList() // Restore/reconcile before exposing a locally recovered inventory.
            journal.flush()
            AutoCloseable { try { settings.close() } finally { journal.close() } }
        } catch (failure: RuntimeException) {
            journal.close()
            throw failure
        }
    }

    private fun enrollment(connection: Connection, approval: ApprovalKeyGateway.Registration): SiteGrantStore.Enrollment {
        val phone = connection.phone()
        check(approval.accountId() == phone.owner() && approval.deviceId() == phone.device())
        val keys = connection.keys()
        return SiteGrantStore.Enrollment(phone.owner().toString(), phone.device().toString(), keys.rulesKey(),
            keys.rulesSpki(), approval.keyId(), approval.publicKeySpki())
    }

    private fun engine(defaults: RuleDefaults, pin: SiteGrantStore.Enrollment): RuleEngine {
        val authority = checkNotNull(PhoneAuthority.fromPinnedKey(pin.ownerId(), pin.phoneId(), pin.rulesKeyId(),
            pin.rulesSpki())?.withPinnedPasskey(pin.approvalKeyId(), pin.approvalSpki()))
        return RuleEngine(defaults, authority)
    }

    private fun policy(ports: Dependencies, defaults: RuleDefaults, engine: RuleEngine) = object : Policy {
        override fun defaultsRevision() = defaults.revision
        override fun installedSites() = SiteAccessDependencyAdapter.installedSites(defaults)
        override fun requestable(origin: String) = Origin.parse(origin)?.let { ports.rules.requestable(engine, it) } == true
    }

    private fun mutations(ports: Dependencies, connection: Connection, local: InstalledRules, connected: () -> Boolean,
                          grantClaim: ((String, String) -> RequestClaim?)? = null, approvalKeyId: String? = null) = object : Gateway {
        override fun prepareGrant(requestId: String, sessionId: String, grant: SignedSiteGrant,
                                  current: BooleanSupplier): SiteGrantStore.GrantResult? {
            check(connected() && current.asBoolean)
            val claim = checkNotNull(grantClaim).invoke(requestId, sessionId) ?: return null
            val command = claim.command
            val stillCurrent = BooleanSupplier {
                current.asBoolean && connected() && command.isCurrentFor(connection, 2, claim.sessionId)
            }
            val result = signResult(connection, command, stillCurrent) { completed ->
                SiteAccessResultEnvelope.granted(command.commandId, completed, claim.requestId, grant, checkNotNull(approvalKeyId))
            }
            return SiteGrantStore.GrantResult(result.resultUtf8(), result.signatureDer())
        }

        override fun mirrorGrant(delivery: SiteGrantStore.Delivery, current: BooleanSupplier): Boolean {
            val proof = delivery.proof().statement()
            check(proof.ownerId() == connection.phone().owner().toString() && proof.phoneId() == connection.phone().device().toString())
            val stillCurrent = BooleanSupplier { connected() && current.asBoolean }
            check(stillCurrent.asBoolean)
            return ports.gateway.mirrorGrant(connection, delivery, stillCurrent)
        }

        override fun synchronizeGrants(grants: SiteGrantStore.Snapshot, installed: List<SiteEntry>, current: BooleanSupplier) {
            val stillCurrent = BooleanSupplier { connected() && current.asBoolean }
            check(stillCurrent.asBoolean)
            ports.gateway.synchronizeSiteAccess(connection, stillCurrent) { command ->
                val claimCurrent = BooleanSupplier { stillCurrent.asBoolean && command.isCurrentFor(connection, 1) }
                check(claimCurrent.asBoolean)
                val installedWithSince = withInstalledSince(ports, connection, installed)
                signResult(connection, command, claimCurrent) { completed ->
                    SiteAccessResultEnvelope.list(command.commandId, completed, connection.defaultsRevision(),
                        installedWithSince, grants, checkNotNull(approvalKeyId))
                }
            }
        }

        override fun mirrorRevocation(selector: Revocation, source: Source) {
            check(connected())
            // Core has already tightened a queued web or iPad revoke. Its receiver answers that command.
            if (source == Source.PHONE) ports.gateway.mirrorPhoneRevocation(connection, selector)
        }

        override fun blockInstalledSite(origin: String) = local.blockSite(origin)
        override fun installedSiteBlocked(origin: String) = local.siteBlocked(origin)
    }

    private fun QueuedCommand.isCurrentFor(connection: Connection, protocol: Int, session: UUID? = null): Boolean {
        val now = Instant.now()
        return protocolVersion == protocol && sessionId == session && deviceId == connection.phone().device()
            && !now.isBefore(issuedAt) && now.isBefore(expiresAt) && current.asBoolean
    }

    private fun signResult(connection: Connection, command: QueuedCommand, current: BooleanSupplier,
                           encode: (Instant) -> ByteArray): SignedDeviceResult {
        check(current.asBoolean)
        val context = SignedDeviceResult.Context(connection.phone().owner(), command.deviceId, command.commandId, command.sessionId)
        val bytes = encode(Instant.now())
        check(current.asBoolean)
        val signed = connection.keys().signer().sign(context, bytes)
        check(current.asBoolean)
        return signed
    }

    private fun phoneRevoke(ports: Dependencies, connection: Connection, coordinator: SiteAccessCoordinator,
                            request: PhoneRevoke, session: Session?, connected: () -> Boolean): CompletableFuture<RevokeReceipt> {
        check(connected())
        // This is already the same-account Settings operation. Tighten at receipt, including when
        // resolving its queued command is offline; resolving identity must never extend access.
        return coordinator.revokeFromCommand(request.selector, Source.PHONE, session).thenCompose { result ->
            check(result.revoked() && connected())
            ports.gateway.resolvePhoneRevocation(connection, request)
        }.thenCompose { command ->
            check(command.operationId == request.operationId && command.selector == request.selector && command.source == Source.PHONE)
            acknowledgeRevoke(ports, connection, command, connected)
        }
    }

    private fun revokeCommand(ports: Dependencies, connection: Connection, coordinator: SiteAccessCoordinator, command: QueuedRevoke,
                              session: Session?, connected: () -> Boolean): CompletableFuture<RevokeReceipt> {
        check(connected() && command.command.isCurrentFor(connection, 1)
            && command.source in setOf(Source.PHONE, Source.WEB, Source.IPAD))
        return coordinator.revokeFromCommand(command.selector, command.source, session).thenCompose { result ->
            check(result.revoked())
            acknowledgeRevoke(ports, connection, command, connected)
        }
    }

    private fun acknowledgeRevoke(ports: Dependencies, connection: Connection, revoke: QueuedRevoke,
                                  connected: () -> Boolean): CompletableFuture<RevokeReceipt> {
        val claim = revoke.command
        val current = BooleanSupplier { connected() && claim.isCurrentFor(connection, 1) }
        val result = signResult(connection, claim, current) { completed ->
            SiteAccessResultEnvelope.revoke(claim.commandId, completed, revoke.operationId)
        }
        return ports.gateway.acknowledgeRevocation(connection, revoke, result, current).thenApply {
            RevokeReceipt(revoke.operationId)
        }
    }

    private fun withInstalledSince(ports: Dependencies, connection: Connection, entries: List<SiteEntry>): List<SiteEntry> {
        if (entries.none { it.source() == SiteSource.INSTALLED }) return entries
        val installed = ports.gateway.installedSiteSince(connection, connection.defaultsRevision())
        return entries.map { entry ->
            if (entry.source() != SiteSource.INSTALLED) entry else {
                val since = checkNotNull(installed[entry.origin()]) { "Missing installed site timestamp" }
                check(since.nano == 0)
                SiteEntry(entry.origin(), entry.source(), entry.level(), entry.duration(), since, entry.grantId(), entry.status())
            }
        }
    }

    class Binding internal constructor(
        private val ports: Dependencies,
        private val connection: Connection,
        private val sessionId: UUID,
        ends: Instant,
        defaults: RuleDefaults,
        val engine: RuleEngine,
        localRules: InstalledRules,
        private val task: String,
        private val canRequest: Boolean,
        current: () -> Boolean,
        private val connected: () -> Boolean,
        signer: Signer,
        private val ownsPromptFocus: () -> Boolean,
        approvalKeyId: String,
        private val approval: NativeApproval,
        store: SiteGrantStore,
        private val audit: Journal,
        private val worker: Executor,
    ) : Receiver, AutoCloseable {
        private data class PendingClaim(val claim: RequestClaim, val source: Source)

        private val ended = AtomicBoolean(false)
        private val closed = AtomicBoolean(false)
        private val requested = mutableSetOf<String>()
        private val claims = ConcurrentHashMap<UUID, PendingClaim>()
        private val localRequests = ConcurrentHashMap.newKeySet<UUID>()
        private val session = Session(sessionId.toString(), ends) { !ended.get() && connected() && current() }
        private val main = Handler(Looper.getMainLooper())
        private var transport: AutoCloseable? = null
        private val coordinator = SiteAccessCoordinator(connection.phone().owner().toString(),
            connection.phone().device().toString(), policy(ports, defaults, engine), store, signer, approval,
            mutations(ports, connection, localRules, connected, ::grantClaim, approvalKeyId),
            audit, Clock.systemUTC(), Executor { main.post(it) }, worker)

        init { InstalledRuleEvaluation.bind(engine, ::evaluate, ::authenticating, ::effectsAvailable) }

        fun attach() {
            if (transport == null && !ended.get() && connected()) {
                transport = ports.gateway.attach(connection, sessionId, this)
                windows[connection] = this
            }
            audit.flush()
            coordinator.synchronize(session)
        }

        fun cancelPending() = coordinator.cancelPending()

        fun authenticating() = ownsPromptFocus()
        fun obscuresPage() = approval.obscuresPage()
        private fun effectsAvailable() = !obscuresPage() && runCatching { session.current().asBoolean }.getOrDefault(false)

        fun installedSiteBlocked(origin: String) = coordinator.installedSiteBlocked(origin)

        override fun siteAccessRequest(command: QueuedRequest): CompletableFuture<Result> = receive(command, Source.CHAT)

        private fun receive(command: QueuedRequest, source: Source): CompletableFuture<Result> {
            val claim = command.claim
            check(canRequest && claim.sessionId == sessionId && session.current().asBoolean
                && claim.command.isCurrentFor(connection, 2, sessionId))
            val pending = PendingClaim(claim, source)
            val prior = claims.putIfAbsent(claim.requestId, pending)
            val captured = prior ?: pending
            val verified = captured.claim.command
            check(verified.commandId == claim.command.commandId && verified.deviceId == claim.command.deviceId &&
                verified.issuedAt == claim.command.issuedAt && verified.expiresAt == claim.command.expiresAt &&
                captured.claim.sessionId == sessionId)
            val live = Session(session.id(), session.expires()) {
                session.current().asBoolean && verified.isCurrentFor(connection, 2, sessionId)
            }
            val reply = coordinator.request(Request(claim.requestId.toString(), command.origin, command.level, command.reason,
                captured.source), live)
            if (prior == null) reply.whenComplete { _, _ -> claims.remove(claim.requestId, pending) }
            return reply
        }

        private fun grantClaim(requestId: String, sessionId: String): RequestClaim? {
            val id = UUID.fromString(requestId)
            check(sessionId == this.sessionId.toString())
            if (id in localRequests) return null // OS-L38's signed inventory supports a local Drive approval.
            val claim = checkNotNull(claims[id]).claim
            check(claim.sessionId.toString() == sessionId)
            return claim
        }

        override fun siteAccessList(): CompletableFuture<List<SiteEntry>> {
            check(connected())
            audit.flush()
            val live = session.takeUnless { ended.get() }
            return coordinator.synchronize(live).thenApply {
                check(connected())
                withInstalledSince(ports, connection, coordinator.list(live))
            }
        }

        override fun siteAccessRevoke(request: PhoneRevoke): CompletableFuture<RevokeReceipt> {
            check(connected())
            return phoneRevoke(ports, connection, coordinator, request, session.takeUnless { ended.get() }, connected)
        }

        override fun deviceSiteAccessRevoke(command: QueuedRevoke): CompletableFuture<RevokeReceipt> {
            check(connected())
            return revokeCommand(ports, connection, coordinator, command, session.takeUnless { ended.get() }, connected)
        }

        private fun evaluate(engine: RuleEngine, request: RuleRequest, site: ScopedRule?, sessionRule: ScopedRule?,
                             relaxation: SignedRelaxation?, forStep: Boolean): Decision {
            if (!effectsAvailable() || coordinator.installedSiteBlocked(request.origin.value)) return Decision.BLOCKED
            val snapshot = try { coordinator.snapshot(session) } catch (_: IllegalStateException) { return Decision.BLOCKED }
            val evaluation = ports.rules.evaluateStep(engine, request, null, site, sessionRule, relaxation,
                snapshot.grants(), snapshot.revokedGrantIds())
            if (canRequest && forStep && evaluation.blockedReason == UnlistedOriginBlockReason.NOT_LISTED
                && session.current().asBoolean) {
                val origin = request.origin.value
                if (synchronized(requested) { requested.add(origin) }) {
                    fun release() { synchronized(requested) { requested.remove(origin) } }
                    try {
                        worker.execute {
                            try {
                                if (!session.current().asBoolean) { release(); return@execute }
                                val id = UUID.randomUUID()
                                localRequests.add(id)
                                coordinator.request(Request(id.toString(), origin, Level.READ_ONLY, task, Source.STEP), session)
                                    .whenComplete { _, _ -> localRequests.remove(id); release() }
                            } catch (_: Exception) { release() }
                        }
                    } catch (_: java.util.concurrent.RejectedExecutionException) { release() }
                }
            }
            return evaluation.decision
        }

        fun end() {
            if (ended.compareAndSet(false, true)) {
                try {
                    coordinator.endSession(session)
                    coordinator.synchronize(null)
                } finally { claims.clear(); localRequests.clear() }
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            windows.remove(connection, this)
            try { end() } finally {
                InstalledRuleEvaluation.unbind(engine)
                try { transport?.close() } finally {
                    transport = null
                    audit.close()
                }
            }
        }
    }

    internal class Journal(context: Context, private val ports: Dependencies, private val connection: Connection,
                           private val connected: () -> Boolean, private val worker: Executor) : Audit, AutoCloseable {
        private val audit = AndroidSiteAccessAudit(context, connection.phone().owner().toString(), connection.phone().device().toString())
        private val closed = AtomicBoolean(false)
        private val flushing = AtomicBoolean(false)

        override fun record(row: AuditRow) {
            audit.record(row)
            flush()
        }

        override fun recordGrantOnce(grantId: String, row: AuditRow) {
            audit.recordGrantOnce(grantId, row)
            flush()
        }

        fun flush() {
            if (closed.get() || !flushing.compareAndSet(false, true)) return
            try {
                worker.execute {
                    var delivered = false
                    try {
                        while (connected() && !closed.get()) {
                            val rows = audit.pendingRows(32)
                            if (rows.isEmpty()) {
                                delivered = true
                                break
                            }
                            for (row in rows) {
                                if (!connected() || closed.get()) break
                                ports.gateway.publishWhatItSaw(connection, row.id(), row.row())
                                audit.acknowledge(row.id())
                            }
                        }
                    } catch (_: Exception) {
                        // Keep undelivered rows for the next authenticated operation.
                    } finally {
                        flushing.set(false)
                    }
                    if (delivered && !closed.get() && runCatching { audit.pendingRows(1).isNotEmpty() }.getOrDefault(false)) {
                        flush()
                    }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                flushing.set(false)
            }
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) audit.close()
        }
    }

    internal class NativeApproval(private val activity: Activity) : Approval {
        private var sheet: SiteAccessApprovalSheet? = null
        private val covered = AtomicBoolean(false)

        fun obscuresPage() = covered.get()

        override fun show(origin: String, reason: String, current: BooleanSupplier,
                          sign: Function<Selection, CompletableFuture<SignedSiteGrant>>): CompletableFuture<ApprovalResult> {
            val content = checkNotNull(activity.findViewById<FrameLayout>(android.R.id.content))
            val ui = sheet ?: SiteAccessApprovalSheet(content, covered::set).also { sheet = it }
            return ui.show(origin, reason, current) { sign.apply(it.selection()) }.thenApply { result ->
                ApprovalResult(result.selection()?.selection(), result.approval(), result.refusal()?.let { Refusal.valueOf(it.name) })
            }
        }

        override fun dismiss() { sheet?.dismiss() }

        private fun SiteAccessApprovalSheet.Selection.selection() = Selection(
            Level.values().single { it.wireName == level() }, Duration.values().single { it.wireName == duration() })
    }

    // RuleDefaults exposes no installed-site enumeration. Read the same already validated bundled table.
    private fun installedSites(defaults: RuleDefaults): List<InstalledSite> {
        val bytes = checkNotNull(RuleDefaults::class.java.getResourceAsStream("/site-rules.defaults.yaml"))
            .use { it.readBytes() }
        val revision = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        check(defaults.revision == revision)
        return bytes.toString(Charsets.US_ASCII).lineSequence().dropWhile { it != "sites:" }.drop(1)
            .takeWhile { it.isEmpty() || it.startsWith("  ") || it.startsWith("# ") }
            .filter { it.startsWith("  ") }.map { row ->
                val origin = row.trimStart().substringBeforeLast(": ")
                val level = when (row.substringAfterLast(": ")) {
                    "reference" -> Level.READ_ONLY
                    "general" -> Level.EVERYDAY
                    "transaction" -> Level.TRANSACTION
                    else -> error("Unknown installed site group")
                }
                InstalledSite(checkNotNull(Origin.parse(origin)).value, level)
            }.toList()
    }
}
