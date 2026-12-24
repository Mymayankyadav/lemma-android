package org.lemma.browser.core

import android.app.Activity
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import org.lemma.browser.agent.DriveGuard
import org.lemma.browser.agent.DriveState
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.GeckoDriveBrowser
import org.lemma.browser.agent.GuardLease
import org.lemma.browser.agent.PageMapper
import org.lemma.browser.approvals.GeckoDriveSeat
import org.lemma.browser.guard.AuditChannel
import org.lemma.browser.guard.AuditDestination
import org.lemma.browser.guard.DrivePolicy
import org.lemma.browser.guard.DriveScope
import org.lemma.browser.guard.NetworkAudit
import org.lemma.browser.guard.NetworkAuditPhase
import org.lemma.browser.guard.NetworkGuard
import org.lemma.browser.guard.configuration
import org.lemma.browser.guard.endpoint
import org.lemma.browser.rules.Decision
import org.json.JSONObject
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController.EnableSource
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Kit-module adapter. The Activity closes its manual tabs before switching the runtime into Drive. */
object InstalledDriveRuntime {
    private const val GUARD_ID = "network-guard@lemma.invalid"
    private const val GUARD_ASSET = "resource://android/assets/lemma-guard/"
    private var guard: NetworkGuard? = null
    private var active: SeatRuntime? = null
    private var transition = CompletableFuture.completedFuture(Unit)

    /** The supervised Personal view installs its Watch extension on the already-owned runtime. */
    fun personalRuntime(activity: Activity): GeckoRuntime = BrowserRuntime.engine(activity, BrowserProfile.Personal)
    fun isPersonalProcess(context: Context): Boolean = BrowserRuntime.isPersonalProcess(context)

    /** Restore ordinary tabs only after the previous guarded sessions have been closed. */
    fun enableManualBrowsing(activity: Activity): CompletableFuture<Unit> = transition {
        check(active == null)
        val controller = BrowserRuntime.engine(activity, BrowserProfile.Personal).webExtensionController
        val result = CompletableFuture<Unit>()
        controller.list().then { extensions ->
            val installed = extensions?.firstOrNull { it.id == GUARD_ID }
            if (installed == null || !installed.metaData.enabled) GeckoResult.fromValue(installed)
            else controller.disable(installed, EnableSource.APP)
        }.accept({ result.complete(Unit) }, { result.completeExceptionally(requireNotNull(it)) })
        result
    }

    /** Wait for both the BF3 network scope and BF2 page-map extension before opening an AI tab. */
    fun open(
        activity: Activity,
        policy: DrivePolicy,
        audit: NetworkAudit,
        current: () -> Boolean,
        onGuardFailure: () -> Unit,
        ownerPage: URI,
    ): CompletableFuture<SeatRuntime> = open(activity, policy, audit, current, onGuardFailure, ownerPage) {
        BrowserRuntime.engine(activity, BrowserProfile.Personal)
    }

    /** The device fixture uses a disposable Gecko profile with trust for its loopback HTTPS servers. */
    fun openForFixture(activity: Activity, runtime: GeckoRuntime, policy: DrivePolicy, audit: NetworkAudit,
                       current: () -> Boolean, onGuardFailure: () -> Unit, ownerPage: URI): CompletableFuture<SeatRuntime> {
        mainThread()
        check(activity.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 && guard == null)
        return open(activity, policy, audit, current, onGuardFailure, ownerPage) { runtime }
    }

    private fun open(
        activity: Activity,
        policy: DrivePolicy,
        audit: NetworkAudit,
        current: () -> Boolean,
        onGuardFailure: () -> Unit,
        ownerPage: URI,
        engine: () -> GeckoRuntime,
    ): CompletableFuture<SeatRuntime> = transition {
        check(active == null && current())
        val reply = CompletableFuture<SeatRuntime>()
        val runtime = engine()
        val controller = runtime.webExtensionController
        val denied = AtomicLong()
        val revision = AtomicReference<String>()
        val sink = AuditDestination("lemma-installed-browser-drive", NetworkAudit { decision ->
            audit.record(decision)
            if (decision.phase == NetworkAuditPhase.DENIAL && decision.epoch == revision.get()) denied.incrementAndGet()
        })
        val channel = AuditChannel(sink.endpoint(activity))
        val configuration = policy.configuration().put("strictGet", true)
            .put("siteAccess", policy.siteAccessEnabled())
            .put("ownerBootstrap", ownerPage.toASCIIString())
        val scope = DriveScope(configuration, channel, ownerWatching = policy::ownerWatching,
            safeRead = policy::allowsSafeRead, allowsRelease = policy::allowsRelease,
            ownerOpen = policy::allowsOwnerOpen, stepOpen = policy::allowsStepOpen) { from, to, action ->
            GeckoResult.fromValue(policy.evaluate(from, to, action))
        }

        controller.ensureBuiltIn(GUARD_ASSET, GUARD_ID).then { extension ->
            check(current())
            controller.enable(requireNotNull(extension), EnableSource.APP)
        }.then {
            check(current())
            guard?.let { GeckoResult.fromValue(it) }
                ?: NetworkGuard.install(activity, runtime, channel, "lemma-installed-drive-audit.sqlite")
        }.then { installed ->
            val network = requireNotNull(installed).also { guard = it }
            check(current())
            network.drive(scope).then { PageMapper.install(runtime) }.map { pageMap ->
                check(current())
                revision.set(network.auditRevision)
                SeatRuntime(activity, runtime, requireNotNull(pageMap), network, denied, revision, scope, onGuardFailure).also { ready ->
                    network.watchSession {
                        ready.close()
                        onGuardFailure()
                    }
                    active = ready
                }
            }
        }.accept({ reply.complete(requireNotNull(it)) }, { reply.completeExceptionally(requireNotNull(it)) })
        reply
    }

    /** The browser host owns visibility and its mode-aware keep-awake flag. */
    fun bindOwnerLifecycle(
        seat: GeckoDriveSeat,
        onState: (DriveState) -> Unit,
        resume: () -> Unit,
        stop: () -> Unit,
        siteAccessAuthenticating: () -> Boolean,
    ) {
        mainThread()
        seat.hostOwnsKeepScreenOn = true
        seat.hostState = onState
        seat.hostResumeRequest = resume
        seat.hostStopRequest = stop
        seat.hostSiteAccessAuthenticating = siteAccessAuthenticating
    }

    /** Let an approved `go` in this seat load its page through this runtime's guard. */
    fun bindStepOpen(seat: GeckoDriveSeat, runtime: GeckoRuntime) {
        mainThread()
        seat.hostStepOpen = active?.takeIf { it.runtime === runtime }?.let { installed -> installed::openStep }
    }

    fun pauseSeat(seat: GeckoDriveSeat) = seat.pauseFromHost()
    fun resumeSeat(seat: GeckoDriveSeat): Boolean = seat.resumeFromHost()
    fun paymentOrigin(seat: GeckoDriveSeat): String? = seat.publishedPaymentOrigin

    fun autofillView(seat: GeckoDriveSeat): GeckoView = seat.autofillView
    fun cancelOwnerPayment(seat: GeckoDriveSeat) = seat.cancelPaymentFromOwner()

    fun bindOwnerPayment(seat: GeckoDriveSeat, runtime: GeckoRuntime, current: () -> Boolean): AutoCloseable {
        mainThread()
        val installed = checkNotNull(active?.takeIf { it.runtime === runtime })
        val hasPrompt = { seat.hasOwnerPaymentPrompt }
        seat.hostPaymentCurrent = current
        installed.ownerPaymentPrompt = hasPrompt
        return AutoCloseable {
            if (installed.ownerPaymentPrompt === hasPrompt) installed.ownerPaymentPrompt = { false }
            seat.hostPaymentCurrent = { false }
        }
    }

    class SeatRuntime internal constructor(
        private val activity: Activity,
        val runtime: GeckoRuntime,
        val pageMap: WebExtension,
        private val network: NetworkGuard,
        private val denied: AtomicLong,
        private val revision: AtomicReference<String>,
        private var scope: DriveScope,
        private val onGuardFailure: () -> Unit,
    ) : AutoCloseable {
        private var closed = false
        private var paused = false
        private var generation = 0L
        private var paymentParked = false
        private var watching = true
        private var stepsOpened = 0L
        internal var ownerPaymentPrompt: () -> Boolean = { false }

        val driveGuard = DriveGuard { context ->
            mainThread()
            if (closed || paused) CompletableFuture.completedFuture(null)
            else if (context.step is DriveStep.SecureFill) armSecureFillGuard()
            else {
                val revision = network.auditRevision
                val rejected = denied.get()
                val opened = stepsOpened
                CompletableFuture.completedFuture(object : GuardLease {
                    private var canceled = false

                    // Requests the new page makes stay blocked. They do not undo a `go` whose own load was proved.
                    override fun finish() = CompletableFuture.completedFuture(
                        !canceled && !closed && !paused && revision == network.auditRevision &&
                            (rejected == denied.get() || context.step is DriveStep.Navigate && opened != stepsOpened),
                    )

                    override fun cancel() { canceled = true }
                })
            }
        }

        private fun armSecureFillGuard(): CompletableFuture<GuardLease?> = network.driveRequestCheckpoint().thenApply { start ->
            if (start == null || closed || paused || start.revision != network.auditRevision) return@thenApply null
            object : GuardLease {
                private var canceled = false

                private fun current() = !canceled && !closed && !paused && start.revision == network.auditRevision

                override fun finish(): CompletableFuture<Boolean> {
                    if (!current()) return CompletableFuture.completedFuture(false)
                    return network.driveRequestCheckpoint().thenApply { end -> current() && end == start }
                }

                override fun cancel() { canceled = true }
            }
        }

        fun openOwnerLink(offer: GeckoDriveBrowser.OwnerOpen, ownerPresent: () -> Boolean): CompletableFuture<Boolean> {
            mainThread()
            val attempt = generation
            fun current() = !closed && !paused && generation == attempt && ownerPresent()
            return if (current()) offer.open(network::authorizeOwnerOpen, ::current)
                else CompletableFuture.completedFuture(false)
        }

        /** The rule engine approved this `go`. It gets one load of its address, and nothing else is admitted. */
        internal fun openStep(tabId: Int, page: URI, address: URI, authorized: () -> Boolean): GuardLease? {
            mainThread()
            val attempt = generation
            fun current() = !closed && !paused && generation == attempt && authorized()
            val ticket = (if (current()) network.authorizeStepOpen(tabId, page, address, ::current) else null) ?: return null
            return object : GuardLease by ticket {
                override fun finish() = ticket.finish().thenApply { opened -> opened.also { if (it) stepsOpened++ } }
            }
        }

        /** Park authority and network holds while preserving the owner's live Gecko document. */
        fun pause() {
            mainThread()
            if (closed) return
            // A mounted prompt needs its parked scope even while payment proof is pending.
            val keepCheckout = ownerPaymentPrompt()
            if (paymentParked && keepCheckout) return
            val attempt = ++generation
            paused = true
            paymentParked = keepCheckout
            val parking = if (keepCheckout) {
                // Rotate the epoch to abort held actions. Only guarded owner checkout and trusted GETs survive.
                val config = JSONObject(scope.configuration.toString()).put("ownerPaymentParked", true)
                config.remove("ownerBootstrap")
                network.drive(DriveScope(config, scope.audit) { _, _, _ -> GeckoResult.fromValue(Decision.BLOCKED) })
            } else {
                watching = false
                network.stop()
            }
            parking.accept({}, { if (!closed && generation == attempt) onGuardFailure() })
        }

        fun resume(policy: DrivePolicy, audit: NetworkAudit, current: () -> Boolean): CompletableFuture<Unit> {
            mainThread()
            val result = CompletableFuture<Unit>()
            if (closed || !paused || !current()) {
                result.completeExceptionally(IllegalStateException("The retained seat is unavailable"))
                return result
            }
            val attempt = ++generation
            paymentParked = false
            val sink = AuditDestination("lemma-installed-browser-drive", NetworkAudit { decision ->
                audit.record(decision)
                if (decision.phase == NetworkAuditPhase.DENIAL && decision.epoch == revision.get()) denied.incrementAndGet()
            })
            val channel = AuditChannel(sink.endpoint(activity))
            val refreshed = DriveScope(policy.configuration().put("strictGet", true).put("siteAccess", policy.siteAccessEnabled()), channel,
                ownerWatching = policy::ownerWatching, safeRead = policy::allowsSafeRead,
                allowsRelease = policy::allowsRelease, ownerOpen = policy::allowsOwnerOpen,
                stepOpen = policy::allowsStepOpen) { from, to, action ->
                GeckoResult.fromValue(policy.evaluate(from, to, action))
            }
            network.drive(refreshed).accept({
                if (closed || generation != attempt || !current()) {
                    if (!closed && generation == attempt) pause()
                    result.completeExceptionally(IllegalStateException("The owner request ended"))
                } else {
                    scope = refreshed
                    revision.set(network.auditRevision)
                    paused = false
                    if (!watching) {
                        network.watchSession { close(); onGuardFailure() }
                        watching = true
                    }
                    result.complete(Unit)
                }
            }, { result.completeExceptionally(requireNotNull(it)) })
            return result
        }

        override fun close() {
            mainThread()
            if (closed) return
            closed = true
            paused = true
            generation++
            network.stop().accept({}, {})
            if (active === this) active = null
        }
    }

    private fun <T> transition(action: () -> CompletableFuture<T>): CompletableFuture<T> {
        mainThread()
        val result = CompletableFuture<T>()
        val previous = transition
        transition = result.handle { _, _ -> Unit }
        previous.whenComplete { _, _ -> Handler(Looper.getMainLooper()).post {
            try {
                action().whenComplete { value, failure ->
                    if (failure == null) result.complete(value) else result.completeExceptionally(failure)
                }
            } catch (failure: RuntimeException) {
                result.completeExceptionally(failure)
            }
        } }
        return result
    }

    private fun mainThread() = check(Looper.myLooper() == Looper.getMainLooper())
}
