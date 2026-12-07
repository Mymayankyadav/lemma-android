package org.lemma.browser.core

import android.app.Activity
import android.os.Handler
import android.os.Looper
import org.lemma.browser.agent.DriveGuard
import org.lemma.browser.agent.DriveState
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
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController.EnableSource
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
    ): CompletableFuture<SeatRuntime> = transition {
        check(active == null && current())
        val reply = CompletableFuture<SeatRuntime>()
        val runtime = BrowserRuntime.engine(activity, BrowserProfile.Personal)
        val controller = runtime.webExtensionController
        val denied = AtomicLong()
        val revision = AtomicReference<String>()
        val sink = AuditDestination("lemma-installed-browser-drive", NetworkAudit { decision ->
            audit.record(decision)
            if (decision.phase == NetworkAuditPhase.DENIAL && decision.epoch == revision.get()) denied.incrementAndGet()
        })
        val channel = AuditChannel(sink.endpoint(activity))
        val scope = DriveScope(policy.configuration(), channel) { from, to, action ->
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
                SeatRuntime(runtime, requireNotNull(pageMap), network, denied).also { ready ->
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
    fun bindOwnerLifecycle(seat: GeckoDriveSeat, onState: (DriveState) -> Unit) {
        mainThread()
        seat.hostOwnsKeepScreenOn = true
        seat.hostState = onState
    }

    class SeatRuntime internal constructor(
        val runtime: GeckoRuntime,
        val pageMap: WebExtension,
        private val network: NetworkGuard,
        private val denied: AtomicLong,
    ) : AutoCloseable {
        private var closed = false

        val driveGuard = DriveGuard {
            mainThread()
            if (closed) CompletableFuture.completedFuture(null)
            else {
                val revision = network.auditRevision
                val rejected = denied.get()
                CompletableFuture.completedFuture(object : GuardLease {
                    private var canceled = false

                    override fun finish() = CompletableFuture.completedFuture(
                        !canceled && !closed && revision == network.auditRevision && rejected == denied.get(),
                    )

                    override fun cancel() { canceled = true }
                })
            }
        }

        override fun close() {
            mainThread()
            if (closed) return
            closed = true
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
