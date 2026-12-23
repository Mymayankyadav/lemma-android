package io.github.mymayankyadav.lemma.browser.session

import android.app.Activity
import android.os.SystemClock
import android.widget.Toast
import io.github.mymayankyadav.lemma.browser.securefill.AndroidPasswordFill
import io.github.mymayankyadav.lemma.browser.securefill.BrowserActReceipt
import io.github.mymayankyadav.lemma.browser.securefill.BrowserPorts
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import io.github.mymayankyadav.lemma.browser.drive.DriveTaskBinding
import io.github.mymayankyadav.lemma.browser.drive.DriveTabOpening
import org.lemma.browser.agent.tabs.DriveTabBinding
import org.lemma.browser.agent.tabs.DriveTabProfile
import org.lemma.browser.approvals.DriveEndFile
import org.lemma.browser.agent.DriveAudit
import org.lemma.browser.agent.DriveGuard
import org.lemma.browser.agent.DriveMode
import org.lemma.browser.agent.DriveRuleInputs
import org.lemma.browser.agent.DriveRulePolicy
import org.lemma.browser.agent.DriveState
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.GeckoDriveBrowser
import org.lemma.browser.agent.PageRead
import org.lemma.browser.agent.RequestEndpoint
import org.lemma.browser.agent.StepContext
import org.lemma.browser.agent.StepTarget
import org.lemma.browser.agent.payment.PaymentHandover
import org.lemma.browser.approvals.DriveSetupRequest
import org.lemma.browser.approvals.DriveSetupSelection
import org.lemma.browser.approvals.GeckoDriveSeat
import org.lemma.browser.approvals.LemmaColors
import org.lemma.browser.approvals.approvedFileRule
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.core.InstalledRuleEvaluation
import org.lemma.browser.shell.companion.drive.DriveLiveTab
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Decision
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.RuleEngine
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebResponse
import java.net.URI
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference
import java.util.function.BooleanSupplier

/** Configures the real Kit seat so command authority reaches its rule and input checks. */
class GeckoKitSeat(
    private val activity: Activity,
    runtime: GeckoRuntime,
    extension: WebExtension,
    initialPage: URI,
    theme: LemmaColors,
    private val engine: RuleEngine,
    inputs: (Origin, ActionClass) -> DriveRuleInputs?,
    classifyTarget: (StepTarget) -> ActionClass?,
    guard: DriveGuard,
    audit: DriveAudit,
    allowsUri: (URI) -> Boolean,
    receiveDownload: (WebResponse) -> Boolean,
    onTabSession: (String, GeckoSession) -> Unit,
    onStop: () -> Unit,
    expectedScriptWrite: (StepContext) -> RequestEndpoint? = { null },
    onOwnerOpen: ((GeckoDriveBrowser.OwnerOpen) -> Unit)? = null,
    override val driveTask: DriveTaskBinding? = null,
    personalHandoff: ((String, GeckoSession, URI?) -> Unit)? = null,
    verifyPersonalScreenLock: ((String, () -> Unit) -> Unit)? = null,
    private val privateProfiles: (() -> Boolean)? = null,
) : AutoCloseable, GeckoKitCommands.Seat {
    private val fence = CommandRuleFence()
    @Volatile private var driving = false
    private val actReceipt = AtomicReference<BrowserActReceipt?>()
    private val tabs = mutableMapOf<String, GeckoSession>()
    private var closed = false
    private val hasRegistry = driveTask != null || privateProfiles != null
    override val privateTabProfiles get() = !closed && driveTask == null && privateProfiles?.invoke() == true
    private var paymentBinding = BrowserSecureFillBinding.current(activity)
    private val paymentDeadline = paymentBinding?.let { binding ->
        OwnerPaymentSignals.beforeDeadline(binding.permit.ends(), Instant::now, SystemClock::elapsedRealtime) { true }
    }
    private var ports = paymentBinding?.let(::openPorts)
    override var ownerOpening = false
        private set
    private var approvedFiles: GeckoApprovedFiles? = null
    private val seat = run {
        val supervised = ports?.ownsDriveAutofill() == true
        val guarded = fence.policy(engine, { origin, action ->
            when (action) {
                ActionClass.SECRET_FILL_CODE, ActionClass.SECRET_FILL_PASSWORD ->
                    if (ports?.allows(origin, action) == true) inputs(origin, action) else null
                else -> inputs(origin, action)
            }
        }, expectedScriptWrite, classifyTarget)
        val policy = DriveRulePolicy(guarded.engine, guarded.rules, guarded.expectedScriptWrite,
            approvalMetadata = { context -> guarded.approvalFrom(context) { ports?.approvalMetadata(it) } },
            passkeyEnabled = supervised, classifyTarget = guarded.classifyTarget)
        val legacyPolicy = if (supervised) {
            guarded.explainUnverifiedClicks(policy.withSecureFill(BrowserPorts.secureFill { ports })) { reason ->
                if (ports?.ownsDriveAutofill() == true && activity.hasWindowFocus()) {
                    Toast.makeText(activity, reason, Toast.LENGTH_LONG).show()
                }
            }
        } else policy
        val commandPolicy = fence.dispatchPolicy(legacyPolicy, guarded)
        val installedPolicy = org.lemma.browser.agent.DrivePolicy { context ->
            val files = approvedFiles
            when {
                files == null || !files.busy -> commandPolicy.evaluate(context)
                !fence.idle -> org.lemma.browser.agent.StepPermission.Block
                else -> files.permission(context, engine, inputs)
            }
        }
        GeckoDriveSeat(activity, runtime, extension, initialPage, theme,
            policy = installedPolicy, taskTabsEnabled = hasRegistry,
            personalHandoff = personalHandoff.takeIf { driveTask != null },
            verifyPersonalScreenLock = driveTask?.let { task ->
                verifyPersonalScreenLock?.let { verify ->
                    { site, grant ->
                        if (!closed && task.current()) verify(site) {
                            if (!closed && task.current()) grant()
                        }
                    }
                }
            },
            guard = guard, audit = DriveAudit { event ->
                val performedAt = System.currentTimeMillis()
                audit.record(event)
                actReceipt.get()?.record(event, performedAt)
            }, allowsUri = { uri ->
                allowsUri(uri) || SessionPage.origin(uri)?.let { origin ->
                    InstalledRuleEvaluation.evaluateOrigin(engine, origin, ActionClass.NAVIGATE) in
                        setOf(Decision.ALLOW, Decision.SESSION_ONLY)
                } == true
            }, receiveDownload = receiveDownload,
            onTabSession = { id, session ->
                tabs.entries.removeAll { !it.value.isOpen }
                tabs[id] = session
                onTabSession(id, session)
            },
            approvalAuthority = if (supervised) BrowserPorts.approvalAuthority { ports } else null,
            onStop = onStop,
            paymentHandover = paymentBinding?.let {
                PaymentHandover { status -> paymentBinding?.recordPayment(status.wireValue) }
            },
            deferOwnerPage = true, supervisedAutofill = supervised,
            onBlockedDestination = { uri -> SessionPage.origin(uri)?.let { fence.requestSiteAccess(engine, it, inputs) } },
            onOwnerOpen = onOwnerOpen?.let { offer ->
                { link -> if (fence.active && InstalledRuleEvaluation.siteAccessEnabled(engine)) offer(link) }
            },
            // No command is bound while a file is assigned, so the task's live rules answer, not the fenced ones.
            approvedFileRule = driveTask?.let { approvedFileRule(engine, it.session.toString(), inputs) })
    }
    init {
        InstalledDriveRuntime.bindStepOpen(seat, runtime)
        driveTask?.let { task ->
            approvedFiles = GeckoApprovedFiles(task, seat, { driving && fence.idle }) { target ->
                currentTaskTab(target.session, target.tab.ref, target.tab.profile.wire, target.tab.version, target.tab.site)
            }
            seat.configureTaskGroup({ task.files().map { (name, expiry) -> DriveEndFile(name, expiry) } }, task.showThread)
        }
    }

    private data class DeviceTab(val current: DriveTabBinding, val origin: String, val live: List<DriveTabBinding>)
    private var reported: DeviceTab? = null

    /** No Work exists at bootstrap. Only B50's owner-only, content-free state may be read here. */
    private fun deviceTab(): DeviceTab? {
        if (closed || !hasRegistry || driveTask?.current?.invoke() == false) return null
        val state = seat.taskTabState() ?: return null
        if (driveTask == null && state.live.any { it.profile != DriveTabProfile.PRIVATE }) return null
        val origin = SessionPage.selected(state.origin.toString())?.let(SessionPage::origin)?.value ?: return null
        if (origin != state.origin.toString() || state.live.singleOrNull { it == state.current } == null) return null
        return DeviceTab(state.current, origin, state.live.toList())
    }

    internal fun observeTaskTab() {
        val task = driveTask ?: return
        val live = deviceTab()
        if (live != reported) {
            reported = live
            if (live != null) task.observe(live.current, live.origin, live.live) else task.unavailable()
        }
    }

    private val workflowRuleInputs = inputs

    /** A manager-backed file review has no field action. Verify read access to this live origin.
     * SEND, page edits and command work continue through their dedicated classifiers. */
    internal fun permitsWorkspaceReview(session: java.util.UUID, tab: DriveLiveTab): Boolean {
        if (closed || ownerOpening || !activity.hasWindowFocus() || !fence.idle || approvedFiles?.busy == true ||
            tab.profile.wire != "personal" || tab.field != "page" ||
            !currentTaskTab(session, tab.ref, tab.profile.wire, tab.version, tab.site)) return false
        val origin = Origin.parse(tab.site) ?: return false
        val rules = workflowRuleInputs(origin, ActionClass.READ) ?: return false
        val request = rules.request
        if (request.action != ActionClass.READ || request.origin != origin || request.sessionId != session.toString()) return false
        val result = InstalledRuleEvaluation.evaluate(engine, request, rules.site, rules.session, rules.relaxation)
        return result == Decision.ALLOW || result == Decision.SESSION_ONLY && rules.approvedInSetup
    }

    internal fun currentTaskTab(session: java.util.UUID, ref: String, profile: String, version: Int, site: String): Boolean {
        val live = deviceTab() ?: return false
        return driveTask?.session == session && live.current.tabRef == ref && live.current.profile.wireName == profile &&
            live.current.tabVersion == version.toLong() && live.origin == site && live == reported
    }

    private var paymentWatch = paymentBinding?.let(::watchPayments)
    private val paymentOwnership = paymentBinding?.let {
        try {
            InstalledDriveRuntime.bindOwnerPayment(seat, runtime) { !closed && paymentWatch?.asBoolean == true }
        } catch (failure: RuntimeException) {
            paymentWatch?.close()
            throw failure
        }
    }
    private val paymentStop = paymentBinding?.let {
        OwnerPaymentSignals.register(activity) {
            try { InstalledDriveRuntime.cancelOwnerPayment(seat) } finally { paymentWatch?.close() }
        }
    }

    internal fun mountWorkflowControls(
        kit: io.github.mymayankyadav.lemma.browser.journey.InstalledWorkflowKit,
        companion: org.lemma.browser.shell.companion.drive.DriveTaskCompanionHost,
        runtime: io.github.mymayankyadav.lemma.browser.drive.WorkflowRuntime,
        host: io.github.mymayankyadav.lemma.browser.drive.AndroidWorkflowHost,
        target: io.github.mymayankyadav.lemma.browser.drive.workflow.WorkflowBinding,
    ): AutoCloseable? {
        val task = driveTask ?: return null
        if (closed || ownerOpening || !task.current() || task.task != target.task ||
            task.session.toString() != target.session || task.generation.toLong() != target.generation) return null
        return kit.mount(companion, seat, runtime, host, target)
    }

    val view get() = seat.view

    internal fun showModeSwitch() = seat.showModeSwitch()
    internal fun showTaskGroup() = seat.showTaskGroup()

    fun showSetup(request: DriveSetupRequest, configure: (DriveSetupSelection) -> Boolean) =
        seat.showSetup(request, configure)

    fun onPictureInPictureModeChanged(active: Boolean) = seat.onPictureInPictureModeChanged(active)

    internal fun observeState(listener: (DriveState) -> Unit, resume: () -> Unit, stop: () -> Unit) =
        InstalledDriveRuntime.bindOwnerLifecycle(seat, { state ->
            driving = !closed && state.mode == DriveMode.DRIVING
            listener(state)
        }, resume, stop) {
            InstalledRuleEvaluation.siteAccessAuthenticating(engine) ||
                (!closed && driveTask?.authenticating() == true)
        }

    internal fun pauseRetainingPage() {
        closePorts()
        InstalledDriveRuntime.pauseSeat(seat)
    }

    internal fun resumeRetainedPage(): Boolean {
        closePorts()
        val binding = paymentBinding?.let { previous ->
            val fresh = BrowserSecureFillBinding.current(activity)
            if (fresh == null || fresh === previous || fresh.connection !== previous.connection || fresh.permit != previous.permit) {
                return false
            }
            fresh
        }
        try {
            ports = binding?.let(::openPorts)
            if (!InstalledDriveRuntime.resumeSeat(seat) || closed || binding?.current() == false) {
                closePorts()
                return false
            }
            if (binding != null) {
                // Give back retires the old checkout before a new proof can authorize payment.
                paymentWatch?.close()
                paymentWatch = watchPayments(binding)
                paymentBinding = binding
            }
            return true
        } catch (failure: RuntimeException) {
            closePorts()
            throw failure
        }
    }

    private fun watchPayments(binding: BrowserSecureFillBinding): OwnerPaymentStopMonitor {
        val deadline = checkNotNull(paymentDeadline)
        val current = BooleanSupplier { deadline.asBoolean && binding.ownerPaymentCurrent() }
        return OwnerPaymentStopMonitor({
            current.asBoolean &&
                binding.gateway.rules(binding.connection).policy().opt("sessionId") == binding.permit.session().toString() &&
                current.asBoolean
        }, current, SystemClock::elapsedRealtime)
    }

    private fun openPorts(binding: BrowserSecureFillBinding): BrowserPorts {
        val passwordFill = AndroidPasswordFill(activity, ::autofillView, tabs::get)
        val settings = BrowserSafetySettings(activity, binding) { ports?.cancel() }
        return BrowserPorts.create(activity, binding, passwordFill, fence::active, settings,
            retainVerifiedFill = { actReceipt.get()?.retain(it) == true })
    }

    private fun autofillView() = InstalledDriveRuntime.autofillView(seat)

    private fun closePorts() {
        actReceipt.getAndSet(null)?.close()
        val retiring = ports
        ports = null
        retiring?.close()
    }

    override fun read(work: Work, request: PageRead) = fence.run(work) {
        val profiled = driveTask != null || hasRegistry && work.command().protocol() == 3
        val before = if (profiled) checkNotNull(deviceTab()) else null
        seat.read(request).thenApply { page ->
            val tab = activeTab()
            if (work.active().asBoolean) page.data.put("tab", tab)
            val task = driveTask
            if (before != null && work.active().asBoolean) {
                val live = checkNotNull(deviceTab())
                check(before == live && (task == null || work.command().session() == task.session) && live.current.tabRef == tab &&
                    SessionPage.selected(page.data.getString("url"))?.let(SessionPage::origin)?.value == live.origin)
                page.data.put("profile", live.current.profile.wireName)
                if (task != null && reported != live) {
                    task.observe(live.current, live.origin, live.live)
                    reported = live
                }
            }
            page
        }
    }

    override fun activeTab(): String? {
        val current = autofillView().session ?: return null
        return tabs.entries.firstOrNull { it.value === current && it.value.isOpen }?.key
    }

    override fun listTabs(work: Work) = fence.run(work) { seat.listTabs() }

    override fun run(work: Work, steps: List<DriveStep>) = fence.run(work, steps) {
        val capture = BrowserActReceipt(work, steps)
        check(actReceipt.compareAndSet(null, capture))
        fun release() {
            actReceipt.compareAndSet(capture, null)
            capture.close()
        }
        try {
            val task = driveTask
            val before = if (hasRegistry) checkNotNull(deviceTab()) else null
            val running = if (before == null) {
                fence.dispatchSteps(work, steps, seat::run, seat::runClassified)
            } else {
                val binding = before.current
                check(binding.tabRef == activeTab() && work.active().asBoolean &&
                    (task == null || task.current() && work.command().session() == task.session))
                if (task == null && work.claim().args().has("opening")) check(privateTabProfiles)
                fence.dispatchBoundSteps(work, steps, binding, seat::runBound, seat::runBoundClassified)
            }
            val reply = running.thenApply { results ->
                val rows = DriveTabOpening.distinguishOpener(steps, results, before?.current) {
                    before?.takeIf { work.active().asBoolean && (task != null || privateTabProfiles) &&
                        it == deviceTab() && it.current.tabRef == activeTab() }?.live
                }
                capture.outcome(rows, InstalledDriveRuntime.paymentOrigin(seat))
            }
            reply.whenComplete { _, _ ->
                release()
                if (reply.isCancelled) running.cancel(false)
            }
            reply
        } catch (failure: Throwable) {
            release()
            throw failure
        }
    }

    internal fun openOwnerLink(runtime: InstalledDriveRuntime.SeatRuntime, offer: GeckoDriveBrowser.OwnerOpen,
                               ownerPresent: () -> Boolean): CompletableFuture<Boolean> {
        if (closed || ownerOpening || !fence.idle || !ownerPresent()) return CompletableFuture.completedFuture(false)
        ownerOpening = true
        return try {
            runtime.openOwnerLink(offer, ownerPresent).whenComplete { _, _ -> ownerOpening = false }
        } catch (failure: RuntimeException) {
            ownerOpening = false
            CompletableFuture<Boolean>().apply { completeExceptionally(failure) }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        driving = false
        paymentWatch?.close()
        closePorts()
        paymentStop?.close()
        paymentOwnership?.close()
        tabs.clear()
        driveTask?.retire?.invoke()
        seat.close()
    }
}
