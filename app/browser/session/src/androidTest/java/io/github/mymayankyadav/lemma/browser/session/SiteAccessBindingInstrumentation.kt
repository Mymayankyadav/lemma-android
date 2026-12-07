package io.github.mymayankyadav.lemma.browser.session

import android.app.Activity
import android.app.Instrumentation
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import io.github.mymayankyadav.lemma.browser.siteaccess.AndroidSiteGrantStore
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator.*
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteGrantStore
import io.github.mymayankyadav.lemma.browser.siteaccess.SignedSiteGrant
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.Connection
import io.github.mymayankyadav.lemma.gateway.CommandGateway.*
import io.github.mymayankyadav.lemma.gateway.keys.LifeDeviceEnrollment
import org.json.JSONObject
import org.lemma.browser.core.InstalledRuleEvaluation
import org.lemma.browser.rules.*
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.BooleanSupplier
import io.github.mymayankyadav.lemma.browser.session.SiteAccessDependencyAdapter as Adapter

/** Exercises the installed receiver, real sheet/store and installed rule hook together.
 * Only the external not-yet-linked B27/OS-L38 ports and physical passkey are test doubles.
 * The separate A20B27Interop fixture verifies these proof inputs against unmodified B27.
 */
object SiteAccessBindingInstrumentation {
    @JvmStatic fun run(instrumentation: Instrumentation, activity: Activity) {
        fun <T> ui(action: () -> T): T {
            var answer: kotlin.Result<T>? = null
            instrumentation.runOnMainSync { answer = runCatching(action) }
            return checkNotNull(answer).getOrThrow()
        }
        fun await(condition: () -> Boolean) {
            val until = SystemClock.uptimeMillis() + 5_000
            while (!ui(condition)) {
                check(SystemClock.uptimeMillis() < until) { "Installed site-access fixture timed out" }
                SystemClock.sleep(20)
            }
        }
        fun button(label: String): Button? = find(activity.findViewById(android.R.id.content), label) as? Button
        ui { activity.setContentView(FrameLayout(activity).apply { addView(TextView(activity).apply { text = "Visible page" }) }) }
        await { activity.hasWindowFocus() }
        val f = ui { Fixture(activity) }
        try {
            ui { f.binding.attach() }
            check(f.port.receiver === f.binding) { "Installed transport did not register the production receiver" }
            val host = ui { HostFixture(f) }
            try {
                ui { host.start() }
                val admitted = ui { host.dispatch() }
                check(!admitted.isDone && checkNotNull(host.routed).active().asBoolean)
                val origin = "https://first.a20.fixture.invalid"
                val answer = ui { checkNotNull(f.port.receiver).siteAccessRequest(f.queued(origin)) }
                await { button("Approve with passkey")?.isEnabled == true }
                ui {
                    check(f.binding.obscuresPage())
                    check(!checkNotNull(host.routed).active().asBoolean) { "An already-admitted command can act under the sheet" }
                    check(host.dispatch().join().status() == "refused") { "A second command ran under the sheet" }
                    check(f.evaluate("https://general.fixture.invalid") == Decision.BLOCKED)
                    check(!InstalledRuleEvaluation.ownerWatching(f.engine)) { "Network release still sees the covered owner" }
                    check(f.signatures == 0)
                    button("Approve with passkey")!!.performClick()
                }
                check(answer.get(5, TimeUnit.SECONDS).granted())
                ui {
                    check(f.signatures == 1 && f.port.mirrors == 1)
                    check(f.evaluate(origin) == Decision.SESSION_ONLY) { "The installed step path did not receive the approved grant" }
                    check(InstalledRuleEvaluation.ownerWatching(f.engine))
                    host.pending.complete(Outcome.done(JSONObject()))
                }
                check(admitted.get(5, TimeUnit.SECONDS).status() == "done")

                // Phone Settings keeps Core's operation ID and resolves that operation's verified command.
                val grant = ui { f.binding.siteAccessList().single { it.origin() == origin } }
                val phone = Adapter.PhoneRevoke(UUID.randomUUID(), Revocation(grant.grantId(), null))
                val revoked = ui { f.binding.siteAccessRevoke(phone) }
                check(revoked.get(5, TimeUnit.SECONDS).operationId == phone.operationId)
                ui {
                    check(f.port.acknowledged.last().source == Source.PHONE)
                    check(f.port.acknowledged.last().operationId == phone.operationId)
                    check(f.evaluate(origin) == Decision.BLOCKED) { "Phone revoke did not block the next installed evaluation" }
                    check(f.port.phoneMutations == 0) { "A queued phone revoke started a second operation" }
                }

                val next = "https://second.a20.fixture.invalid"
                val nextAnswer = ui { checkNotNull(f.port.receiver).siteAccessRequest(f.queued(next)) }
                await { button("Approve with passkey")?.isEnabled == true }
                ui { button("Approve with passkey")!!.performClick() }
                check(nextAnswer.get(5, TimeUnit.SECONDS).granted())
                for (source in listOf(Source.WEB, Source.IPAD)) {
                    val selector = Revocation(nextAnswer.join().grantId(), null)
                    val command = f.revoke(selector, source)
                    val reply = ui { checkNotNull(f.port.receiver).deviceSiteAccessRevoke(command) }
                    check(reply.get(5, TimeUnit.SECONDS).operationId == command.operationId)
                    ui { check(f.evaluate(next) == Decision.BLOCKED) }
                }
                val installed = "https://general.fixture.invalid"
                val installedCommand = f.revoke(Revocation(null, installed), Source.PHONE)
                ui { checkNotNull(f.port.receiver).deviceSiteAccessRevoke(installedCommand) }.get(5, TimeUnit.SECONDS)
                ui {
                    check(f.evaluate(installed) == Decision.BLOCKED)
                    check(f.binding.siteAccessList().none { it.origin() == installed })
                }

                // A failed enqueue releases only this attempt; a later notListed step retries normally.
                val retryOrigin = "https://retry.a20.fixture.invalid"
                ui {
                    f.port.failNextStep = true
                    check(f.evaluate(retryOrigin, step = true) == Decision.BLOCKED)
                    check(f.port.stepRequests == 1 && !f.binding.obscuresPage())
                    check(f.evaluate(retryOrigin, step = true) == Decision.BLOCKED)
                }
                await { button("Don't")?.isEnabled == true }
                ui {
                    check(f.port.stepRequests == 2)
                    f.evaluate(retryOrigin, step = true)
                    check(f.port.stepRequests == 2) { "A covered pending approval was duplicated" }
                    button("Don't")!!.performClick()
                }
                await { !f.binding.obscuresPage() }
                // Owner loss before a queued worker runs must also release the reservation.
                ui {
                    f.worker.hold = true
                    f.evaluate(retryOrigin, step = true)
                    f.present.set(false)
                    f.worker.drain()
                    f.present.set(true)
                    f.worker.hold = false
                    f.evaluate(retryOrigin, step = true)
                }
                await { button("Don't")?.isEnabled == true }
                ui { check(f.port.stepRequests == 3); button("Don't")!!.performClick() }
            } finally { ui { host.host.close() } }
        } finally { ui { f.binding.close() } }
    }

    private class Fixture(activity: Activity) {
        val owner = UUID.randomUUID()
        val phone = UUID.randomUUID()
        val session = UUID.randomUUID()
        val defaults = RuleDefaults.bundled()
        val rulesKey = key()
        val approvalKey = key()
        val approvalId = keyId(approvalKey)
        val pin = SiteGrantStore.Enrollment(owner.toString(), phone.toString(), keyId(rulesKey),
            rulesKey.public.encoded, approvalId, approvalKey.public.encoded)
        val connection = Connection(Phone(owner, phone, UUID.randomUUID(), UUID.randomUUID()), null, null,
            LifeDeviceEnrollment.Enrolled(phone, UUID.randomUUID(), "fixture-app-device", pin.rulesKeyId(), pin.rulesSpki(), null),
            defaults.revision)
        val present = AtomicBoolean(true)
        val engine = RuleEngine(defaults, checkNotNull(PhoneAuthority.fromPinnedKey(owner.toString(), phone.toString(),
            pin.rulesKeyId(), pin.rulesSpki())?.withPinnedPasskey(approvalId, pin.approvalSpki())))
        val worker = Worker()
        val blocked = mutableSetOf<String>()
        val port = Port(this)
        var signatures = 0
        private val contract = object : Adapter.B27 {
            override fun requestable(engine: RuleEngine, origin: Origin) = !origin.value.contains("never-ask")
            override fun evaluateStep(engine: RuleEngine, request: RuleRequest, canonicalStepSummary: ByteArray?,
                site: ScopedRule?, session: ScopedRule?, relaxation: SignedRelaxation?, grants: List<SignedSiteGrant>,
                revokedGrantIds: Set<String>): Adapter.Evaluation {
                val baseline = engine.evaluate(request, site, session, relaxation)
                if (baseline != Decision.BLOCKED) return Adapter.Evaluation(baseline, null)
                val proof = grants.singleOrNull { it.statement().origin() == request.origin.value
                    && it.statement().grantId() !in revokedGrantIds }
                return if (proof != null && request.action == ActionClass.READ) Adapter.Evaluation(Decision.SESSION_ONLY, null)
                    else Adapter.Evaluation(Decision.BLOCKED, Adapter.UnlistedOriginBlockReason.NOT_LISTED)
            }
        }
        private val ports = Adapter.Dependencies(contract, { error("The fixture injects its enrolled keys at the signer boundary") }, port)
        val binding = Adapter.Binding(ports, connection, session, Instant.now().plusSeconds(600), defaults, engine,
            object : Adapter.InstalledRules {
                override fun blockSite(origin: String) { blocked.add(origin) }
                override fun siteBlocked(origin: String) = origin in blocked
            }, "Read the synthetic fixture", true, { present.get() && activity.hasWindowFocus() }, { present.get() },
            Signer { statement ->
                signatures++
                CompletableFuture.completedFuture(SignedSiteGrant(statement, sign(rulesKey, statement.signingBytes()),
                    sign(approvalKey, statement.approvalSigningBytes(approvalId))))
            }, { false }, approvalId, Adapter.NativeApproval(activity), AndroidSiteGrantStore.open(activity, pin),
            Adapter.Journal(activity, ports, connection, { present.get() }, worker), worker)

        fun queued(origin: String): Adapter.QueuedRequest {
            val id = UUID.randomUUID()
            return Adapter.QueuedRequest(Adapter.RequestClaim(command(), id, session), origin, Level.READ_ONLY, "Read the synthetic fixture")
        }
        fun command() = Adapter.QueuedCommand(UUID.randomUUID(), phone, Instant.now().minusSeconds(1),
            Instant.now().plusSeconds(120), BooleanSupplier { present.get() })
        fun revoke(selector: Revocation, source: Source, operation: UUID = UUID.randomUUID()) =
            Adapter.QueuedRevoke(command(), operation, selector, source)
        fun evaluate(origin: String, step: Boolean = false) = InstalledRuleEvaluation.evaluate(engine,
            RuleRequest(owner.toString(), phone.toString(), session.toString(), defaults.revision,
                checkNotNull(Origin.parse(origin)), ActionClass.READ, Preset.STANDARD), null, null, null, step)
    }

    private class Port(private val f: Fixture) : Adapter.OsL38 {
        var receiver: Adapter.Receiver? = null
        var mirrors = 0
        var phoneMutations = 0
        var stepRequests = 0
        var failNextStep = false
        val acknowledged = mutableListOf<Adapter.QueuedRevoke>()
        override fun enabled(connection: Connection) = true
        override fun attach(connection: Connection, session: UUID, receiver: Adapter.Receiver): AutoCloseable {
            this.receiver = receiver
            return AutoCloseable { this.receiver = null }
        }
        override fun attachSettings(connection: Connection, receiver: Adapter.Settings) = AutoCloseable {}
        override fun mirrorGrant(connection: Connection, claim: Adapter.RequestClaim, approvalKeyId: String,
            proof: SignedSiteGrant, current: BooleanSupplier) {
            check(current.asBoolean && approvalKeyId == f.approvalId && claim.sessionId == f.session)
            check(f.evaluate(proof.statement().origin()) == Decision.SESSION_ONLY)
            mirrors++
        }
        override fun mirrorPhoneRevocation(connection: Connection, selector: Revocation) { phoneMutations++ }
        override fun resolvePhoneRevocation(connection: Connection, request: Adapter.PhoneRevoke) =
            CompletableFuture.completedFuture(f.revoke(request.selector, Source.PHONE, request.operationId))
        override fun acknowledgeRevocation(connection: Connection, command: Adapter.QueuedRevoke): CompletableFuture<Unit> {
            acknowledged.add(command)
            return CompletableFuture.completedFuture(Unit)
        }
        override fun installedSiteSince(connection: Connection, defaultsRevision: String) =
            listOf("reference", "general", "transaction").associate { "https://$it.fixture.invalid" to Instant.parse("2026-12-07T00:00:00Z") }
        override fun publishWhatItSaw(connection: Connection, rowId: Long, row: AuditRow) = Unit
        override fun resolveStepRequest(connection: Connection, session: UUID, origin: String, reason: String): CompletableFuture<Adapter.QueuedRequest> {
            stepRequests++
            if (failNextStep) {
                failNextStep = false
                return CompletableFuture<Adapter.QueuedRequest>().apply { completeExceptionally(IllegalStateException("offline fixture")) }
            }
            return CompletableFuture.completedFuture(f.queued(origin))
        }
    }

    private class Worker : Executor {
        var hold = false
        private val queued = java.util.ArrayDeque<Runnable>()
        override fun execute(action: Runnable) { if (hold) queued.addLast(action) else action.run() }
        fun drain() { while (!queued.isEmpty()) queued.removeFirst().run() }
    }

    private class HostFixture(private val f: Fixture) : BrowserSessionHost.Gateway, BrowserSessionHost.Surface {
        private val client = UUID.randomUUID()
        private val permit = Permit(Mode.DRIVE, f.session, client, UUID.randomUUID(), 1, Instant.now().plusSeconds(120))
        private lateinit var recipient: Recipient
        var routed: Work? = null
        val pending = CompletableFuture<Outcome>()
        val host = BrowserSessionHost(this, this, BrowserSessionHost.Kit { work -> routed = work; pending },
            ApprovalStore(Clock.systemUTC()), Clock.systemUTC(), Executor { it.run() }, { _, _ -> AutoCloseable {} })
        fun start() = host.start(BrowserSessionHost.Setup(Mode.DRIVE, UUID.randomUUID(), client, "Fixture task", "research", false))
        fun dispatch(): CompletableFuture<Outcome> {
            val id = UUID.randomUUID()
            val now = Instant.now()
            val queued = Queued(id, f.owner, f.phone, UUID.randomUUID(), f.session, permit.grant(), 1, 1, 1,
                Kind.ACT, now, now.plusSeconds(30), "fixture-nonce")
            val claim = Claimed(id, f.phone, f.session, 1, Kind.ACT, now, now.plusSeconds(30), "fixture-nonce", JSONObject())
            return recipient.run(Work(queued, claim, permit) { true })
        }
        override fun siteAccessObscuresPage() = f.binding.obscuresPage()
        override fun start(setup: BrowserSessionHost.Setup) = CompletableFuture.completedFuture(BrowserSessionHost.Started(permit, null))
        override fun resume(paused: BrowserSessionHost.Started) = CompletableFuture.completedFuture(paused)
        override fun approveAttach(session: UUID, reference: String, request: UUID, client: UUID): CompletableFuture<UUID> = error("unused")
        override fun connect(permit: Permit, kit: Recipient): Lease { recipient = kit; return object : Lease { override fun pause() {} ; override fun close() {} } }
        override fun pause(session: UUID, reason: BrowserSessionHost.Pause) = Unit
        override fun stop() = Unit
        override fun visibleAndUnlocked() = true
        override fun prepare(selection: BrowserSessionHost.Setup) = Unit
        override fun active(mode: Mode) = Unit
        override fun keepScreenOn(on: Boolean) = Unit
        override fun attach(line: BrowserSessionHost.Attach?) = Unit
        override fun attachApproval(approved: Boolean) = Unit
        override fun paused(reason: BrowserSessionHost.Pause) = Unit
        override fun idle() = Unit
        override fun unavailable(canResume: Boolean): Unit = error("Unexpected fixture host failure")
    }

    private fun key() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private fun keyId(key: KeyPair) = MessageDigest.getInstance("SHA-256").digest(key.public.encoded)
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    private fun sign(key: KeyPair, bytes: ByteArray) = Base64.getEncoder().encodeToString(Signature.getInstance("SHA256withECDSA").run {
        initSign(key.private); update(bytes); sign()
    })
    private fun find(view: View, text: String): View? {
        if (view is TextView && view.text.toString() == text) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i), text)?.let { return it }
        return null
    }
}
