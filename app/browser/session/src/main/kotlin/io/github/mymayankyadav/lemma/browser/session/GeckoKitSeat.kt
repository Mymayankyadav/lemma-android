package io.github.mymayankyadav.lemma.browser.session

import android.app.Activity
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import org.lemma.browser.agent.DriveAudit
import org.lemma.browser.agent.DriveGuard
import org.lemma.browser.agent.DriveRuleInputs
import org.lemma.browser.agent.DriveState
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.GeckoDriveBrowser
import org.lemma.browser.agent.RequestEndpoint
import org.lemma.browser.agent.StepContext
import org.lemma.browser.agent.StepTarget
import org.lemma.browser.approvals.DriveSetupRequest
import org.lemma.browser.approvals.DriveSetupSelection
import org.lemma.browser.approvals.GeckoDriveSeat
import org.lemma.browser.approvals.LemmaColors
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.core.InstalledRuleEvaluation
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Origin
import org.lemma.browser.rules.RuleEngine
import org.lemma.browser.rules.Decision
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebResponse
import java.net.URI
import java.util.concurrent.CompletableFuture

/** Configures the real Kit seat so command authority reaches its rule and input checks. */
class GeckoKitSeat(
    activity: Activity,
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
) : AutoCloseable {
    private val fence = CommandRuleFence()
    internal var ownerOpening = false
        private set
    private val seat = GeckoDriveSeat(activity, runtime, extension, initialPage, theme,
        fence.policy(engine, inputs, expectedScriptWrite, classifyTarget), guard, audit,
        { uri ->
            if (allowsUri(uri)) true else {
                val origin = SessionPage.origin(uri)
                if (origin == null) false else {
                    InstalledRuleEvaluation.evaluateOrigin(engine, origin, ActionClass.NAVIGATE) in
                        setOf(Decision.ALLOW, Decision.SESSION_ONLY)
                }
            }
        }, receiveDownload, onTabSession, onStop, null, true,
        { uri -> SessionPage.origin(uri)?.let { fence.requestSiteAccess(engine, it, inputs) } },
        onOwnerOpen?.let { offer -> { link -> if (fence.active && InstalledRuleEvaluation.siteAccessEnabled(engine)) offer(link) } })

    val view get() = seat.view

    fun showSetup(request: DriveSetupRequest, configure: (DriveSetupSelection) -> Boolean) =
        seat.showSetup(request, configure)

    fun onPictureInPictureModeChanged(active: Boolean) = seat.onPictureInPictureModeChanged(active)

    internal fun observeState(listener: (DriveState) -> Unit, resume: () -> Unit, stop: () -> Unit) =
        InstalledDriveRuntime.bindOwnerLifecycle(seat, listener, resume, stop) {
            InstalledRuleEvaluation.siteAccessAuthenticating(engine)
        }

    internal fun pauseRetainingPage() = InstalledDriveRuntime.pauseSeat(seat)
    internal fun resumeRetainedPage(): Boolean = InstalledDriveRuntime.resumeSeat(seat)

    internal fun read(work: Work) = fence.run(work) { seat.read() }

    internal fun listTabs(work: Work) = fence.run(work) { seat.listTabs() }

    internal fun run(work: Work, steps: List<DriveStep>) = fence.run(work) { seat.run(steps) }

    internal fun openOwnerLink(runtime: InstalledDriveRuntime.SeatRuntime, offer: GeckoDriveBrowser.OwnerOpen,
                               ownerPresent: () -> Boolean): CompletableFuture<Boolean> {
        if (ownerOpening || !fence.idle || !ownerPresent()) return CompletableFuture.completedFuture(false)
        ownerOpening = true
        return try {
            runtime.openOwnerLink(offer, ownerPresent).whenComplete { _, _ -> ownerOpening = false }
        } catch (failure: RuntimeException) {
            ownerOpening = false
            CompletableFuture<Boolean>().apply { completeExceptionally(failure) }
        }
    }

    override fun close() = seat.close()
}
