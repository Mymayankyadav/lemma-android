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
import io.github.mymayankyadav.lemma.gateway.keys.SignedDeviceResult
import io.github.mymayankyadav.lemma.gateway.keys.SiteAccessA5Fixture
import org.json.JSONObject
import org.lemma.browser.agent.DriveGeckoView
import org.lemma.browser.agent.GeckoDriveBrowser
import org.lemma.browser.agent.DriveRuleInputs
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.ElementRef
import org.lemma.browser.agent.PageMapper
import org.lemma.browser.agent.PageRead
import org.lemma.browser.agent.PageScope
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.WebExtension
import java.net.URI
import java.net.ServerSocket
import java.net.InetAddress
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
            ui {
                val request = f.queued("https://malformed.a20.fixture.invalid")
                val claim = request.claim.command
                for (invalid in listOf(claim.copy(protocolVersion = 1), claim.copy(sessionId = null),
                    claim.copy(deviceId = UUID.randomUUID()), claim.copy(expiresAt = Instant.now().minusSeconds(1)))) {
                    val malformed = request.copy(claim = request.claim.copy(command = invalid))
                    check(runCatching { f.binding.siteAccessRequest(malformed) }.isFailure)
                }
                check(!f.binding.obscuresPage())
            }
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
                val grant = ui { f.binding.siteAccessList().join().single { it.origin() == origin } }
                val phone = Adapter.PhoneRevoke(UUID.randomUUID(), Revocation(grant.grantId(), null))
                ui { f.port.pendingPhoneRevoke = CompletableFuture() }
                val revoked = ui { f.binding.siteAccessRevoke(phone) }
                ui {
                    check(!revoked.isDone)
                    check(f.evaluate(origin) == Decision.BLOCKED) { "Command resolution delayed the phone's local revoke" }
                    check(AndroidSiteGrantStore.open(activity, f.pin).snapshot(null, f.defaults.revision,
                        Instant.now().epochSecond).revokedGrantIds().contains(grant.grantId()))
                    f.port.pendingPhoneRevoke!!.complete(f.revoke(phone.selector, Source.PHONE, phone.operationId))
                    f.port.pendingPhoneRevoke = null
                }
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
                ui {
                    val valid = f.revoke(Revocation(nextAnswer.join().grantId(), null), Source.WEB)
                    val malformed = valid.copy(command = valid.command.copy(sessionId = f.session))
                    check(runCatching { f.binding.deviceSiteAccessRevoke(malformed) }.isFailure)
                    check(f.evaluate(next) == Decision.SESSION_ONLY)
                }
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
                    check(f.binding.siteAccessList().join().none { it.origin() == installed })
                }

                // A failed enqueue releases only this attempt; a later notListed step retries normally.
                val retryOrigin = "https://retry.a20.fixture.invalid"
                ui {
                    f.worker.rejectNext = true
                    check(f.evaluate(retryOrigin, step = true) == Decision.BLOCKED)
                    check(f.port.stepRequests == 0 && !f.binding.obscuresPage())
                    check(f.evaluate(retryOrigin, step = true) == Decision.BLOCKED)
                }
                await { button("Don't")?.isEnabled == true }
                ui {
                    check(f.port.stepRequests == 1)
                    f.evaluate(retryOrigin, step = true)
                    check(f.port.stepRequests == 1) { "A covered pending approval was duplicated" }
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
                ui { check(f.port.stepRequests == 2); button("Don't")!!.performClick() }
            } finally { ui { host.host.close() } }
            geckoPreparation(instrumentation, activity, f)
        } finally { ui { f.binding.close() } }
    }

    /** Actual Gecko/PageMapper preparation: no destination DNS or fake renderer is involved. */
    private fun geckoPreparation(instrumentation: Instrumentation, activity: Activity, f: Fixture) {
        fun <T> ui(action: () -> T): T {
            var result: kotlin.Result<T>? = null
            instrumentation.runOnMainSync { result = runCatching(action) }
            return checkNotNull(result).getOrThrow()
        }
        val destination = URI("https://gecko.a20.fixture.invalid/catalogue")
        val origin = checkNotNull(SessionPage.origin(destination))
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val source = URI("http://127.0.0.1:${server.localPort}/a20")
            val html = "<html><body><h1>Public catalogue</h1><a href='$destination'>Cross origin book</a></body></html>".toByteArray()
            Thread({
                while (!server.isClosed) {
                    try {
                        server.accept().use { client ->
                            client.soTimeout = 2_000
                            val reader = client.getInputStream().bufferedReader()
                            while (!reader.readLine().isNullOrEmpty()) { /* consume HTTP headers */ }
                            client.getOutputStream().apply {
                                write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                                    "Content-Length: ${html.size}\r\nConnection: close\r\n\r\n").toByteArray())
                                write(html); flush()
                            }
                        }
                    } catch (_: java.io.IOException) { if (server.isClosed) break }
                }
            }, "a20-gecko-fixture").apply { isDaemon = true; start() }
            val runtime = ui { GeckoRuntime.create(activity.applicationContext, GeckoRuntimeSettings.Builder().build()) }
            val extension = CompletableFuture<WebExtension>()
            ui { PageMapper.install(runtime).accept({ extension.complete(it) }, { extension.completeExceptionally(it) }) }
            val mapper = extension.get(15, TimeUnit.SECONDS)
            val fence = CommandRuleFence()
            var requests = 0
            val browser = ui {
                val view = DriveGeckoView(activity)
                activity.setContentView(view)
                GeckoDriveBrowser(view, runtime, mapper, { activity.hasWindowFocus() }, { uri ->
                    uri == source || SessionPage.origin(uri)?.let {
                        InstalledRuleEvaluation.evaluateOrigin(f.engine, it, ActionClass.NAVIGATE) in
                            setOf(Decision.ALLOW, Decision.SESSION_ONLY)
                    } == true
                }, { false }).apply {
                    onBlockedDestination = { uri ->
                        requests++
                        SessionPage.origin(uri)?.let { fence.requestSiteAccess(f.engine, it, f::inputs) }
                    }
                    openOwnerPage(source)
                }
            }
            fun ref(): ElementRef {
                val deadline = SystemClock.uptimeMillis() + 15_000
                while (true) {
                    val read = ui { browser.read(PageRead(PageScope.PAGE)) }
                    val page = runCatching { read.get(4, TimeUnit.SECONDS).data }.getOrNull()
                    if (page != null) {
                        val elements = page.optJSONArray("elements")
                        if (elements != null) for (i in 0 until elements.length()) {
                            val element = elements.getJSONObject(i)
                            if (element.optString("name") == "Cross origin book")
                                return ElementRef(page.getString("id"), element.getString("ref"))
                        }
                    }
                    check(SystemClock.uptimeMillis() < deadline) { "Real Gecko did not map the fixture link" }
                    SystemClock.sleep(30)
                }
            }
            fun prepare() = ref().let { target -> ui { fence.run(f.work()) { browser.prepare(DriveStep.Click(target)) } }
                .get(5, TimeUnit.SECONDS)
            fun approve() {
                val deadline = SystemClock.uptimeMillis() + 5_000
                while (!ui {
                        val button = find(activity.findViewById(android.R.id.content), "Approve with passkey") as? Button
                        if (button?.isEnabled == true) { button.performClick(); true } else false
                    }) {
                    check(SystemClock.uptimeMillis() < deadline) { "Real navigation did not open the site-access sheet" }
                    SystemClock.sleep(20)
                }
                val delivered = ui { f.binding.siteAccessList() }.get(5, TimeUnit.SECONDS)
                check(delivered.any { it.origin() == origin.value })
            }
            try {
                check(prepare() == null && requests == 1) { "Gecko bypassed the screened notListed discovery" }
                approve()
                check(prepare()?.context?.destination == destination) { "Gecko still rejects the approved origin" }
                check(ui { InstalledRuleEvaluation.allowsSetupRead(f.engine, origin,
                    f.inputs(origin, ActionClass.NAVIGATE).request) }) { "The installed guard cannot evaluate the granted origin" }
                val grant = ui { f.binding.siteAccessList() }.get(5, TimeUnit.SECONDS).single { it.origin() == origin.value }
                ui { f.binding.deviceSiteAccessRevoke(f.revoke(Revocation(grant.grantId(), null), Source.WEB)) }.get(5, TimeUnit.SECONDS)
                check(!ui { InstalledRuleEvaluation.allowsSetupRead(f.engine, origin,
                    f.inputs(origin, ActionClass.NAVIGATE).request) }) { "The guard retained revoked access" }
                check(prepare() == null) { "Gecko admitted the revoked destination" }
                ui { f.binding.cancelPending() }
            } finally { ui { browser.close(); runtime.shutdown() } }
        }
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
        val resultSigning = SiteAccessA5Fixture.create(owner, phone)
        val connection = Connection(Phone(owner, phone, UUID.randomUUID(), UUID.randomUUID()), null, null,
            LifeDeviceEnrollment.Enrolled(phone, UUID.randomUUID(), resultSigning.deviceKey(), pin.rulesKeyId(), pin.rulesSpki(),
                resultSigning.signer()),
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
                return if (proof != null && request.action in setOf(ActionClass.READ, ActionClass.NAVIGATE)) Adapter.Evaluation(Decision.SESSION_ONLY, null)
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

        init { InstalledRuleEvaluation.bindOriginInputs(engine, ::inputs) }
        fun inputs(origin: Origin, action: ActionClass) = DriveRuleInputs(
            RuleRequest(owner.toString(), phone.toString(), session.toString(), defaults.revision, origin, action, Preset.STANDARD),
            approvedInSetup = action == ActionClass.READ)
        fun work(): Work {
            val id = UUID.randomUUID()
            val now = Instant.now()
            val permit = Permit(Mode.DRIVE, session, UUID.randomUUID(), UUID.randomUUID(), 1, now.plusSeconds(120))
            return Work(Queued(id, owner, phone, UUID.randomUUID(), session, permit.grant(), 1, 1, 1,
                Kind.ACT, now, now.plusSeconds(30), "gecko-fixture"),
                Claimed(id, phone, session, 1, Kind.ACT, now, now.plusSeconds(30), "gecko-fixture", JSONObject()), permit) { present.get() }
        }

        fun queued(origin: String): Adapter.QueuedRequest {
            val id = UUID.randomUUID()
            val claim = command(protocol = 2, sessionId = session).also { port.requestClaims[id] = it }
            return Adapter.QueuedRequest(Adapter.RequestClaim(claim, id, session), origin, Level.READ_ONLY, "Read the synthetic fixture")
        }
        fun command(protocol: Int = 1, sessionId: UUID? = null) =
            Adapter.QueuedCommand(UUID.randomUUID(), phone, Instant.now().minusSeconds(1),
                Instant.now().plusSeconds(120), protocol, sessionId, BooleanSupplier { present.get() })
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
        var pendingPhoneRevoke: CompletableFuture<Adapter.QueuedRevoke>? = null
        val acknowledged = mutableListOf<Adapter.QueuedRevoke>()
        val requestClaims = mutableMapOf<UUID, Adapter.QueuedCommand>()
        override fun enabled(connection: Connection) = true
        override fun attach(connection: Connection, session: UUID, receiver: Adapter.Receiver): AutoCloseable {
            this.receiver = receiver
            return AutoCloseable { this.receiver = null }
        }
        override fun attachSettings(connection: Connection, receiver: Adapter.Settings) = AutoCloseable {}
        override fun mirrorGrant(connection: Connection, delivery: SiteGrantStore.Delivery, current: BooleanSupplier): Boolean {
            check(current.asBoolean && f.evaluate(delivery.proof().statement().origin()) == Decision.SESSION_ONLY)
            val claim = requestClaims.getValue(UUID.fromString(delivery.requestId()))
            val persisted = checkNotNull(delivery.result())
            val signed = SignedDeviceResult(context(claim), persisted.resultUtf8(), persisted.signatureDer())
            val payload = verify(claim, signed).getJSONObject("result")
            check(payload.getString("request_id") == delivery.requestId() && payload.getString("status") == "granted")
            mirrors++
            return true
        }
        override fun synchronizeSiteAccess(connection: Connection, current: BooleanSupplier,
            signResult: (Adapter.QueuedCommand) -> SignedDeviceResult) {
            check(current.asBoolean)
            val claim = f.command()
            check(runCatching { signResult(claim.copy(protocolVersion = 2, sessionId = f.session)) }.isFailure)
            val wire = verify(claim, signResult(claim))
            val payload = wire.getJSONObject("payload")
            check(wire.getString("outcome") == "done" && payload.getString("defaults_revision") == f.defaults.revision)
            check(payload.getJSONArray("installed").length() > 0)
            payload.getJSONArray("grants")
        }
        override fun mirrorPhoneRevocation(connection: Connection, selector: Revocation) { phoneMutations++ }
        override fun resolvePhoneRevocation(connection: Connection, request: Adapter.PhoneRevoke) =
            pendingPhoneRevoke ?: CompletableFuture.completedFuture(f.revoke(request.selector, Source.PHONE, request.operationId))
        override fun acknowledgeRevocation(connection: Connection, command: Adapter.QueuedRevoke, result: SignedDeviceResult,
            current: BooleanSupplier): CompletableFuture<Unit> {
            check(current.asBoolean)
            val wire = verify(command.command, result)
            val payload = wire.getJSONObject("payload")
            check(wire.getString("outcome") == "done" && payload.getString("operation_id") == command.operationId.toString()
                && payload.getString("status") == "revoked")
            acknowledged.add(command)
            return CompletableFuture.completedFuture(Unit)
        }

        private fun context(claim: Adapter.QueuedCommand) =
            SignedDeviceResult.Context(f.owner, f.phone, claim.commandId, claim.sessionId)

        private fun verify(claim: Adapter.QueuedCommand, signed: SignedDeviceResult): JSONObject {
            check(signed.verify(context(claim), f.resultSigning.deviceKey()))
            return JSONObject(String(signed.resultUtf8(), Charsets.UTF_8)).also {
                check(it.getInt("protocol_version") == claim.protocolVersion)
            }
        }
        override fun installedSiteSince(connection: Connection, defaultsRevision: String) =
            listOf("reference", "general", "transaction").associate { "https://$it.fixture.invalid" to Instant.parse("2026-12-07T00:00:00Z") }
        override fun publishWhatItSaw(connection: Connection, rowId: Long, row: AuditRow) {
            if (row.event() == Event.REQUEST && row.source() == Source.STEP) stepRequests++
        }
    }

    private class Worker : Executor {
        var hold = false
        var rejectNext = false
        private val queued = java.util.ArrayDeque<Runnable>()
        override fun execute(action: Runnable) {
            if (rejectNext) { rejectNext = false; throw java.util.concurrent.RejectedExecutionException("fixture busy") }
            if (hold) queued.addLast(action) else action.run()
        }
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
