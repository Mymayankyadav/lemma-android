package io.github.mymayankyadav.lemma.browser.session

import android.app.Activity
import android.os.SystemClock
import io.github.mymayankyadav.lemma.browser.securefill.AndroidPasswordFill
import io.github.mymayankyadav.lemma.browser.securefill.BrowserPorts
import io.github.mymayankyadav.lemma.browser.securefill.SecureFillKitAdapter
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import org.lemma.browser.agent.DriveAudit
import org.lemma.browser.agent.DriveGuard
import org.lemma.browser.agent.DriveRuleInputs
import org.lemma.browser.agent.DriveState
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.RequestEndpoint
import org.lemma.browser.agent.StepContext
import org.lemma.browser.agent.StepTarget
import org.lemma.browser.agent.payment.PaymentHandover
import org.lemma.browser.approvals.DriveSetupRequest
import org.lemma.browser.approvals.DriveSetupSelection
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
    private val seat = SecureFillKitAdapter.createSeat(activity, runtime, extension, initialPage, theme,
        fence.policy(engine, { origin, action ->
            when (action) {
                ActionClass.SECRET_FILL_CODE, ActionClass.SECRET_FILL_PASSWORD ->
                    if (ports?.allows(origin, action) == true) inputs(origin, action) else null
                else -> inputs(origin, action)
            }
        }, expectedScriptWrite, classifyTarget), guard, audit, allowsUri, receiveDownload, { id, session ->
            tabs.entries.removeAll { !it.value.isOpen }
            tabs[id] = session
            onTabSession(id, session)
        }, onStop, originalBinding?.let { binding -> PaymentHandover { binding.recordPayment(it.wireValue) } },
        { ports })
    private val paymentWatch = originalBinding?.let { binding ->
        val current = OwnerPaymentSignals.beforeDeadline(binding.permit.ends(), Instant::now,
            SystemClock::elapsedRealtime, binding::ownerPaymentCurrent)
        OwnerPaymentStopMonitor(binding.connection.commands(), current, SystemClock::elapsedRealtime)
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

    internal fun observeState(listener: (DriveState) -> Unit, resume: () -> Unit) =
        InstalledDriveRuntime.bindOwnerLifecycle(seat, listener, resume)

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
