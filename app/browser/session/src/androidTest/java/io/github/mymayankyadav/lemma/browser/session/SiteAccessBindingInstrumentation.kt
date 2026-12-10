package io.github.mymayankyadav.lemma.browser.session

import android.app.Activity
import android.app.Instrumentation
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator.*
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteGrantStore
import io.github.mymayankyadav.lemma.browser.siteaccess.SignedSiteGrant
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.Connection
import io.github.mymayankyadav.lemma.gateway.CommandGateway
import io.github.mymayankyadav.lemma.gateway.CommandGateway.*
import io.github.mymayankyadav.lemma.gateway.keys.LifeDeviceEnrollment
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision as StoredDecision
import io.github.mymayankyadav.lemma.gateway.keys.SignedDeviceResult
import io.github.mymayankyadav.lemma.gateway.keys.SiteAccessA5Fixture
import org.json.JSONObject
import org.lemma.browser.agent.DriveRuleInputs
import org.lemma.browser.core.InstalledRuleEvaluation
import org.lemma.browser.rules.*
import java.io.IOException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Uses the real command lease, native coordinator, sheet, Keystore store and A5 result signer. */
object SiteAccessBindingInstrumentation {
    @JvmStatic fun run(instrumentation: Instrumentation, activity: Activity) {
        fun <T> ui(action: () -> T): T {
            var answer: kotlin.Result<T>? = null
            instrumentation.runOnMainSync { answer = runCatching(action) }
            return checkNotNull(answer).getOrThrow()
        }

        fun await(condition: () -> Boolean) {
            val until = SystemClock.uptimeMillis() + 7_000
            while (!ui(condition)) {
                check(SystemClock.uptimeMillis() < until) { "The installed site access operation timed out" }
                SystemClock.sleep(20)
            }
        }

        fun button(label: String): Button? = find(activity.findViewById(android.R.id.content), label) as? Button
        fun approve() {
            await { button("Approve with passkey")?.isEnabled == true }
            ui { button("Approve with passkey")!!.performClick() }
        }
        ui { activity.setContentView(FrameLayout(activity).apply { addView(TextView(activity).apply { text = "Visible page" }) }) }
        await { activity.hasWindowFocus() }
        val fixture = ui { Fixture(activity) }
        try {
            fixture.account.attach()
            val firstInventory = fixture.backend.initialInventory.get(7, TimeUnit.SECONDS)
            check(firstInventory.getJSONArray("installed").length() > 0)
            val queuedInventory = fixture.backend.enqueue(Kind.SITE_ACCESS_LIST, JSONObject()).get(7, TimeUnit.SECONDS)
            check(queuedInventory.getJSONObject("payload").getJSONArray("installed").length() > 0)
            check(fixture.account.window.get() == null)
            val idleTarget = Revocation(null, "https://reference.fixture.invalid")
            val operation = UUID.randomUUID()
            val queuedRevoke = fixture.revoke(idleTarget, Source.PHONE, operation)
            val settingsReceipt = fixture.account.revokeFromSettings(operation, idleTarget)
            settingsReceipt.get(7, TimeUnit.SECONDS)
            check(queuedRevoke.get(7, TimeUnit.SECONDS).getString("operation_id") == operation.toString())
            check(fixture.list().get(7, TimeUnit.SECONDS).none { it.origin() == idleTarget.installedOrigin() })

            ui { fixture.startWindow() }
            val host = ui { HostFixture(fixture).apply { start() } }
            try {
                val admitted = ui { host.dispatch() }
                val origin = "https://first.a20.fixture.invalid"
                val grant = fixture.request(origin)
                await { button("Approve with passkey")?.isEnabled == true }
                ui {
                    check(fixture.binding.obscuresPage() && !grant.isDone)
                    check(!checkNotNull(host.routed).active().asBoolean)
                    check(host.dispatch().join().status() == "refused")
                    check(fixture.evaluate("https://general.fixture.invalid") == Decision.BLOCKED)
                    check(!InstalledRuleEvaluation.ownerWatching(fixture.engine))
                    check(fixture.signatures.get() == 0)
                }
                approve()
                val payload = grant.get(7, TimeUnit.SECONDS)
                check(payload.getString("status") == "granted")
                ui {
                    check(fixture.signatures.get() == 1 && fixture.evaluate(origin) == Decision.SESSION_ONLY)
                    check(InstalledRuleEvaluation.ownerWatching(fixture.engine))
                    host.pending.complete(Outcome.done(JSONObject()))
                }
                check(admitted.get(7, TimeUnit.SECONDS).status() == "done")
                val granted = Revocation(payload.getString("grant_id"), null)
                fixture.revoke(granted, Source.WEB).get(7, TimeUnit.SECONDS)
                ui { check(fixture.evaluate(origin) == Decision.BLOCKED) }

                val declined = fixture.request("https://declined.a20.fixture.invalid", loseAcknowledgement = true)
                await { button("Don't")?.isEnabled == true }
                ui { button("Don't")!!.performClick() }
                check(declined.get(7, TimeUnit.SECONDS).getString("reason") == "declined")
                check(fixture.backend.identicalRetries.get() == 1)

                val timeout = fixture.request("https://timeout.a20.fixture.invalid", lifetimeSeconds = 11)
                await { fixture.binding.obscuresPage() }
                check(timeout.get(7, TimeUnit.SECONDS).getString("reason") == "timeout")
                val neverAsk = fixture.request("https://never-ask.fixture.invalid")
                check(neverAsk.get(7, TimeUnit.SECONDS).getString("reason") == "never-ask")
                check(!ui { fixture.binding.obscuresPage() })
                val invalid = fixture.request("https://general.fixture.invalid")
                check(invalid.get(7, TimeUnit.SECONDS).getString("reason") == "invalid")
                check(!ui { fixture.binding.obscuresPage() })

                val late = fixture.request("https://late.a20.fixture.invalid")
                await { button("Don't")?.isEnabled == true }
                val rejects = fixture.rejectedResults.get()
                ui {
                    fixture.present.set(false)
                    button("Don't")!!.performClick()
                }
                await { fixture.rejectedResults.get() > rejects }
                check(!late.isDone) { "A result left the phone after losing the owner" }
                ui { fixture.present.set(true) }

                val journal = fixture.account.audit.historyRows(100, 0).map { it.row() }
                check(journal.any { it.event() == Event.GRANT && it.origin() == origin })
                check(journal.any { it.event() == Event.REVOCATION && it.origin() == origin && it.level() == Level.READ_ONLY })
                for (refusal in SiteAccessCoordinator.Refusal.values()) {
                    check(journal.any { it.event() == Event.REFUSAL && it.refusal() == refusal })
                }
            } finally { ui { host.host.close() } }
            SiteAccessNavigationInstrumentation.run(instrumentation, activity, fixture)
        } finally { ui { fixture.close() } }
    }

    internal class Fixture(private val activity: Activity) : AutoCloseable {
        val owner = UUID.randomUUID()
        val phone = UUID.randomUUID()
        val session = UUID.randomUUID()
        val defaults = RuleDefaults.bundled()
        private val rulesKey = key()
        private val approvalKey = key()
        private val approvalId = keyId(approvalKey)
        val pin = SiteGrantStore.Enrollment(owner.toString(), phone.toString(), keyId(rulesKey),
            rulesKey.public.encoded, approvalId, approvalKey.public.encoded)
        val present = AtomicBoolean(true)
        private val connected = AtomicBoolean(true)
        private val resultSigning = SiteAccessA5Fixture.create(owner, phone)
        private val clock = Clock.systemUTC()
        private val client = UUID.randomUUID()
        private val ends = clock.instant().plusSeconds(600)
        private val permit = Permit(Mode.DRIVE, session, client, UUID.randomUUID(), 1, ends)
        private val enrollmentId = UUID.randomUUID()
        private val auth = Phone(owner, phone, enrollmentId, UUID.randomUUID())
        val backend = Backend(this)
        val rejectedResults = AtomicInteger()
        private val commands = CommandGateway(auth, backend, resultSigning.signer()::sign, clock, {
            if (it == CommandGateway.Refusal.RESULT) rejectedResults.incrementAndGet()
        })
        private val connection = Connection(auth, commands, null,
            LifeDeviceEnrollment.Enrolled(phone, enrollmentId, resultSigning.deviceKey(), pin.rulesKeyId(), pin.rulesSpki(),
                resultSigning.signer()), defaults.revision)
        private val worker = Executors.newSingleThreadExecutor()
        val signatures = AtomicInteger()
        private val transport = SiteAccessTransport(connection, connected::get, backend::claimInventory,
            backend::upload, commands::wake, clock)
        val account = SiteAccessBinding.AccountAccess(activity, transport, pin, defaults, clock.instant().truncatedTo(ChronoUnit.SECONDS),
            worker, SiteAccessRuleEngine.installed ?: fixtureRules)
        private val local = RuleStore(RuleStore.Enrollment(owner.toString(), phone.toString(), pin.rulesKeyId(), defaults.revision,
            pin.rulesSpki()), AndroidRuleStore(activity), clock, { StoredDecision.ALLOW }, {})
        val binding = windowBinding(session, canRequest = true)

        fun windowBinding(id: UUID, canRequest: Boolean) = SiteAccessBinding.Binding(
            account, id, ends, object : SiteAccessBinding.InstalledRules {
            override fun blockSite(origin: String) = local.blockSite(origin)
            override fun siteBlocked(origin: String) = local.siteBlocked(origin)
        }, "Read the synthetic fixture", canRequest, { present.get() && activity.hasWindowFocus() },
            SiteAccessCoordinator.Signer { statement ->
                signatures.incrementAndGet()
                CompletableFuture.completedFuture(SignedSiteGrant(statement, sign(rulesKey, statement.signingBytes()),
                    sign(approvalKey, statement.approvalSigningBytes(approvalId))))
            }, { false }, SiteAccessBinding.NativeApproval(activity, clock))
        val engine get() = binding.engine
        private var lease: Lease? = null

        init { InstalledRuleEvaluation.bindOriginInputs(engine, ::inputs) }

        fun openLease(permit: Permit, recipient: Recipient): Lease {
            val approved = commands.beginAuthorization { present.get() }.complete(permit)
            return commands.open(approved, recipient)
        }

        fun startWindow() {
            lease = openLease(permit, object : Recipient {
                override fun run(work: Work) = error("The fixture only queues site access commands here")
                override fun stopped() = Unit
            })
            binding.attach()
        }

        fun list() = account.list()

        fun request(origin: String, lifetimeSeconds: Long = 100, loseAcknowledgement: Boolean = false): CompletableFuture<JSONObject> {
            val request = UUID.randomUUID().toString()
            val args = JSONObject().put("request_id", request).put("origin", origin)
                .put("level", "read-only").put("reason", "Read the synthetic fixture")
            return backend.enqueue(Kind.SITE_ACCESS_REQUEST, args, lifetimeSeconds, loseAcknowledgement).thenApply { it.getJSONObject("result") }
        }

        fun revoke(selector: Revocation, source: Source, operation: UUID = UUID.randomUUID()): CompletableFuture<JSONObject> {
            val target = if (selector.grantId() != null) {
                JSONObject().put("kind", "grant").put("grant_id", selector.grantId())
            } else JSONObject().put("kind", "installed").put("origin", selector.installedOrigin())
            val args = JSONObject().put("operation_id", operation.toString()).put("target", target).put("revoked_from", source.wireName)
            return backend.enqueue(Kind.SITE_ACCESS_REVOKE, args).thenApply { it.getJSONObject("payload") }
        }

        fun inputs(origin: Origin, action: ActionClass) = DriveRuleInputs(
            RuleRequest(owner.toString(), phone.toString(), session.toString(), defaults.revision, origin, action, Preset.STANDARD),
            approvedInSetup = action == ActionClass.READ)

        fun work(): Work {
            val command = queued(Kind.ACT)
            return Work(command, claimed(command, JSONObject()), permit) { present.get() }
        }

        fun evaluate(origin: String, step: Boolean = false) = InstalledRuleEvaluation.evaluate(engine,
            inputs(checkNotNull(Origin.parse(origin)), ActionClass.READ).request, null, null, null, step)

        private fun queued(kind: Kind, lifetimeSeconds: Long = 100): Queued {
            val sessionful = kind == Kind.SITE_ACCESS_REQUEST || kind == Kind.ACT
            val now = clock.instant().truncatedTo(ChronoUnit.SECONDS)
            return Queued(UUID.randomUUID(), owner, phone, enrollmentId, session.takeIf { sessionful },
                permit.grant().takeIf { sessionful }, 1, 1, if (kind == Kind.SITE_ACCESS_REQUEST) 2 else 1,
                kind, now, now.plusSeconds(lifetimeSeconds), UUID.randomUUID().toString())
        }

        private fun claimed(command: Queued, args: JSONObject) = Claimed(command.id(), phone, command.session(),
            command.protocol(), command.kind(), command.issued(), command.expires(), command.nonce(), args)

        override fun close() {
            binding.close()
            lease?.close()
            connected.set(false)
            commands.close()
            account.close()
            worker.shutdownNow()
        }

        class Backend(private val f: Fixture) : CommandGateway.Backend {
            private class Delivery(val command: Queued, val args: JSONObject, val loseAcknowledgement: Boolean) {
                val response = CompletableFuture<JSONObject>()
                @Volatile var firstBytes: ByteArray? = null
                @Volatile var firstSignature: ByteArray? = null
            }

            private val queued = ConcurrentHashMap<UUID, Delivery>()
            private val claimed = ConcurrentHashMap<UUID, Delivery>()
            val initialInventory = CompletableFuture<JSONObject>()
            val identicalRetries = AtomicInteger()

            fun enqueue(kind: Kind, args: JSONObject, lifetimeSeconds: Long = 100,
                        loseAcknowledgement: Boolean = false): CompletableFuture<JSONObject> {
                val command = f.queued(kind, lifetimeSeconds)
                val delivery = Delivery(command, args, loseAcknowledgement)
                queued[command.id()] = delivery
                f.commands.wake()
                return delivery.response
            }

            fun claimInventory(): SiteAccessWork {
                val command = f.queued(Kind.SITE_ACCESS_LIST)
                claimed[command.id()] = Delivery(command, JSONObject(), false)
                return SiteAccessWork(command, f.claimed(command, JSONObject())) { f.connected.get() }
            }

            override fun signedIn(phone: Phone) = f.connected.get() && phone == f.auth
            override fun policy(phone: Phone) = CommandGateway.Policy(true, 1)
            override fun pending(phone: Phone): List<Queued> = queued.values.map { it.command }
            override fun authority(phone: Phone, command: Queued, local: Permit): Authority = Authority(policy(phone),
                CommandGateway.Session(f.session, f.phone, f.enrollmentId, f.client, Mode.DRIVE, 1, "active", f.ends),
                Grant(f.permit.grant(), f.client, Mode.DRIVE.scope, 1, f.clock.instant().minusSeconds(60), f.ends, false))
            override fun claim(phone: Phone, command: Queued): Claimed? {
                val entry = queued.remove(command.id()) ?: return null
                check(entry.command == command)
                claimed[command.id()] = entry
                return f.claimed(command, entry.args)
            }
            override fun claimedAt(phone: Phone, command: Queued) = error("Expected the site access transport")
            override fun upload(phone: Phone, result: SignedDeviceResult) = error("Expected the exact site access transport")
            override fun subscribe(phone: Phone, wake: Runnable) = AutoCloseable {}

            fun upload(bytes: ByteArray, signature: ByteArray): Boolean {
                val envelope = JSONObject(bytes.toString(Charsets.UTF_8))
                val id = UUID.fromString(envelope.getString("command_id"))
                val delivery = checkNotNull(claimed[id])
                val claim = delivery.command
                val context = SignedDeviceResult.Context(f.owner, f.phone, id, claim.session())
                check(SignedDeviceResult(context, bytes, signature).verify(context, f.resultSigning.deviceKey()))
                check(envelope.getInt("protocol_version") == claim.protocol())
                when (claim.kind()) {
                    Kind.SITE_ACCESS_REQUEST -> {
                        val answer = envelope.getJSONObject("result")
                        check(answer.getString("request_id") == delivery.args.getString("request_id"))
                        if (answer.getString("status") == "granted") {
                            val persisted = f.account.store.pendingDeliveries().single { it.requestId() == answer.getString("request_id") }
                            check(persisted.result().resultUtf8().contentEquals(bytes))
                            check(persisted.result().signatureDer().contentEquals(signature))
                        }
                    }
                    Kind.SITE_ACCESS_LIST -> {
                        val payload = envelope.getJSONObject("payload")
                        check(envelope.getString("outcome") == "done" && payload.getString("defaults_revision") == f.defaults.revision)
                        initialInventory.complete(payload)
                    }
                    Kind.SITE_ACCESS_REVOKE -> {
                        val payload = envelope.getJSONObject("payload")
                        check(envelope.getString("outcome") == "done" && payload.getString("status") == "revoked")
                        check(payload.getString("operation_id") == delivery.args.getString("operation_id"))
                    }
                    else -> error("Unexpected site access result")
                }
                if (delivery.loseAcknowledgement) {
                    if (delivery.firstBytes == null) {
                        delivery.firstBytes = bytes.clone()
                        delivery.firstSignature = signature.clone()
                        throw IOException("The first HTTP acknowledgement was lost")
                    }
                    check(delivery.firstBytes!!.contentEquals(bytes) && delivery.firstSignature!!.contentEquals(signature))
                    identicalRetries.incrementAndGet()
                }
                check(delivery.response.complete(envelope)) { "A delivered request produced a duplicate result" }
                return true
            }
        }
    }

    private val fixtureRules = object : SiteAccessRuleEngine {
        override fun requestable(engine: RuleEngine, origin: Origin) = origin.value != "https://never-ask.fixture.invalid"

        override fun evaluate(engine: RuleEngine, request: RuleRequest, site: ScopedRule?, session: ScopedRule?,
                              relaxation: SignedRelaxation?, grants: List<SignedSiteGrant>, revoked: Set<String>): SiteAccessRuleEngine.Evaluation {
            val baseline = engine.evaluate(request, site, session, relaxation)
            if (baseline != Decision.BLOCKED) return SiteAccessRuleEngine.Evaluation(baseline)
            val grant = grants.singleOrNull { it.statement().origin() == request.origin.value && it.statement().grantId() !in revoked }
            if (grant != null && request.action in setOf(ActionClass.READ, ActionClass.NAVIGATE)) {
                return SiteAccessRuleEngine.Evaluation(Decision.SESSION_ONLY)
            }
            return SiteAccessRuleEngine.Evaluation(Decision.BLOCKED, unlisted = grant == null && requestable(engine, request.origin))
        }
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
        fun dispatch(): CompletableFuture<Outcome> = recipient.run(f.work().let {
            Work(it.command(), it.claim(), permit, it.active())
        })
        override fun siteAccessObscuresPage() = f.binding.obscuresPage()
        override fun start(setup: BrowserSessionHost.Setup) = CompletableFuture.completedFuture(BrowserSessionHost.Started(permit, null))
        override fun resume(paused: BrowserSessionHost.Started) = CompletableFuture.completedFuture(paused)
        override fun approveAttach(session: UUID, reference: String, request: UUID, client: UUID): CompletableFuture<UUID> = error("unused")
        override fun connect(permit: Permit, kit: Recipient): Lease {
            recipient = kit
            return object : Lease { override fun pause() {} ; override fun close() {} }
        }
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
        initSign(key.private)
        update(bytes)
        sign()
    })
    private fun find(view: View, text: String): View? {
        if (view is TextView && view.text.toString() == text) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i), text)?.let { return it }
        return null
    }
}
