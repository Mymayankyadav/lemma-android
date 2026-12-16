package io.github.mymayankyadav.lemma.browser

import android.app.Activity
import android.app.Instrumentation
import android.app.KeyguardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import io.github.mymayankyadav.lemma.browser.drive.*
import io.github.mymayankyadav.lemma.browser.securefill.DriveOwnerApproval
import io.github.mymayankyadav.lemma.browser.session.*
import io.github.mymayankyadav.lemma.gateway.CommandGateway.*
import io.github.mymayankyadav.lemma.gateway.keys.A38JourneyKeys
import io.github.mymayankyadav.lemma.gateway.keys.ApprovalSigner
import io.github.mymayankyadav.lemma.gateway.keys.BrowserFillApprovalPrompt
import io.github.mymayankyadav.lemma.gateway.keys.DriveDeviceSigner
import java.net.URI
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.agent.DriveMode
import org.lemma.browser.agent.DriveRuleInputs
import org.lemma.browser.approvals.DriveSetupPreset
import org.lemma.browser.approvals.DriveSetupRequest
import org.lemma.browser.approvals.LemmaTokens
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.core.InstalledRuleEvaluation
import org.lemma.browser.guard.DrivePolicy
import org.lemma.browser.guard.NetworkAudit
import org.lemma.browser.rules.*
import org.lemma.browser.shell.companion.drive.*
import org.lemma.browser.shell.profiles.TabProfileKind
import org.lemma.browser.shell.ManualTabView
import org.lemma.browser.shell.SharedPersonalTabs
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.WebRequestError
import org.mozilla.geckoview.GeckoSession

/** Invoked independently on phone and tablet. The external runner supplies authentication.
 * The app checks setup only. It never enters a credential or simulates approval. */
class A38JourneyInstrumentation : Instrumentation() {
    class JourneyActivity : Activity()
    private val owner = UUID.randomUUID()
    private val phone = UUID.randomUUID()
    private val key = UUID.randomUUID()
    private val permit = Permit(Mode.DRIVE, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1,
        Instant.now().plusSeconds(900))
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var activity: JourneyActivity
    private lateinit var page: FrameLayout
    private lateinit var peer: A38JourneyPeer
    private lateinit var host: AndroidDriveTaskHost
    private lateinit var decisions: DriveDecisions
    private lateinit var seat: GeckoKitSeat
    private lateinit var commands: GeckoKitCommands
    private lateinit var thread: NativeDriveThread
    private lateinit var options: Bundle
    private var screenLockArgument = false
    private val sessions = mutableMapOf<String, GeckoSession>()
    private val loaded = mutableMapOf<String, GeckoSession>()
    private var returned: GeckoSession? = null
    private var location: URI? = null
    @Volatile private var mode = DriveMode.STOPPED
    @Volatile private var stopped = false
    @Volatile private var showing = false
    @Volatile private var challenge = 0
    @Volatile private var personalGranted = false
    private var stage = "start"

    override fun onCreate(arguments: Bundle?) {
        screenLockArgument = arguments?.getString("lemmaScreenLockPin")?.matches(Regex("[0-9]+")) == true
        arguments?.remove("lemmaScreenLockPin")
        super.onCreate(arguments)
        options = arguments ?: Bundle()
        start()
    }

    override fun onStart() {
        val result = Bundle()
        val code = try {
            check(targetContext.packageName == "io.github.mymayankyadav.lemma.browser.test")
            check(screenLockArgument && Build.VERSION.SDK_INT >= 30 &&
                targetContext.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true) {
                "screen lock not enrolled"
            }
            activity = startActivitySync(Intent(targetContext, JourneyActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as JourneyActivity
            await("window focus") { ui { activity.hasWindowFocus() } }
            page = ui { FrameLayout(activity).also { activity.setContentView(it) } }
            val phase = options.getString("phase") ?: "walk"
            if (phase == "inspect") {
                inspect(checkNotNull(options.getString("token")))
                result.putString(REPORT_KEY_STREAMRESULT, "A38_FRESH_PASS\n")
            } else if (phase == "unlinked") {
                OwnerLinkLoopback(activity.cacheDir, { asset("index.html") }, host = OwnerLinkHost.HARD_SITES).use {
                    runDrive(it, interrupt = false, unlinked = true)
                }
                result.putString(REPORT_KEY_STREAMRESULT, "A38_UNLINKED_PASS\n")
            } else {
                check(phase == "walk" || phase == "interrupt")
                val keys = A38JourneyKeys(targetContext, owner, phone)
                peer = A38JourneyPeer(keys, permit.session(), JSONObject(asset("thread_and_case_examples.json")))
                install()
                create()
                if (phase == "walk") invite("main")
                OwnerLinkLoopback(activity.cacheDir, { asset("index.html") }, host = OwnerLinkHost.HARD_SITES).use {
                    runDrive(it, phase == "interrupt")
                }
                check(phase == "walk")
                result.putString(REPORT_KEY_STREAMRESULT, "A38_JOURNEY_PASS\n")
            }
            Activity.RESULT_OK
        } catch (failure: Throwable) {
            val label = if (failure.message == "screen lock not enrolled") failure.message
                else "$stage · " + failure.javaClass.simpleName
            result.putString(REPORT_KEY_STREAMRESULT, "A38_JOURNEY_FAIL $label\n")
            Activity.RESULT_CANCELED
        } finally {
            if (::activity.isInitialized) ui {
                if (::decisions.isInitialized) decisions.close()
                if (::host.isInitialized) host.close()
                if (::thread.isInitialized) thread.clear()
                activity.finish()
            }
            worker.shutdown()
        }
        finish(code, result)
    }

    private fun asset(file: String) = context.assets.open("a38-journey/$file").bufferedReader().use { it.readText() }

    private fun install() {
        val handler = android.os.Handler(Looper.getMainLooper())
        val main = java.util.concurrent.Executor { handler.post(it) }
        decisions = DriveDecisions(worker, main, ::present,
            { domain, ref -> host.presented(domain, ref) }, { host.recheck(it) }, ::authenticate,
            { envelope, current -> current() && peer.owner(envelope) }, { host.refresh() })
        host = AndroidDriveTaskHost(peer, worker, main, { task, uri, access ->
            check(task == peer.task && uri == picker && access == FileAccess.UPLOAD_ONLY)
            peer.file
        }, decisions, { error("Unexpected Inbox route") }, { snapshot ->
            if (::thread.isInitialized && snapshot != null) thread.render(snapshot)
        })
        host.nativeCurrent = { id, tab ->
            ui { seat.currentTaskTab(id, tab.ref, tab.profile.wire, tab.version, tab.site) }
        }
        host.fileFetch = { url, out, allowed ->
            check(url.rawQuery == "token=fixture" && allowed())
            peer.bytes.copyInto(out)
        }
    }

    private val picker = Uri.parse("content://a38.test/transcript")
    private fun present() = !stopped && !activity.isFinishing && !activity.isDestroyed &&
        (activity.hasWindowFocus() || showing) &&
        activity.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false

    private fun authenticate(card: OwnerOperationCard, action: String, allowed: () -> Boolean, done: (JSONObject?) -> Unit) {
        val enrollment = peer.keys.approval
        val id = UUID.randomUUID()
        val end = minOf(card.expiresAt.toEpochMilli(), System.currentTimeMillis() + 60_000)
        val exact = DriveOwnerApproval.statement(card, action, phone, enrollment.approvalRegistrationId(),
            enrollment.keyId(), id, end)
        check(card.caseHandle?.let { !exact.contains(it.value) } != false)
        val frame = DriveDeviceSigner.approvalFrame(card.domain, owner, phone, id, exact)
        prompt(frame, if (action == "approve") "Unlock to send" else "Unlock to " + action.replace('_', ' '),
            end, allowed) { signature ->
            done(signature?.let { JSONObject().put("statement_json", exact)
                .put("signature_der_base64", Base64.getEncoder().encodeToString(it)) })
        }
    }

    private fun prompt(frame: ByteArray, label: String, end: Long, allowed: () -> Boolean, done: (ByteArray?) -> Unit) {
        val registration = peer.keys.approval
        BrowserFillApprovalPrompt.sign(activity, registration, worker, frame, end, label, "North Quay · PhD",
            { allowed() && present() }, { visible ->
                if (visible) {
                    showing = true
                    status("A38_LOCK_" + ++challenge)
                }
            }).whenComplete { result, _ ->
            val signed = result as? ApprovalSigner.Signed
            val bytes = signed?.signatureDer()?.takeIf {
                signed.keyId() == registration.keyId() && registration.verifies(frame, it) && allowed()
            }
            DriveOwnerApproval.afterPrompt(activity, end, { bytes != null && present() && allowed() }) { focused ->
                showing = false
                done(bytes?.takeIf { focused && present() && allowed() })
            }
        }
    }

    private fun create() {
        val created = CompletableFuture<DriveTaskRef>()
        ui {
            val companion = DriveTaskCompanionHost(host, host::snapshot, host::stop, { picked ->
                picked(DriveTaskFile(picker, peer.file.name, peer.file.size))
            }, {}, enabled = true)
            thread = NativeDriveThread(activity, companion, ::present)
            val view = DriveTaskSetup.view(activity, companion.operations, companion.pickFile, companion.viewSettings) { task, files, failed ->
                if (files == listOf(peer.file) && failed == 0) created.complete(task)
            }
            page.addView(view)
            views(view).filterIsInstance<EditText>().first().setText("Prepare a fictional PhD application")
        }
        click("Add file or photo")
        await("temporary file") { textShown("Upload only") }
        click("Create task")
        check(created.get(20, TimeUnit.SECONDS) == peer.task)
        await("planning") { host.snapshot()?.files == listOf(peer.file) }
        ui {
            page.removeAllViews()
            page.addView(thread)
            thread.render(checkNotNull(host.snapshot()))
        }
        if (options.getString("phase") != "interrupt") done("create")
    }

    private fun invite(role: String) {
        val invitation = CompletableFuture<WorkerInvitation?>()
        val request = if (role == "main") null else host.workers().single()
        ui { host.requestInvitation(request) { invitation.complete(it) } }
        val issued = checkNotNull(invitation.get(20, TimeUnit.SECONDS))
        drainPoll()
        peer.join(issued, role)
        host.refresh()
        click("Unlock to add")
        await("$role confirmation", lock = true) { host.snapshot()?.participants?.any { it.name == role && it.live(Instant.now()) } == true }
        drainPoll()
        if (role == "main") {
            peer.research()
            host.refresh()
            await("reported by chat") { host.snapshot()?.reports?.size == 1 && host.workers().size == 1 &&
                textShown("A PDF transcript is accepted.") }
            done("research")
        } else done("worker")
    }

    /** Test APK only. The Personal runtime owns its profile, so accept only this
     * ephemeral leaf on this exact loopback socket for the three fixture pages. */
    private fun bindFixture(http: OwnerLinkLoopback, id: String, session: GeckoSession) {
        sessions[id] = session
        val source = http.source.toASCIIString()
        val pages = setOf(source, "$source?scene=references", "$source?scene=application")
        // Wait for the replacement document, including a new blank Personal tab.
        // Observing a still-loading document must invalidate every previous grant.
        val progress = checkNotNull(session.progressDelegate)
        session.progressDelegate = object : GeckoSession.ProgressDelegate by progress {
            private var started: String? = null
            override fun onPageStart(session: GeckoSession, url: String) {
                progress.onPageStart(session, url)
                started = url
                if (loaded[id] === session) loaded.remove(id)
            }
            override fun onPageStop(session: GeckoSession, success: Boolean) {
                progress.onPageStop(session, success)
                if (success && started in pages && sessions[id] === session) loaded[id] = session
            }
        }
        val previous = checkNotNull(session.navigationDelegate)
        session.navigationDelegate = object : GeckoSession.NavigationDelegate by previous {
            override fun onLoadError(session: GeckoSession, uri: String?, error: WebRequestError): GeckoResult<String>? {
                if (uri !in pages || error.code != WebRequestError.ERROR_SECURITY_BAD_CERT)
                    return previous.onLoadError(session, uri, error)
                session.navigationDelegate = previous
                val html = """<script>const failed = document.getFailedCertSecurityInfo();
                    if (failed?.errorIsOverridable && failed.certChainStrings[0] === "${http.encodedLeaf}") {
                        document.addCertException(true).then(() => location.reload());
                    }</script>"""
                return GeckoResult.fromValue("data:text/html;base64," +
                    Base64.getEncoder().encodeToString(html.toByteArray()))
            }
        }
    }

    private fun runDrive(http: OwnerLinkLoopback, interrupt: Boolean, unlinked: Boolean = false) {
        val site = checkNotNull(SessionPage.origin(http.source))
        val defaults = checkNotNull(RuleDefaults::class.java.getResourceAsStream("/site-rules.defaults.yaml"))
            .bufferedReader().use { RuleDefaults.parse(it.readText().replace(
                "  https://general.fixture.invalid: general", "  ${site.value}: general")) }
        val engine = RuleEngine(defaults, passkeyEnabled = true)
        fun inputs(origin: Origin, action: ActionClass): DriveRuleInputs? =
            if (origin == site) DriveRuleInputs(RuleRequest(owner.toString(), phone.toString(), permit.session().toString(),
                defaults.revision, origin, action, Preset.STANDARD), approvedInSetup = true) else null
        InstalledRuleEvaluation.bind(engine, { rules, request, rule, session, relaxation, _ ->
            rules.evaluate(request, rule, session, relaxation)
        }, { false }, ::present)
        InstalledRuleEvaluation.bindOriginInputs(engine, ::inputs)
        val policy = DrivePolicy(engine, checkNotNull(inputs(site, ActionClass.READ)).request)
        val runtime = ui { InstalledDriveRuntime.personalRuntime(activity) }
        val binding = if (unlinked) null else checkNotNull(host.session(permit.session()))
        try {
            val guarded = ui {
                InstalledDriveRuntime.openForFixture(activity, runtime, policy, NetworkAudit {}, ::present,
                    { stopped = true }, http.source)
            }.get(30, TimeUnit.SECONDS)
            try {
                ui {
                    page.removeAllViews()
                    seat = GeckoKitSeat(activity, runtime, guarded.pageMap, http.source, LemmaTokens.warmPaper, engine,
                        ::inputs, ::classifyBrowserTarget, guarded.driveGuard, {}, { SessionPage.origin(it) == site },
                        { false }, { id, session -> bindFixture(http, id, session) }, { stopped = true }, driveTask = binding,
                        privateProfiles = if (unlinked) ::present else null,
                        personalHandoff = if (unlinked) null else { _, session, uri -> returned = session; location = uri },
                        verifyPersonalScreenLock = if (binding == null) null else { origin, allow ->
                            check(origin == site.value)
                            val challengeBytes = ("a38.local-read\u0000" + origin + UUID.randomUUID()).toByteArray()
                            prompt(challengeBytes, "Unlock to allow read", System.currentTimeMillis() + 60_000,
                                { binding.current() && present() }) { if (it != null) { allow(); personalGranted = true } }
                        })
                    seat.observeState({ mode = it.mode }, {}, {})
                    commands = GeckoKitCommands({ seat }, {}, null) { false }
                    page.addView(seat.view)
                    val preset = DriveSetupPreset("standard", "Standard", emptyList())
                    seat.showSetup(DriveSetupRequest("Claude", site.value, "PhD application",
                        listOf(preset), preset.id, 15)) { true }
                }
                try {
                    click("Start")
                    await("Owner started") { mode == DriveMode.DRIVING }
                    if (binding == null) {
                        check(unlinked && !interrupt)
                        unlinkedOpening(http.source)
                        return
                    }
                    binding.activate()
                    await("signed session") { binding.current() }
                    awaitTab(1)
                    if (interrupt) interruptDrive(checkNotNull(options.getString("token")))
                    journey(http.source)
                } finally { ui { seat.close() } }
                await("signed session end") { peer.ended && !checkNotNull(binding).current() }
                check(ui { sessions.values.none { it.settings.usePrivateMode && it.isOpen } && returned?.isOpen == true })
            } finally { ui { guarded.close() } }
            val requests = http.sourceRequests
            ui { InstalledDriveRuntime.enableManualBrowsing(activity) }.get(30, TimeUnit.SECONDS)
            ui {
                val session = checkNotNull(returned)
                val path = java.io.File(activity.cacheDir, UUID.randomUUID().toString())
                val registry = SharedPersonalTabs(activity, "about:blank", path)
                val shell = ManualTabView.sharedPersonal(activity, "about:blank", registry, {}, emptyList(), { false })
                try {
                    page.removeAllViews()
                    page.addView(shell)
                    check(registry.adoptPersonal(session, location?.toASCIIString(), shell))
                    check(registry.knownPage(checkNotNull(shell.selectedOrdinaryTabId()))?.fullView?.session === session)
                    check(!registry.adoptPersonal(session, location?.toASCIIString(), shell))
                } finally { shell.close() }
            }
            check(http.sourceRequests == requests)
            done("end")
        } finally {
            ui { returned?.takeIf { it.isOpen }?.close() }
            InstalledRuleEvaluation.unbind(engine)
        }
    }

    private fun unlinkedOpening(source: URI) {
        await("Private page ready") {
            ui {
                val tab = seat.activeTab()
                tab != null && loaded[tab] === sessions.getValue(tab) && seat.privateTabProfiles
            }
        }
        check(seat.driveTask == null)
        fun standalone() = JSONObject("""{"source_kind":"standalone","opener_ref":null,"opener_version":null}""")
        fun request(opening: JSONObject) = JSONObject().put("opening", opening).put("steps", JSONArray().put(
            JSONObject().put("kind", "tab_open").put("url", "$source?scene=references")))
        stage = "Unlinked Personal refused"
        val denied = execute(Kind.ACT, request(standalone().put("profile", "personal"))).get(20, TimeUnit.SECONDS)
        check(denied.status() == "refused" && ui { sessions.size == 1 })
        stage = "Unlinked Private opening"
        act(request(standalone()))
        check(ui { sessions.size == 2 && sessions.values.all { it.isOpen && it.settings.usePrivateMode } })
        check(returned == null && !personalGranted && challenge == 0)
    }

    private fun journey(source: URI) {
        val initial = checkNotNull(host.snapshot()).liveTabs.single()
        // Run through the real Gecko seat. Both invalid openers must be refused before creating a tab.
        for ((ref, version, code) in listOf(
            Triple("missing", 1, "missing_opener"),
            Triple(initial.ref, initial.version + 1, "stale_opener"),
        )) {
            stage = code
            val opening = JSONObject().put("source_kind", "link").put("opener_ref", ref).put("opener_version", version)
            val step = JSONObject().put("kind", "tab_open").put("url", "$source?scene=references")
            val result = execute(Kind.ACT, JSONObject().put("steps", JSONArray().put(step)).put("opening", opening))
                .get(20, TimeUnit.SECONDS)
            check(result.status() == "refused" && result.payload().objectsFor("results").single().getString("code") == code)
            check(ui { sessions.size == 1 && seat.activeTab() == initial.ref })
        }
        for ((index, scene) in listOf("references", "application").withIndex()) {
            stage = "Open $scene"
            val opening = JSONObject().put("source_kind", "standalone")
                .put("opener_ref", JSONObject.NULL).put("opener_version", JSONObject.NULL)
            val step = JSONObject().put("kind", "tab_open").put("url", "$source?scene=$scene")
            act(JSONObject().put("steps", JSONArray().put(step)).put("opening", opening))
            awaitTab(index + 2)
        }
        val privateTabs = checkNotNull(host.snapshot()).liveTabs
        check(privateTabs.size == 3 && privateTabs.map { it.ref }.distinct().size == 3)
        check(privateTabs.dropLast(1).all { it.site.isEmpty() && it.field == null && it.fileVersions.isEmpty() })
        check(privateTabs.last().fileVersions[peer.file.ref] == peer.file.version)
        val originals = ui { privateTabs.map { sessions.getValue(it.ref) } }
        check(ui { originals.distinct().size == 3 && originals.all { it.isOpen && it.settings.usePrivateMode } })
        val application = privateTabs.last()
        done("tabs")

        ui {
            page.addView(thread)
            thread.render(checkNotNull(host.snapshot()))
        }
        invite("worker")
        grant("site") { host.grantSite(peer.main, application, it) }
        grant("file") { host.grantFile(peer.main, peer.file, it) }
        peer.propose(application)
        host.refresh()
        click("Unlock to appoint")
        await("case one", lock = true) { preview() != null }
        val first = checkNotNull(preview())
        click("Send this case")
        await("clarification", lock = true) { peer.releases == 1 && textShown("Is this within the scope of your task?") }
        click("Yes")
        click("Send answer")
        await("case two") { preview()?.let { it != first } == true }
        val second = checkNotNull(preview())
        host.refresh()
        worker.submit {}.get(20, TimeUnit.SECONDS)
        check(preview() == second)
        refused(first)
        click("Send this case")
        await("second release", lock = true) { peer.releases == 2 && textShown("Unlock to send") }
        refused(first)
        refused(second)
        check(challenge == 7)
        done("clarification")

        // Lose the return path only AFTER Gecko has proved the real assignment.
        // A new poll must use its independent read-only reconciliation API.
        val port = checkNotNull(host.filePort)
        val assignments = java.util.concurrent.atomic.AtomicInteger()
        val reads = java.util.concurrent.atomic.AtomicInteger()
        host.filePort = object : DriveFilePort by port {
            override fun assign(target: DriveFileTarget, artifact: DriveArtifact, bytes: ByteArray, claim: UUID): DriveFileResult {
                check(assignments.incrementAndGet() == 1 && bytes.contentEquals(peer.bytes))
                val proof = port.assign(target, artifact, bytes, claim)
                check(proof.status == DriveFileStatus.CONFIRMED && proof.facts?.isEmpty() == true)
                throw java.io.IOException("Synthetic lost callback")
            }

            override fun reconcile(target: DriveFileTarget, claim: UUID): DriveFileResult? {
                check(reads.incrementAndGet() == 1)
                return port.reconcile(target, claim)
            }
        }
        click("Unlock to send")
        await("uncertain receipt", lock = true) { textShown("Outcome uncertain. Do not retry.") }
        check(assignments.get() == 1 && peer.approvals == 1 && peer.reconciliations == 0)
        done("upload")
        host.refresh()
        await("site receipt") { textShown("Upload confirmed") }
        check(challenge == 8 && listOf(assignments.get(), reads.get(), peer.approvals, peer.claims,
            peer.downloads, peer.reconciliations).all { it == 1 })
        done("recovery")
        ui { page.removeView(thread) }

        stage = "Save draft"
        val before = read("private")
        check(before.containsText("Transcript attached") && before.containsText(COUNTS))
        val save = before.objectsFor("targets").single {
            it.optString("label") == "Save draft" && it.optString("where") == "in_view"
        }
        val step = JSONObject().put("kind", "click").put("target_ref", save.getString("target_ref"))
        act(JSONObject().put("snapshot_ref", before.getString("snapshot_ref")).put("steps", JSONArray().put(step)))
        val after = read("private")
        check(after.containsText("Draft saved") && after.containsText(COUNTS))
        done("draft")
        check(after.containsText("Final declaration") && after.containsText("Your turn"))
        done("declaration")

        // Switching profiles does not authorize even a first Personal read.
        ui { seat.showModeSwitch() }
        click("Switch")
        await("fresh Personal tab") {
            ui { !originals.last().isOpen && sessions[application.ref]?.let { it.isOpen && !it.settings.usePrivateMode } == true }
        }
        val personal = ui { sessions.getValue(application.ref).also { it.loadUri(source.toASCIIString()) } }
        awaitTab(3, TabProfileKind.PERSONAL)
        click("Give back")
        await("ready for Personal read") { mode == DriveMode.DRIVING }
        val denied = execute(Kind.SNAPSHOT, JSONObject()).handle { answer, failure ->
            failure != null || answer.status() == "refused" && !answer.payload().has("document")
        }.get(20, TimeUnit.SECONDS)
        check(denied && challenge == 8)
        click("Unlock to allow read")
        await("separate Personal read grant", lock = true) { personalGranted }
        click("Give back")
        await("resumed") { mode == DriveMode.DRIVING }
        val fresh = read("personal")
        check(fresh.containsText("Synthetic admissions portal") && fresh.containsText("No document attached") &&
            fresh.containsText("Assignments 0 · Submissions 0 · Fees 0") && challenge == 9)
        done("personal")
        ui { seat.showTaskGroup() }
        click("End Drive")
        click("Close 2 Private tabs")
        await("Private tabs gone") { ui { originals.none { it.isOpen } && returned === personal && personal.isOpen } }
    }

    private fun grant(resource: String, start: ((DecisionOutcome) -> Unit) -> Unit) {
        stage = "grant $resource"
        val answer = CompletableFuture<DecisionOutcome>()
        ui { start { answer.complete(it) } }
        check(answer.get(60, TimeUnit.SECONDS) == DecisionOutcome.ACCEPTED)
        ui {}
        drainPoll()
    }

    private fun preview() = host.snapshot()?.events?.filterIsInstance<DriveTaskEvent.SecurityCase>()?.singleOrNull()?.preview?.ref

    private fun refused(handle: CaseRef) {
        val result = CompletableFuture<DecisionOutcome>()
        ui { host.releaseCase(handle) { result.complete(it) } }
        check(result.isDone && result.get() == DecisionOutcome.CHANGED)
    }

    private fun awaitTab(count: Int, profile: TabProfileKind = TabProfileKind.PRIVATE) {
        await("tab $count") {
            ui {
                val selected = seat.activeTab() ?: return@ui false
                if (loaded[selected] !== sessions.getValue(selected)) return@ui false
                seat.observeTaskTab()
                val tabs = host.snapshot()?.liveTabs.orEmpty()
                val tab = tabs.lastOrNull() ?: return@ui false
                tabs.size == count && tab.profile == profile &&
                    seat.currentTaskTab(permit.session(), tab.ref, profile.wire, tab.version, tab.site)
            }
        }
        drainPoll()
    }

    // An invitation or tab report can enqueue its own refresh. Drain both
    // before advancing the peer so its next change cannot race a prior poll.
    private fun drainPoll() {
        val finished = CompletableFuture<Unit>()
        worker.execute { worker.execute { finished.complete(Unit) } }
        finished.get(20, TimeUnit.SECONDS)
        ui {}
    }

    private fun execute(kind: Kind, args: JSONObject): CompletableFuture<Outcome> {
        val issued = Instant.now()
        val nonce = UUID.randomUUID().toString()
        val queued = Queued(UUID.randomUUID(), owner, phone, key, permit.session(), permit.grant(),
            1, 1, 3, kind, issued, permit.ends(), nonce)
        val payload = if (options.getString("phase") == "unlinked") args else
            args.put("task_ref", peer.task.value).put("generation", 1)
        val claim = Claimed(queued.id(), phone, permit.session(), 3, kind, issued, permit.ends(), nonce, payload)
        val work = Work(queued, claim, permit) {
            !stopped && (mode == DriveMode.DRIVING || mode == DriveMode.WAITING_FOR_YOU) &&
                Instant.now() < permit.ends()
        }
        return ui { commands.execute(work) }
    }

    private fun act(args: JSONObject) {
        val response = execute(Kind.ACT, args)
        await("guarded action") {
            // Only the native edit decision on this synthetic origin. Never click site controls here.
            if (!response.isDone) ui { button("Allow once")?.performClick() }
            response.isDone
        }
        val outcome = response.get()
        val payload = outcome.payload()
        check(outcome.status() == "done" && payload.getJSONObject("page").getString("profile") == "private")
        check(payload.objectsFor("results").single().getString("outcome") == "applied")
    }

    private fun read(profile: String): JSONObject {
        val answer = execute(Kind.SNAPSHOT, JSONObject().put("scope", "page")).get(20, TimeUnit.SECONDS)
        check(answer.status() == "done" && answer.payload().getJSONObject("page").getString("profile") == profile)
        return answer.payload().getJSONObject("document")
    }

    private fun JSONObject.objectsFor(key: String): List<JSONObject> {
        val array = getJSONArray(key)
        return List(array.length()) { array.getJSONObject(it) }
    }

    private fun JSONObject.containsText(value: String) = objectsFor("text").any { value in it.getString("s") }

    private fun interruptDrive(token: String): Nothing {
        check(UUID.fromString(token).toString() == token)
        val tab = checkNotNull(host.snapshot()).liveTabs.single()
        peer.privateMessage(tab, token)
        host.refresh()
        await("Private event present") {
            host.snapshot()?.events?.filterIsInstance<DriveTaskEvent.Message>()?.singleOrNull()?.let {
                it.transient && it.text == token && it.scope.tabRef == tab.ref
            } == true
        }
        ui {
            page.addView(thread)
            thread.render(checkNotNull(host.snapshot()))
        }
        await("Private event in the thread") { textShown(token) }
        check(ui { sessions.getValue(tab.ref).let { it.isOpen && it.settings.usePrivateMode } })
        status("A38_PRIVATE_ACTIVE_" + Process.myPid())
        // Test APK only. Deliberately do not give the activity a cleanup callback.
        Process.killProcess(Process.myPid())
        error("Process did not exit")
    }

    private fun inspect(token: String) {
        check(UUID.fromString(token).toString() == token)
        val patterns = listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE).map { token.toByteArray(it) }
        val overlap = patterns.maxOf { it.size } - 1
        val buffer = ByteArray(64 * 1024 + overlap)
        fun scan(file: java.io.File) {
            file.inputStream().use { stream ->
                var carry = 0
                while (true) {
                    val count = stream.read(buffer, carry, buffer.size - carry)
                    if (count < 0) break
                    for (pattern in patterns) {
                        for (position in 0..(carry + count - pattern.size)) {
                            if (buffer[position] == pattern[0]) check(!pattern.indices.all {
                                pattern[it] == buffer[position + it]
                            })
                        }
                    }
                    val total = count + carry
                    carry = minOf(overlap, total)
                    buffer.copyInto(buffer, 0, total - carry, total)
                }
            }
        }
        check(targetContext.dataDir.isDirectory)
        for (root in listOf(targetContext.dataDir, targetContext.createDeviceProtectedStorageContext().dataDir)) {
            if (!root.exists()) continue
            val base = root.canonicalFile.toPath()
            base.toFile().walkTopDown().onFail { _, failure -> throw failure }
                .onEnter { it.canonicalFile.toPath().startsWith(base) && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
                .filter { it.isFile && it.canonicalFile.toPath().startsWith(base) }.forEach(::scan)
        }
        status("A38_FRESH_PROCESS_" + Process.myPid())
    }

    private fun views(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(views(view.getChildAt(i)))
    }

    private fun button(label: String) = views(activity.window.decorView).filterIsInstance<Button>().firstOrNull {
        it.isShown && it.isEnabled && it.text.toString() == label
    }

    private fun click(label: String) = await(label) { ui { button(label)?.performClick() == true } }

    private fun textShown(label: String) = ui {
        views(activity.window.decorView).filterIsInstance<TextView>().any { it.isShown && label in it.text }
    }

    private fun <T> ui(block: () -> T): T {
        if (Looper.myLooper() === Looper.getMainLooper()) return block()
        val future = FutureTask { block() }
        runOnMainSync(future)
        return future.get()
    }

    private fun await(label: String, lock: Boolean = false, until: () -> Boolean) {
        stage = label
        val end = SystemClock.elapsedRealtime() + if (lock) 60_000 else 20_000
        while (!until()) {
            check(SystemClock.elapsedRealtime() < end)
            SystemClock.sleep(150)
        }
    }

    private fun status(marker: String) = sendStatus(0, Bundle().apply { putString(REPORT_KEY_STREAMRESULT, "$marker\n") })
    private fun done(scene: String) = status("A38_DONE_$scene")

    companion object {
        private const val COUNTS = "Assignments 1 · Submissions 0 · Fees 0"
    }
}
