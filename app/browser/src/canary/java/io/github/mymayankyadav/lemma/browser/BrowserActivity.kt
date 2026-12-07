package io.github.mymayankyadav.lemma.browser

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionPane
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionPolicy
import io.github.mymayankyadav.lemma.browser.session.GeckoKitCommands
import io.github.mymayankyadav.lemma.browser.session.GeckoKitHistory
import io.github.mymayankyadav.lemma.browser.session.GeckoKitSeat
import io.github.mymayankyadav.lemma.browser.session.InstalledBrowserGateway
import io.github.mymayankyadav.lemma.browser.session.InstalledBrowserGateway.BrowserBinding
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Outcome
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work
import org.lemma.browser.agent.DriveMode
import org.lemma.browser.agent.PauseReason
import org.lemma.browser.approvals.DriveSetupPreset
import org.lemma.browser.approvals.DriveSetupRequest
import org.lemma.browser.approvals.LemmaTokens
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.core.InstalledDriveRuntime.SeatRuntime
import org.lemma.browser.guard.DrivePolicy
import org.lemma.browser.rules.ActionClass
import org.lemma.browser.rules.Origin
import org.lemma.browser.shell.ManualTabView
import org.lemma.browser.shell.PrivateTabsActivity
import org.lemma.browser.shell.history.HistoryStore
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** Owns the Kit's personal browser and the phone's supervised session surface. */
class BrowserActivity : Activity() {
    private class Guarded(
        val ticket: CompletableFuture<Unit>,
        val seat: GeckoKitSeat,
        val runtime: SeatRuntime,
        val commands: GeckoKitCommands,
    )

    private val main = Handler(Looper.getMainLooper())
    private lateinit var page: FrameLayout
    private lateinit var pane: BrowserSessionPane
    private lateinit var gateway: InstalledBrowserGateway
    private var browser: ManualTabView? = null
    private var guarded: Guarded? = null
    private var guardMode = DriveMode.STOPPED
    private var mounting: CompletableFuture<Unit>? = null
    private var openingGuard = false
    private var restoringManual = false
    private var destroyed = false
    private var incomingAddress: String? = null
    private var incomingAccess: UUID? = null
    private var readingAccess = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val launch = BrowserIntent.parse(intent?.action, intent?.dataString)
        if (launch == null || !BrowserEntry.isAvailable(this)) {
            finish()
            return
        }

        page = FrameLayout(this)
        gateway = InstalledBrowserGateway(this, { browser?.selectedPersonalTab()?.address },
            ::mountGuarded, ::cancelGuarded)
        pane = BrowserSessionPane(this, gateway, object : BrowserSessionHost.Kit {
            override fun execute(work: Work): CompletableFuture<Outcome> =
                guarded?.commands?.execute(work) ?: CompletableFuture.completedFuture(Outcome.refused("offline"))

            override fun pause() = cancelGuarded()
        })
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(page, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(pane, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        pane.setNotificationsAvailable(AndroidLifeGateway.instance()?.notificationsConfigured() == true)
        setContentView(root)
        if (savedInstanceState == null) {
            incomingAddress = launch.address()
            incomingAccess = BrowserEntry.accessRequest(intent)
        }
        restoreBrowser()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!::pane.isInitialized) return
        val launch = BrowserIntent.parse(intent.action, intent.dataString) ?: return
        setIntent(intent)
        if (launch.address() != null) {
            pane.ownerTookOver()
            incomingAddress = launch.address()
            openIncomingAddress()
        }
        incomingAccess = BrowserEntry.accessRequest(intent)
        deliverAccessRequest()
    }

    override fun onResume() {
        super.onResume()
        if (::pane.isInitialized) {
            pane.setResumed(true)
            deliverAccessRequest()
        }
    }

    override fun onPause() {
        if (::pane.isInitialized) pane.setResumed(false)
        super.onPause()
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (::pane.isInitialized) {
            pane.setTopResumed(isTopResumedActivity)
            if (isTopResumedActivity) deliverAccessRequest()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::pane.isInitialized) main.post { deliverAccessRequest() }
    }

    override fun onPictureInPictureModeChanged(inPictureInPicture: Boolean, configuration: Configuration) {
        super.onPictureInPictureModeChanged(inPictureInPicture, configuration)
        if (!::pane.isInitialized) return
        if (inPictureInPicture) pane.enteredPictureInPicture()
        pane.visibility = if (inPictureInPicture) View.GONE else View.VISIBLE
        browser?.onPictureInPictureModeChanged(inPictureInPicture)
    }

    @Deprecated("Use Android's back dispatcher where available")
    override fun onBackPressed() {
        if (guarded?.seat?.view?.dismissSheet() == true) {
            if (mounting != null) pane.ownerTookOver()
            return
        }
        super.onBackPressed()
    }

    override fun onDestroy() {
        destroyed = true
        try {
            if (::pane.isInitialized) pane.close()
            cancelGuarded()
            browser?.close()
            browser = null
        } finally {
            if (::gateway.isInitialized) gateway.close()
            super.onDestroy()
        }
    }

    private fun deliverAccessRequest() {
        val id = incomingAccess ?: return
        if (destroyed || readingAccess || !pane.visibleAndUnlocked()) return
        readingAccess = true
        gateway.pendingRequest(id).whenComplete { request, failure ->
            main.post {
                readingAccess = false
                if (incomingAccess == id) {
                    incomingAccess = null
                    if (!destroyed && pane.visibleAndUnlocked()) {
                        if (request != null && request.current()) pane.request(request.access)
                        else pane.requestUnavailable(failure)
                    }
                }
                deliverAccessRequest()
            }
        }
    }

    private fun restoreBrowser() {
        if (destroyed || isFinishing || browser != null || restoringManual || openingGuard || guarded != null) return
        restoringManual = true
        InstalledDriveRuntime.enableManualBrowsing(this).whenComplete { _, failure ->
            main.post {
                restoringManual = false
                if (destroyed || isFinishing) return@post
                if (failure != null) {
                    page.addView(TextView(this).apply { text = "The browser could not open" })
                    return@post
                }
                val controls = if (packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
                    listOf(Button(this).apply {
                        setText(R.string.lemma_browser_picture_in_picture)
                        isAllCaps = false
                        setOnClickListener { enterBrowserPictureInPicture() }
                    })
                } else emptyList()
                val shell = ManualTabView.personal(this, START_PAGE, { PrivateTabsActivity.open(this, START_PAGE) }, controls)
                browser = shell
                page.removeAllViews()
                page.addView(shell, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                shell.onPictureInPictureModeChanged(isInPictureInPictureMode)
                openIncomingAddress()
            }
        }
    }

    private fun openIncomingAddress() {
        val address = incomingAddress ?: return
        val shell = browser ?: return
        incomingAddress = null
        shell.openExternalAddress(address)
    }

    private fun mountGuarded(binding: BrowserBinding, current: () -> Boolean): CompletableFuture<Unit> {
        val reply = CompletableFuture<Unit>()
        main.post {
            val policy = binding.policy
            val address = binding.address?.let { runCatching { URI(it) }.getOrNull() }
            val origin = address?.let(BrowserSessionPolicy::origin)
            val manual = browser
            if (!mayMount(current) || manual == null || openingGuard || guarded != null || address == null ||
                origin == null || !policy.permitsRead(origin)
            ) {
                reply.completeExceptionally(IllegalStateException("This page is unavailable for a session"))
                return@post
            }
            val selected = policy.inputs(origin, ActionClass.READ)
            val network = DrivePolicy(policy.engine, selected.request,
                siteRule = { policy.inputs(origin, it).site },
                sessionRule = { policy.inputs(origin, it).session },
                relaxation = { policy.inputs(origin, it).relaxation })
            browser = null
            manual.close()
            page.removeAllViews()
            mounting = reply
            openingGuard = true
            val expire = Runnable { if (mounting === reply) cancelGuarded() }
            val remaining = Duration.between(Instant.now(), binding.permit.ends()).toMillis().coerceAtLeast(0)
            main.postDelayed(expire, remaining)
            reply.whenComplete { _, _ -> main.removeCallbacks(expire) }
            val stillMounting = { mounting === reply && !reply.isDone && mayMount(current) }
            try {
                InstalledDriveRuntime.open(this, network, policy.networkAudit, stillMounting) {
                    if (guarded?.ticket === reply || mounting === reply) pane.ownerTookOver()
                }.whenComplete { runtime, failure ->
                    main.post {
                        openingGuard = false
                        if (failure != null || runtime == null || !stillMounting()) {
                            runtime?.close()
                            reply.completeExceptionally(failure ?: IllegalStateException("Session canceled"))
                            if (mounting === reply) mounting = null
                            restoreBrowser()
                        } else {
                            try {
                                showGuarded(binding, runtime, address, origin, reply, stillMounting)
                            } catch (failure: RuntimeException) {
                                runtime.close()
                                reply.completeExceptionally(failure)
                                cancelGuarded()
                            }
                        }
                    }
                }
            } catch (failure: RuntimeException) {
                openingGuard = false
                reply.completeExceptionally(failure)
                cancelGuarded()
            }
        }
        return reply
    }

    private fun mayMount(current: () -> Boolean) = !destroyed && pane.visibleAndUnlocked() && current()

    private fun showGuarded(binding: BrowserBinding, runtime: SeatRuntime, address: URI, origin: Origin,
                            reply: CompletableFuture<Unit>, current: () -> Boolean) {
        val policy = binding.policy
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val colors = if (night) LemmaTokens.warmGraphite else LemmaTokens.warmPaper
        val setup = binding.setup
        val history = if (setup.history()) {
            GeckoKitHistory(HistoryStore.personal(this), policy.engine, policy::inputs, policy.audit)
        } else null
        val seat = GeckoKitSeat(this, runtime.runtime, runtime.pageMap, address, colors, policy.engine,
            policy::inputs, policy::classify, runtime.driveGuard, policy.audit,
            { BrowserSessionPolicy.origin(it) == origin && policy.permitsRead(origin) },
            { false }, { _, _ -> }, { if (guarded?.runtime === runtime) pane.stopSession() })
        val commands = GeckoKitCommands({ seat }, ::cancelGuarded, history) { guardMode == DriveMode.DRIVING }
        guarded = Guarded(reply, seat, runtime, commands)
        seat.observeState { state ->
            if (guarded?.seat !== seat) return@observeState
            guardMode = state.mode
            if (state.mode == DriveMode.YOU_ARE_DRIVING &&
                state.pauseReason in setOf(PauseReason.TOUCH, PauseReason.KEY, PauseReason.KEYBOARD, PauseReason.TAKE_OVER)
            ) pane.ownerTookOver()
        }
        page.addView(seat.view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        pane.guardReady()
        val preset = DriveSetupPreset(setup.preset(), setup.preset().replaceFirstChar(Char::uppercase), emptyList())
        seat.showSetup(DriveSetupRequest("Claude", origin.value, setup.task(), listOf(preset), preset.id, 15, setup.history())) { choice ->
            val matches = choice.preset == setup.preset() && choice.minutes == 15 && choice.task.trim() == setup.task() &&
                choice.historySearch == setup.history()
            if (!matches || !current()) false else {
                main.post {
                    if (current() && guardMode == DriveMode.DRIVING) {
                        mounting = null
                        reply.complete(Unit)
                    }
                }
                true
            }
        }
    }

    private fun cancelGuarded() {
        val pending = mounting
        mounting = null
        val old = guarded
        guarded = null
        guardMode = DriveMode.STOPPED
        pending?.completeExceptionally(IllegalStateException("Session canceled"))
        if (old != null) {
            try {
                old.seat.close()
            } finally {
                old.runtime.close()
                page.removeAllViews()
            }
        }
        if ((pending != null || old != null) && !destroyed) restoreBrowser()
    }

    private fun enterBrowserPictureInPicture() {
        val shell = browser ?: return
        val rect = Rect()
        val params = PictureInPictureParams.Builder()
        if (shell.pageBounds(rect)) params.setSourceRectHint(rect)
        try {
            enterPictureInPictureMode(params.build())
        } catch (_: IllegalStateException) {
            // Android can revoke foreground PiP eligibility between the click and this call.
        }
    }

    companion object {
        private const val START_PAGE = "about:blank"

        @JvmStatic
        fun isAvailable(context: Context): Boolean = BrowserEntry.isAvailable(context)

        /** Opens the same task as the launcher and the Android default-browser intent. */
        @JvmStatic
        fun open(context: Context, url: String?): Boolean = BrowserEntry.open(context, url)
    }
}
