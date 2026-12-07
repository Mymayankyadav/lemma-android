package io.github.mymayankyadav.lemma.browser.session

import android.app.Activity
import android.os.SystemClock
import io.github.mymayankyadav.lemma.browser.securefill.AndroidPasswordFill
import io.github.mymayankyadav.lemma.browser.securefill.BrowserPorts
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import org.lemma.browser.agent.DriveAudit
import org.lemma.browser.agent.DriveGuard
import org.lemma.browser.agent.DriveRuleInputs
import org.lemma.browser.agent.DriveRulePolicy
import org.lemma.browser.agent.DriveState
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.RequestEndpoint
import org.lemma.browser.agent.StepContext
import org.lemma.browser.agent.StepTarget
import org.lemma.browser.agent.payment.PaymentHandover
import org.lemma.browser.approvals.DriveSetupRequest
import org.lemma.browser.approvals.DriveSetupSelection
import org.lemma.browser.approvals.GeckoDriveSeat
import org.lemma.browser.approvals.LemmaColors
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.RuleEngine
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebResponse
import java.net.URI
import java.time.Instant

/** Configures the real Kit seat so command authority reaches its rule and input checks. */
class GeckoKitSeat(
    private val activity: Activity,
    runtime: GeckoRuntime,
    extension: WebExtension,
    initialPage: URI,
    theme: LemmaColors,
    engine: RuleEngine,
    inputs: (Origin, ActionClass) -> DriveRuleInputs?,
    classifyTarget: (StepTarget) -> ActionClass?,
    guard: DriveGuard,
    audit: DriveAudit,
    allowsUri: (URI) -> Boolean,
    receiveDownload: (WebResponse) -> Boolean,
    onTabSession: (String, GeckoSession) -> Unit,
    onStop: () -> Unit,
    expectedScriptWrite: (StepContext) -> RequestEndpoint? = { null },
) : AutoCloseable {
    private val fence = CommandRuleFence()
    private val tabs = mutableMapOf<String, GeckoSession>()
    private var closed = false
    private val originalBinding = BrowserSecureFillBinding.current(activity)
    private var ports = originalBinding?.let(::openPorts)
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
        GeckoDriveSeat(activity, runtime, extension, initialPage, theme,
            policy = if (supervised) policy.withSecureFill(BrowserPorts.secureFill { ports }) else policy,
            guard = guard, audit = audit, allowsUri = allowsUri, receiveDownload = receiveDownload,
            onTabSession = { id, session ->
                tabs.entries.removeAll { !it.value.isOpen }
                tabs[id] = session
                onTabSession(id, session)
            },
            approvalAuthority = if (supervised) BrowserPorts.approvalAuthority { ports } else null,
            onStop = onStop,
            paymentHandover = originalBinding?.let { binding -> PaymentHandover { binding.recordPayment(it.wireValue) } },
            deferOwnerPage = true, supervisedAutofill = supervised)
    }
    private val paymentWatch = originalBinding?.let { binding ->
        val current = OwnerPaymentSignals.beforeDeadline(binding.permit.ends(), Instant::now,
            SystemClock::elapsedRealtime, binding::ownerPaymentCurrent)
        OwnerPaymentStopMonitor({
            binding.ownerPaymentCurrent() &&
                binding.gateway.rules(binding.connection).policy().opt("sessionId") == binding.permit.session().toString() &&
                binding.ownerPaymentCurrent()
        }, current, SystemClock::elapsedRealtime)
    }
    private val paymentOwnership = paymentWatch?.let { watch ->
        try {
            InstalledDriveRuntime.bindOwnerPayment(seat, runtime) { !closed && watch.asBoolean }
        } catch (failure: RuntimeException) {
            watch.close()
            throw failure
        }
    }
    private val paymentStop = paymentWatch?.let { watch ->
        OwnerPaymentSignals.register(activity) {
            try { InstalledDriveRuntime.cancelOwnerPayment(seat) } finally { watch.close() }
        }
    }

    val view get() = seat.view

    fun showSetup(request: DriveSetupRequest, configure: (DriveSetupSelection) -> Boolean) =
        seat.showSetup(request, configure)

    fun onPictureInPictureModeChanged(active: Boolean) = seat.onPictureInPictureModeChanged(active)

    internal fun observeState(listener: (DriveState) -> Unit, resume: () -> Unit, stop: () -> Unit) =
        InstalledDriveRuntime.bindOwnerLifecycle(seat, listener, resume, stop)

    internal fun pauseRetainingPage() {
        closePorts()
        InstalledDriveRuntime.pauseSeat(seat)
    }

    internal fun resumeRetainedPage(): Boolean {
        closePorts()
        ports = BrowserSecureFillBinding.current(activity)?.let(::openPorts)
        val resumed = InstalledDriveRuntime.resumeSeat(seat)
        if (!resumed) closePorts()
        return resumed
    }

    private fun openPorts(binding: BrowserSecureFillBinding): BrowserPorts {
        val passwordFill = AndroidPasswordFill(activity, ::autofillView, tabs::get)
        val settings = BrowserSafetySettings(activity, binding) { ports?.cancel() }
        return BrowserPorts.create(activity, binding, passwordFill, fence::active, settings)
    }

    private fun autofillView() = InstalledDriveRuntime.autofillView(seat)

    private fun closePorts() {
        val retiring = ports
        ports = null
        retiring?.close()
    }

    internal fun read(work: Work) = fence.run(work) { seat.read() }

    internal fun listTabs(work: Work) = fence.run(work) { seat.listTabs() }

    internal fun run(work: Work, steps: List<DriveStep>) = fence.run(work, steps) { seat.run(steps) }

    override fun close() {
        if (closed) return
        closed = true
        paymentWatch?.close()
        closePorts()
        paymentStop?.close()
        paymentOwnership?.close()
        tabs.clear()
        seat.close()
    }
}
