package io.github.mymayankyadav.lemma.browser.mini

import android.app.AlertDialog
import android.app.Instrumentation
import android.content.ClipboardManager
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.Toast
import io.github.mymayankyadav.lemma.browser.BrowserIdle
import io.github.mymayankyadav.lemma.browser.R
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKit.Mode
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKit.Size
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Attach
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Setup
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Started
import io.github.mymayankyadav.lemma.browser.session.InstalledBrowserGateway.PendingRequest
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.AccessRequest
import io.github.mymayankyadav.lemma.gateway.CommandGateway
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind
import org.json.JSONObject
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.guard.NetworkAudit
import org.lemma.browser.rules.Origin
import org.lemma.browser.agent.watch.LiveWatchInput
import org.lemma.browser.agent.watch.WatchAction
import org.lemma.browser.agent.watch.WatchAudit
import org.lemma.browser.agent.watch.WatchPolicy
import org.lemma.browser.agent.watch.WatchSession
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebExtension
import java.io.Closeable
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/** Replaces only the Core transport and Watch test URL; Android, B39, Gecko, audit, and lease routing run normally. */
internal object MiniWatchCompanionInstrumentation {
    fun run(instrumentation: Instrumentation, activity: MiniBrowserHostInstrumentation.FixtureActivity,
            adapter: MiniBrowserKit, controller: Any) {
        val fixtureDocument = activity.assets.open("a24-fixture/bf4-watch.html").use { it.readBytes() }
        Loopback(fixtureDocument).use { loopback ->
            // Keep clipboard setup and cleanup outside the live Watch lease.
            val clipboard = activity.getSystemService(ClipboardManager::class.java)
            val previousClip = ui(instrumentation) { clipboard.primaryClip }
            var copying = false
            val runtime = ui(instrumentation) { InstalledDriveRuntime.personalRuntime(activity) }
            val installed = gecko(instrumentation) { runtime.webExtensionController.list() }
            installed.firstOrNull { it.id == "watch-view@lemma.invalid" }?.let { existing ->
                gecko(instrumentation) { runtime.webExtensionController.uninstall(existing) }
            }
            val extension = gecko(instrumentation) { installLoopbackWatch(runtime) }
            val gateway = FixtureGateway()
            val audits = mutableListOf<Int>()
            val live = AtomicReference<WatchSession>()
            val fixture = MiniWatchConnection(activity, { !activity.isFinishing }, { visible(activity, controller) },
                { loopback.address.toString() }, { binding ->
                    attachLoopbackWatch(controller, adapter.view(), binding, loopback.address) { visible(activity, controller) }
                        .also(live::set)
                }, { B39.call(controller, "resumeWatchFromOwner") == true }, { B39.call(controller, "pauseWatch") },
                { B39.call(controller, "detachWatch") }, gateway, observeReport = gateway::observeReport)
            gateway.mount = { current ->
                val tab = checkNotNull(B39.call(controller, "getSelectedTab"))
                val binding = MiniWatchConnection.Binding(extension, { event ->
                    check(B39.call(event, "getApplied") == true)
                    audits += B39.call(event, "getCount") as Int
                }, { origin, action -> origin.value == FIXTURE_ORIGIN && action == WatchAction.READ })
                fixture.mountAuthorizedWatch(B39.call(tab, "getId") as String, current, binding)
            }
            val savedWatch = ui(instrumentation) {
                val field = adapter.javaClass.getDeclaredField("watch").apply { isAccessible = true }
                val previous = field.get(adapter) as MiniWatchConnection
                field.set(adapter, fixture)
                previous
            }
            try {
                checkSecondaryWindow(instrumentation, activity, fixture, gateway, live)
                val tab = ui(instrumentation) { checkNotNull(adapter.open(loopback.address.toString(), Mode.DOCK_BOTTOM)) }
                val dock = openWatchOnlyPanel(instrumentation, activity, adapter, controller, tab, "dockCompanion",
                    "The loopback Watch results did not paint")
                // The live page can keep the main queue busy beyond the original attachment.
                // Observe this one Close tap before changing modes, without draining unrelated work.
                val closeAt = SystemClock.elapsedRealtime()
                var closeState = ""
                tapButton(instrumentation, dock.view, "×", waitForIdle = false)
                awaitValue(instrumentation, "The docked Watch strip did not close", {
                    "stage=close ageMs=${SystemClock.elapsedRealtime() - closeAt} $closeState"
                }) {
                    val cleared = field(adapter.view(), "companionView") == null
                    val detached = dock.view.parent == null && !dock.view.isAttachedToWindow
                    closeState = "cleared=$cleared detached=$detached"
                    Unit.takeIf { cleared && detached }
                }
                ui(instrumentation) { check(adapter.show(Mode.FLOAT, null)) }
                val floating = openWatchOnlyPanel(instrumentation, activity, adapter, controller, tab, "floatCompanion",
                    "The floating Watch page did not regain visibility")
                check(live.get() == null && !fixture.ownsSession(gateway.permit.session())) {
                    "Opening the Companion strip started Watch before the Owner chose Start Watch"
                }
                fun startWatch(panel: WatchPanel): WatchWindow {
                    val startAt = SystemClock.elapsedRealtime()
                    var state = ""
                    tapButton(instrumentation, panel.view, activity.getString(R.string.mini_watch_start), waitForIdle = false)
                    awaitValue(instrumentation, "The fixture's authorized Watch window did not start", {
                        "stage=start ageMs=${SystemClock.elapsedRealtime() - startAt} $state"
                    }) {
                        val route = fixture.ownsSession(gateway.permit.session())
                        val registered = route && MiniBrowserKitAdapter.ownsWatchSession(gateway.permit.session())
                        val now = Instant.now()
                        state = "route=$route registered=$registered recipient=${gateway.recipient != null} " +
                            "ownerFocus=${activity.hasWindowFocus()} attachFresh=${now.isBefore(gateway.attach.expires())} " +
                            "permitFresh=${now.isBefore(gateway.permit.ends())}"
                        Unit.takeIf { route && registered }
                    }
                    await(instrumentation, "Stop Watch did not have a full touch target alongside the attach code") {
                        panel.view.hasWatchTouchTarget(activity.getString(R.string.mini_watch_stop_button))
                    }
                    return ui(instrumentation) { WatchWindow(activity, adapter, fixture, gateway, panel.document) }
                }
                // Keep the chooser, notice and approval on one uninterrupted authorization.
                // A real clipboard write can involve System UI and outlive that authorization.
                val window = startWatch(floating)
                assertOpen(instrumentation, activity, adapter, gateway, window)
                assertNotificationAndApproval(instrumentation, activity, adapter, gateway, fixture, window)
                fun read() = gateway.submit(Kind.SNAPSHOT).get(3, TimeUnit.SECONDS)
                fun auditedRead(stage: String, counts: OptionsResume? = null) = awaitRead(
                    instrumentation, if (counts == null) ::read else ({
                        gateway.submit(Kind.SNAPSHOT, counts = counts).get(3, TimeUnit.SECONDS)
                    }), audits, stage, counts
                ) {
                    "pending=${field(activity.layer, "pendingAction") != null} popup=${field(activity.layer, "options") != null} " +
                        "focus=${activity.hasWindowFocus()} page=${adapter.watchPageVisible()} " +
                        "lease=${gateway.recipient != null} paused=${field(fixture, "serverPaused")} " +
                        "reading=${field(fixture, "reading")} port=${live.get()?.hasDocument == true}"
                }
                expectRefusalSoon(::read, "approval without explicit Resume")
                tapButton(instrumentation, adapter.view(), activity.getString(R.string.mini_watch_resume))
                auditedRead("approval Resume")
                val stoppedSession = checkNotNull(live.get())
                tapButton(instrumentation, adapter.view(), activity.getString(R.string.mini_watch_stop_button))
                expectRefusalSoon(::read, "Stop Watch")
                ui(instrumentation) {
                    check(gateway.stops == 1 && !fixture.ownsSession(gateway.permit.session()))
                    check(B39.call(checkNotNull(B39.call(controller, "getSnapshot")), "getWatchAttached") == false)
                    check(B39.readWatch(stoppedSession).isCompletedExceptionally)
                }
                val savedInstall = CompletableFuture<Unit>()
                ui(instrumentation) { gateway.nextInstall = savedInstall }
                tapButton(instrumentation, adapter.view(), activity.getString(R.string.mini_watch_start))
                tapButton(instrumentation, adapter.view(), activity.getString(R.string.mini_watch_stop_button))
                tapButton(instrumentation, adapter.view(), activity.getString(R.string.mini_watch_start))
                auditedRead("replacement Start")
                ui(instrumentation) {
                    check(gateway.stops == 2)
                    val replacement = live.get()
                    check(savedInstall.complete(Unit) && live.get() === replacement)
                }
                auditedRead("obsolete install")
                val title = ui(instrumentation) { field(adapter.view(), "title") as View }
                tap(instrumentation, title)
                expectRefusalSoon(::read, "owner input")
                await(instrumentation, "Watch page did not regain focus after the owner's touch") { visible(activity, controller) }
                val trace = ui(instrumentation) { OptionsTrace(activity, gateway) }
                try {
                    tapOwnerOptions(instrumentation, activity, adapter, controller, R.string.mini_host_resume_watch,
                        trace.document, trace)
                    auditedRead("Options Resume", OptionsResume())
                } finally {
                    ui(instrumentation) { trace.close() }
                }
                for ((event, suspend) in listOf<Pair<String, () -> Unit>>(
                    "bubble" to { check(adapter.show(Mode.BUBBLE, null)) },
                    "leave" to { activity.layer.onPause() },
                    "lock" to { adapter.setPhoneLocked(true) },
                )) {
                    val started = SystemClock.elapsedRealtime()
                    ui(instrumentation) {
                        suspend()
                        check(B39.readWatch(checkNotNull(live.get())).isCompletedExceptionally)
                    }
                    expectRefusalSoon(::read, event, started)
                    ui(instrumentation) {
                        adapter.setPhoneLocked(false)
                        activity.layer.onResume()
                        check(adapter.show(Mode.FLOAT, null))
                    }
                    await(instrumentation, "The page did not return after $event") { visible(activity, controller) }
                    expectRefusalSoon(::read, "restoring $event without an owner Resume")
                    ui(instrumentation) { check(adapter.resumeWatchFromOwner()) }
                    auditedRead("Resume after $event")
                }
                assertShortFloatOptionsStart(instrumentation, activity, adapter, controller, fixture, gateway, live, audits)

                // Copy is the other way to share the same fixture line. End the short-window
                // session and use a fresh owner Start, never a replacement lease inside a check.
                ui(instrumentation) {
                    fixture.end()
                    check(gateway.recipient == null && !fixture.ownsSession(gateway.permit.session()))
                    check(adapter.show(Mode.FLOAT, Size.MEDIUM))
                }
                val copyPanel = openWatchOnlyPanel(instrumentation, activity, adapter, controller, tab, "floatCompanion",
                    "The Watch page did not return to the restored viewport for Copy")
                val copyWindow = startWatch(copyPanel)
                copying = true
                assertCopy(instrumentation, activity, adapter, gateway, clipboard, copyWindow)
            } finally {
                try {
                    ui(instrumentation) {
                        try {
                            fixture.close()
                        } finally {
                            adapter.javaClass.getDeclaredField("watch").apply { isAccessible = true }.set(adapter, savedWatch)
                        }
                    }
                } finally {
                    try {
                        if (copying) ui(instrumentation) {
                            if (previousClip != null) clipboard.setPrimaryClip(previousClip)
                            else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) clipboard.clearPrimaryClip()
                        }
                    } finally {
                        gecko(instrumentation) { runtime.webExtensionController.uninstall(extension) }
                    }
                }
            }
        }
    }

    // Exercise the framework's first secure secondary window before admitting Watch. There
    // is no request, Allow control or lease here. The later Ask tap pins its own document.
    private fun checkSecondaryWindow(instrumentation: Instrumentation,
        activity: MiniBrowserHostInstrumentation.FixtureActivity, fixture: MiniWatchConnection,
        gateway: FixtureGateway, live: AtomicReference<WatchSession>) {
        fun unstarted() {
            check(live.get() == null && gateway.recipient == null && gateway.approvals == 0 &&
                !fixture.ownsSession(gateway.permit.session()) && field(fixture, "review") == null)
        }
        val dialog = ui(instrumentation) {
            unstarted()
            AlertDialog.Builder(activity).setMessage(R.string.mini_watch_ready)
                .setNegativeButton(android.R.string.cancel, null).create().apply {
                    checkNotNull(window).addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
        }
        try {
            ui(instrumentation) { dialog.show() }
            var measured = false
            await(instrumentation, "The secure secondary window did not settle and return focus before Watch") {
                unstarted()
                val safety = field(activity.layer, "safety") as WorkspaceBrowserSafety
                if (!activity.resumed || activity.isFinishing || activity.isDestroyed || !safety.ready()) return@await false
                if (!measured && dialogTarget(dialog, AlertDialog.BUTTON_NEGATIVE) != null) {
                    measured = true
                    dialog.dismiss()
                }
                measured && !dialog.isShowing && !dialog.window!!.decorView.isAttachedToWindow && activity.hasWindowFocus()
            }
        } finally {
            ui(instrumentation) { dialog.dismiss() }
        }
    }

    private data class DialogTarget(val button: Button, val hit: Rect, val decor: Rect, val frame: Rect)

    // A dismissed View can retain its local bounds but return the screen origin. Only use
    // geometry collected in the same UI turn as the secure dialog and focus checks.
    private fun dialogTarget(dialog: AlertDialog, which: Int, onMiss: ((String) -> Unit)? = null): DialogTarget? {
        fun miss(reason: String): Nothing? {
            onMiss?.invoke(reason)
            return null
        }
        val window = dialog.window ?: return miss("window")
        val decor = window.decorView
        val button = dialog.getButton(which) ?: return miss("button")
        when {
            !dialog.isShowing -> return miss("notShowing")
            window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == 0 -> return miss("notSecure")
            !decor.isAttachedToWindow -> return miss("decorDetached")
            button.rootView !== decor -> return miss("wrongRoot")
            !button.isAttachedToWindow -> return miss("buttonDetached")
            !button.hasWindowFocus() -> return miss("focus")
            !button.isShown -> return miss("hidden")
            !button.isEnabled -> return miss("disabled")
            !button.isClickable -> return miss("notClickable")
            !button.hasOnClickListeners() -> return miss("noListener")
            button.width <= 0 || button.height <= 0 -> return miss("size")
            generateSequence<View>(button) { it.parent as? View }.any { !it.isLaidOut || it.isLayoutRequested } ->
                return miss("layout")
        }
        val bounds = screenBounds(decor)
        val frame = Rect().also(button::getWindowVisibleDisplayFrame)
        if (Build.VERSION.SDK_INT >= 30) {
            val insets = decor.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars() or
                WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()) ?: return miss("insets")
            bounds.inset(insets.left, insets.top, insets.right, insets.bottom)
        }
        val hit = Rect()
        if (!button.getLocalVisibleRect(hit) || hit.isEmpty) return miss("localRect")
        val location = IntArray(2).also(button::getLocationOnScreen)
        hit.offset(location[0], location[1])
        if (!bounds.contains(hit)) return miss("outsideDecor")
        if (!frame.contains(hit)) return miss("outsideFrame")
        return DialogTarget(button, hit, bounds, frame)
    }

    // Capture only the first miss while the original review exists. Later dismissal
    // loses these bounds. This snapshot never participates in hit testing.
    private fun reviewGeometry(dialog: AlertDialog, button: Button?): String = try {
        val decor = dialog.window?.decorView
        val frame = decor?.let { Rect().also(it::getWindowVisibleDisplayFrame) }
        val insets = if (Build.VERSION.SDK_INT >= 30) decor?.rootWindowInsets?.getInsets(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()) else null
        "decor=${decor?.let(::screenBounds)} button=${button?.let(::screenBounds)} frame=$frame insets=$insets"
    } catch (_: RuntimeException) {
        "geometry=unavailable"
    }

    private class WatchPanel(val view: View, val document: Long)

    private fun openWatchOnlyPanel(instrumentation: Instrumentation, activity: MiniBrowserHostInstrumentation.FixtureActivity,
                                   adapter: MiniBrowserKit, controller: Any, tab: String, slot: String, failure: String): WatchPanel {
        val kit = adapter.view()
        val card = ui(instrumentation) { MiniKitInstrumentation.CardReadiness(activity, kit, watchAsk = true) }
        var state = ""
        // The title can change while the dock is still resizing.
        // Use the existing paint/visibility wait for the real Ask button on this same tab.
        fun sample(preDraw: Boolean): MiniKitInstrumentation.CardTarget? {
            val current = B39.call(controller, "getSelectedTab")
            val selected = current != null && B39.call(current, "getId") == tab
            val page = PersonalBrowserSession.registry(activity).knownPage(tab)
            val painted = page?.title == "Watch fixture passed" && !page.loading
            val ready = selected && painted && visible(activity, controller) && adapter.watchPageVisible()
            val sample = card.sample(field(kit, "askButton") as View, ready, forTap = true, preDraw = preDraw)
            state = "selected=$selected painted=$painted ${card.detail}"
            return sample
        }
        // Kit publishes page visibility during pre-draw. Observe those existing traversals
        // as well as the 50 ms polls, without requesting a frame or posting per draw.
        var drawFailure: Throwable? = null
        val draw = ViewTreeObserver.OnPreDrawListener {
            if (drawFailure == null) drawFailure = runCatching { sample(preDraw = true) }.exceptionOrNull()
            true
        }
        var observer: ViewTreeObserver? = null
        fun detach() {
            val tree = observer ?: return
            (if (tree.isAlive) tree else kit.viewTreeObserver).removeOnPreDrawListener(draw)
            observer = null
        }
        val deadline = SystemClock.elapsedRealtime() + 10_000
        val target = try {
            awaitValue(instrumentation, failure, {
                ui(instrumentation) {
                    detach()
                    drawFailure?.let { throw it }
                    "$state ${card.history()}"
                }
            }) {
                drawFailure?.let { throw it }
                if (observer == null && kit.isAttachedToWindow) {
                    observer = kit.viewTreeObserver.also { it.addOnPreDrawListener(draw) }
                }
                sample(preDraw = false)?.also { detach() }
            }
        } finally {
            if (observer != null) ui(instrumentation) { detach() }
        }
        // Observe the actual effect of this one physical tap without waiting for unrelated
        // Gecko and WebView work to drain. Do not reopen a dismissed Companion.
        tap(instrumentation, target.hit, waitForIdle = false) {
            check(SystemClock.elapsedRealtime() < deadline && card.tapFresh()) {
                "$failure before DOWN ($state ${card.history()})"
            }
        }
        var sawPanel = false
        return awaitValue(instrumentation, "The Watch strip did not mount in $slot", { state }) {
            val panel = field(kit, "companionView") as? View
            sawPanel = sawPanel || panel != null
            val mounted = panel != null && panel.parent === field(kit, slot)
            val sameDocument = card.sameDocument(target.document)
            val ready = card.workspaceReady()
            state = "sawPanel=$sawPanel mounted=$mounted shown=${panel?.isShown == true} height=${panel?.height} " +
                "ownerFocus=${activity.hasWindowFocus()} sameDocument=$sameDocument ready=$ready"
            if (!sameDocument || !ready || panel == null || !panel.isShown || panel.height == 0 || !mounted) {
                return@awaitValue null
            }
            val controls = panel.visibleCompanionControls()
            check(controls.map { (it as? Button)?.text?.toString() } == listOf(activity.getString(R.string.mini_watch_start), "×")) {
                "The Companion offered controls beyond Watch and Close without a transport"
            }
            WatchPanel(panel, target.document)
        }
    }

    private fun View.visibleCompanionControls(): List<View> = when {
        !isShown -> emptyList()
        this is Button || this is EditText -> listOf(this)
        this is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).visibleCompanionControls() }
        else -> emptyList()
    }

    private fun assertShortFloatOptionsStart(instrumentation: Instrumentation,
        activity: MiniBrowserHostInstrumentation.FixtureActivity, adapter: MiniBrowserKit, controller: Any,
        fixture: MiniWatchConnection, gateway: FixtureGateway, live: AtomicReference<WatchSession>, audits: MutableList<Int>) {
        val workspace = ui(instrumentation) { activity.web.parent as MiniBrowserWorkspace }
        val savedHeight = ui(instrumentation) { workspace.layoutParams.height }
        val previous = live.get()
        val density = activity.resources.displayMetrics.density
        try {
            val shortHeight = ui(instrumentation) {
                fixture.end()
                // Exercise a short native viewport without rotating the test Activity or replacing its session.
                val requested = minOf(workspace.height, (385 * density).roundToInt())
                workspace.layoutParams = workspace.layoutParams.apply { height = requested }
                check(adapter.show(Mode.FLOAT, Size.LARGE))
                requested
            }
            val document = awaitValue(instrumentation, "The short Floating Large page did not settle") {
                val safety = field(activity.layer, "safety") as WorkspaceBrowserSafety
                val kit = adapter.view()
                val panel = field(kit, "card") as View
                val anchor = workspace.options()
                // Visibility can precede the traversal requested by the height and size changes.
                if (workspace.height != shortHeight || !currentCapture(activity) || listOf(workspace, kit, panel, anchor).any {
                        !it.isLaidOut || it.isLayoutRequested
                    } || !visible(activity, controller) || !safety.ready() || fixture.ownsSession(gateway.permit.session()) ||
                    B39.call(checkNotNull(B39.call(controller, "getSnapshot")), "getWatchAttached") != false) {
                    return@awaitValue null
                }
                val viewport = screenBounds(kit)
                val card = screenBounds(panel)
                val bounds = screenBounds(anchor)
                val space = (48 * density).roundToInt() + (4 * density).roundToInt()
                check(card.top - viewport.top < space && viewport.bottom - card.bottom < space) {
                    "The fixture did not constrain the above-card and below-card Options placements"
                }
                check(anchor.isShown && bounds.width() >= (48 * density).roundToInt() &&
                    bounds.height() >= (48 * density).roundToInt() && viewport.contains(bounds)) {
                    "Options has no usable touch target in the short Floating Large viewport"
                }
                safety.documentEpoch()
            }
            val before = ui(instrumentation) { audits.size }
            tapOwnerOptions(instrumentation, activity, adapter, controller, R.string.mini_host_start_watch, document,
                observeStart = true)
            var started: WatchSession? = null
            var owner: WatchWindow? = null
            // Start can attach a Watch session before its content port connects. Bind the first
            // session and lease, then issue the single read on the same UI turn as readiness.
            val read = awaitValue(instrumentation, "The short-window Options Watch tap did not yield a readable session") {
                val current = live.get() ?: return@awaitValue null
                if (started == null && current !== previous) started = current
                if (started == null) return@awaitValue null
                check(current === started) { "The short-window Watch session was replaced before its read" }
                if (owner == null && gateway.recipient != null && fixture.ownsSession(gateway.permit.session())) {
                    owner = WatchWindow(activity, adapter, fixture, gateway, document)
                }
                if (owner?.ownerReady() == true && current.hasDocument) B39.readWatch(current) else null
            }.get(5, TimeUnit.SECONDS).getJSONArray("items")
            val names = (0 until read.length()).map { read.getJSONObject(it).optString("name") }
            check(names.containsAll(listOf("Fixture heading", "Fixture link")))
            ui(instrumentation) { check(audits.size > before && audits.last() == 2) }
        } finally {
            ui(instrumentation) { workspace.layoutParams = workspace.layoutParams.apply { height = savedHeight } }
        }
    }

    // The notice route can outlive the active lease. Observe both without resuming Watch.
    private class WatchWindow(private val activity: MiniBrowserHostInstrumentation.FixtureActivity,
                              private val adapter: MiniBrowserKit, private val fixture: MiniWatchConnection,
                              private val gateway: FixtureGateway, private val document: Long) {
        private val safety = field(activity.layer, "safety") as WorkspaceBrowserSafety
        private val card = MiniKitInstrumentation.CardReadiness(activity, adapter.view())
        private val notice = MiniKitInstrumentation.WorkspaceReply<AccessRequest>(activity, document)
        private val approval = MiniKitInstrumentation.WorkspaceReply<DialogTarget>(activity, document)
        private val history = MiniKitInstrumentation.WorkspaceHistory(activity, document)
        private val lease = checkNotNull(gateway.recipient)
        private fun sameDocument() = safety.documentEpoch() == document
        private fun attached() = field(fixture, "attachment") === gateway.attach
        private fun paused() = field(fixture, "serverPaused") == true
        fun live() = sameDocument() && safety.ready() && activity.resumed && !activity.isFinishing &&
            !activity.isDestroyed && gateway.recipient === lease && fixture.ownsSession(gateway.permit.session()) &&
            !paused() && attached() && Instant.now().isBefore(gateway.attach.expires())
        fun ownerReady() = live() && activity.hasWindowFocus() && adapter.watchPageVisible()
        fun noticeReady(request: AccessRequest) = notice.observed(request.takeIf { ownerReady() })
        fun approvalReady(target: DialogTarget?) = approval.observed(target?.takeIf { live() })
        // An absent button also resets the stability sample.
        fun shareTarget(button: Button?, diagnostics: MiniKitInstrumentation.CardAdvances?) =
            card.sample(button ?: adapter.view(), button != null && ownerReady(), forTap = true, diagnostics = diagnostics)
                ?.takeIf { it.document == document }?.hit
        fun shareDetail() = card.detail
        fun shareHistory() = card.history()

        fun state(stage: String) = "sameDocument=${sameDocument()} ready=${safety.ready()} resumed=${activity.resumed} " +
            "ownerFocus=${activity.hasWindowFocus()} page=${adapter.watchPageVisible()} lease=${gateway.recipient === lease} " +
            "paused=${paused()} attached=${attached()} route=${fixture.ownsSession(gateway.permit.session())} " +
            history.sample(stage, gateway.recipient === lease, attached(), paused())
    }

    // A synchronous platform clipboard read must not occupy the main thread while the
    // workspace is answering safety checks. Reject even a matching reply past the deadline.
    private fun copied(clipboard: ClipboardManager, expected: String): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val matches = clipboard.primaryClip?.getItemAt(0)?.text == expected
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            if (matches) return true
            SystemClock.sleep(minOf(50L, remaining))
        }
        return false
    }

    private fun assertCopy(instrumentation: Instrumentation, activity: MiniBrowserHostInstrumentation.FixtureActivity,
                           adapter: MiniBrowserKit, gateway: FixtureGateway, clipboard: ClipboardManager, window: WatchWindow) {
        val root = adapter.view()
        val label = activity.getString(R.string.mini_watch_resume)
        val (button, hit) = shareTarget(instrumentation, root, activity.getString(R.string.mini_watch_copy), window, "copy")
        // DOWN pauses page commands and exposes Resume. Only count a current layout after
        // the matching physical UP was handled. Clipboard IPC can finish much later.
        val host = activity.window
        val original = ui(instrumentation) { checkNotNull(host.callback) }
        var down: Long? = null
        var released = false
        var observed = false
        fun sample() {
            if (released && !observed && root.isLaidOut && !root.isLayoutRequested) {
                observed = root.hasWatchTouchTarget(label) && window.ownerReady()
            }
        }
        val draw = ViewTreeObserver.OnPreDrawListener { sample(); true }
        val callback = object : Window.Callback by original {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                val handled = original.dispatchTouchEvent(event)
                if (handled && hit.contains(event.rawX.toInt(), event.rawY.toInt())) {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> down = event.downTime
                        MotionEvent.ACTION_UP -> if (down == event.downTime) {
                            released = true
                            sample()
                        }
                    }
                }
                return handled
            }
        }
        var state = ""
        try {
            ui(instrumentation) {
                check(!root.hasWatchTouchTarget(label) && window.ownerReady())
                root.viewTreeObserver.addOnPreDrawListener(draw)
                host.callback = callback
            }
            tapShare(instrumentation, button, hit)
            awaitValue(instrumentation, "Resume lost its full touch target after Copy", { state }) {
                sample()
                state = "${window.state("resume")} released=$released full=${root.hasWatchTouchTarget(label)}"
                Unit.takeIf { observed }
            }
        } finally {
            ui(instrumentation) {
                host.callback = original
                root.viewTreeObserver.removeOnPreDrawListener(draw)
            }
        }
        check(copied(clipboard, gateway.attach.line())) { "Copy lost its attachment when the down event paused Watch" }
    }

    private fun assertOpen(instrumentation: Instrumentation, activity: MiniBrowserHostInstrumentation.FixtureActivity,
                           adapter: MiniBrowserKit, gateway: FixtureGateway, window: WatchWindow) {
        var state = ""
        val target = AtomicReference<Intent>()
        // A synthetic ActivityResult pauses and resumes the host even for startActivity.
        // Observe the real chooser first, then block its launch without delivering a result.
        val observer = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CHOOSER) return null
                @Suppress("DEPRECATION")
                target.set(intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
                return null
            }
        }
        val blocker = Instrumentation.ActivityMonitor(IntentFilter(Intent.ACTION_CHOOSER), null, true)
        instrumentation.addMonitor(observer)
        try {
            instrumentation.addMonitor(blocker)
            val (button, hit) = shareTarget(instrumentation, adapter.view(),
                activity.getString(R.string.mini_watch_open_claude), window, "open", MiniKitInstrumentation.CardAdvances())
            tapShare(instrumentation, button, hit)
            val opened = awaitValue(instrumentation, "The Watch attach button did not reach the chooser", { state }) {
                state = "${window.state("chooser")} chooser=${target.get() != null} blocked=${blocker.hits}"
                target.get()?.takeIf { window.ownerReady() }
            }
            check(blocker.hits == 1) { "Expected exactly one blocked Watch chooser, got ${blocker.hits}" }
            check(opened.action == Intent.ACTION_VIEW &&
                opened.dataString == gateway.attach.claudeLink().toASCIIString()) {
                "The Watch button did not pass the current attach instruction to Claude"
            }
        } finally {
            instrumentation.removeMonitor(blocker)
            instrumentation.removeMonitor(observer)
        }
    }

    // Delivery clears pending before the system displays the rejection. Observe this
    // toast's own lifetime on the main thread without draining unrelated UI work.
    private class RejectionReport(private val start: Long) {
        private var count = 0
        private var shownMs: Long? = null
        private var hiddenMs: Long? = null
        val complete get() = count == 1 && shownMs != null && hiddenMs != null

        fun observe(toast: Toast) {
            count++
            if (count != 1) return
            fun shown() { shownMs = SystemClock.elapsedRealtime() - start }
            fun hidden() {
                if (shownMs != null) hiddenMs = SystemClock.elapsedRealtime() - start
            }
            if (Build.VERSION.SDK_INT >= 30) {
                toast.addCallback(object : Toast.Callback() {
                    override fun onToastShown() = shown()
                    override fun onToastHidden() {
                        toast.removeCallback(this)
                        hidden()
                    }
                })
            } else {
                @Suppress("DEPRECATION")
                val view = toast.view ?: return
                view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = shown()
                    override fun onViewDetachedFromWindow(v: View) {
                        v.removeOnAttachStateChangeListener(this)
                        hidden()
                    }
                })
            }
        }

        override fun toString() = "count=$count shownMs=$shownMs hiddenMs=$hiddenMs"
    }

    private fun assertNotificationAndApproval(instrumentation: Instrumentation, activity: MiniBrowserHostInstrumentation.FixtureActivity,
                                              adapter: MiniBrowserKit, gateway: FixtureGateway, fixture: MiniWatchConnection,
                                              window: WatchWindow) {
        fun route(id: UUID) = MiniWatchNotice.intent(activity, activity.javaClass, id).apply {
            if (Build.VERSION.SDK_INT >= 29) setIdentifier(null)
        }
        val first = UUID.randomUUID()
        val firstRoute = route(first)
        val secondRoute = route(UUID.randomUUID())
        val genericWake = Intent(activity, activity.javaClass).setAction(Intent.ACTION_MAIN)
        check(firstRoute.filterEquals(route(first)))
        check(!firstRoute.filterEquals(secondRoute) && !firstRoute.filterEquals(genericWake) && !secondRoute.filterEquals(genericWake))
        fun deliver(request: AccessRequest) {
            val notification = MiniWatchNotice.intent(activity, activity.javaClass, request.id())
            check(notification.data == null && notification.extras?.size() == 1)
            val id = checkNotNull(MiniWatchNotice.takeRequest(notification))
            check(MiniWatchNotice.takeRequest(notification) == null)
            activity.layer.requestWatchAttachment(id)
        }
        val unrelated = gateway.pending(session = UUID.randomUUID())
        val stale = gateway.pending(current = false)
        val start = SystemClock.elapsedRealtime()
        val reports = mutableListOf<String>()
        for (rejected in listOf(unrelated, stale)) {
            val report = RejectionReport(start)
            val kind = if (rejected === unrelated) "unrelated" else "stale"
            var routed = false
            var observation = ""
            awaitValue(instrumentation, "The $kind Watch notice did not settle", { observation }) {
                if (!routed && window.noticeReady(rejected)) {
                    routed = true
                    gateway.rejectionReports[rejected.id()] = report
                    deliver(rejected)
                }
                val read = gateway.lastRead == rejected.id()
                val cleared = field(checkNotNull(field(fixture, "delivery")), "pending") == null
                check(field(fixture, "review") == null && field(fixture, "reviewed") == null && gateway.approvals == 0)
                observation = "routed=$routed read=$read cleared=$cleared $report ${window.state("reject")}"
                Unit.takeIf { routed && read && cleared && report.complete && window.ownerReady() }
            }
            reports += "$kind $report"
        }
        val matching = gateway.pending()
        var routedMs: Long? = null
        var reviewMs: Long? = null
        var measuredMs: Long? = null
        var settledMs: Long? = null
        var firstMiss: String? = null
        var delivered = false
        var presented: AlertDialog? = null
        var original: PendingRequest? = null
        var state = ""
        fun detail() = "routedMs=$routedMs reviewMs=$reviewMs measuredMs=$measuredMs settledMs=$settledMs " +
            "firstMiss=$firstMiss $state rejections=$reports"
        val allow = awaitValue(instrumentation, "The matching Watch notice did not open the approval dialog", ::detail) {
            // Route once from the focused page. The secure review window then owns focus.
            if (!delivered && window.noticeReady(matching)) {
                delivered = true
                routedMs = SystemClock.elapsedRealtime() - start
                deliver(matching)
            }
            val dialog = field(fixture, "review") as? AlertDialog
            val reviewed = field(fixture, "reviewed") as? PendingRequest
            if (delivered && dialog != null && presented == null) {
                presented = dialog
                original = reviewed
                reviewMs = SystemClock.elapsedRealtime() - start
            }
            val current = reviewed != null && reviewed === original && reviewed.access == matching && reviewed.current()
            val button = dialog?.getButton(AlertDialog.BUTTON_POSITIVE)
            val secure = dialog?.window?.attributes?.flags?.let { it and WindowManager.LayoutParams.FLAG_SECURE != 0 } == true
            check(gateway.approvals == 0)
            var miss: String? = null
            val target = if (delivered && current && dialog != null && dialog === presented && fixture.visibleAndUnlocked())
                dialogTarget(dialog, AlertDialog.BUTTON_POSITIVE) { miss = it } else null
            val settled = window.approvalReady(target)
            if (target != null && measuredMs == null) measuredMs = SystemClock.elapsedRealtime() - start
            if (settled && settledMs == null) settledMs = SystemClock.elapsedRealtime() - start
            if (target == null && firstMiss == null && dialog != null && dialog === presented) {
                val reason = miss ?: if (current) "ownerUnavailable" else "requestChanged"
                firstMiss = "$reason atMs=${SystemClock.elapsedRealtime() - start} ${reviewGeometry(dialog, button)}"
            }
            state = "${window.state("notice")} delivered=$delivered current=$current dialog=${dialog?.isShowing == true} " +
                "secure=$secure focus=${button?.hasWindowFocus() == true} attachedButton=${button?.isAttachedToWindow == true} " +
                "measured=${target != null} settled=$settled"
            target?.hit?.takeIf { settled }
        }
        // Send one UID-targeted gesture to the measured screen rectangle. Observe the grant
        // immediately, without another UI lookup or draining unrelated work first.
        tap(instrumentation, allow, waitForIdle = false)
        awaitValue(instrumentation, "The owner's Allow tap did not approve the matching Core request", ::detail) {
            val focused = activity.hasWindowFocus()
            val ready = window.ownerReady()
            state = "${window.state("approval")} approvals=${gateway.approvals} ownerReady=$ready " +
                "originalDialog=${field(fixture, "review") === presented} showing=${presented?.isShowing == true}"
            Unit.takeIf { gateway.approvals == 1 && focused && ready }
        }
        check(gateway.submit(Kind.ATTACH, JSONObject().put("attach_ref", gateway.attach.reference())).get(3, TimeUnit.SECONDS).status() == "done")
        ui(instrumentation) {
            check(adapter.view().findButtons(activity.getString(R.string.mini_watch_copy)).none { it.isShown })
        }
    }

    private fun expectRefusalSoon(read: () -> CommandGateway.Outcome, event: String, started: Long = SystemClock.elapsedRealtime()) {
        val outcome = read()
        check(outcome.status() == "refused" && outcome.payload().optString("code") == "owner_required" &&
            SystemClock.elapsedRealtime() - started < 1_000) { "Watch did not refuse within one second after $event: $outcome" }
    }

    /** Instrumentation thread only, from the Resume row tap until its audited read returns. */
    private class OptionsResume : MiniKitInstrumentation.OptionsCounts(61) {
        private var noRecipient = 0
        private var submitted = 0
        private var transitions = 0
        private var firstSubmission = 0
        private var ownerRequired = 0
        private var offline = 0
        private var missingHeading = 0
        private var other = 0
        private var previous = false

        fun branch(present: Boolean) {
            if ((noRecipient != 0 || submitted != 0) && previous != present) transitions = increment(transitions)
            previous = present
            if (present) {
                if (submitted == 0) firstSubmission = increment(noRecipient)
                submitted = increment(submitted)
            } else noRecipient = increment(noRecipient)
        }

        fun result(last: String) {
            when (last) {
                "owner_required" -> ownerRequired = increment(ownerRequired)
                "offline" -> offline = increment(offline)
                "missing heading" -> missingHeading = increment(missingHeading)
                else -> other = increment(other)
            }
        }

        // Derive post-submission owner_required offline only after validating both totals.
        override fun suffix() = " optResume1=$overflow,$noRecipient,$submitted,$transitions,$firstSubmission," +
            "$ownerRequired,$offline,$missingHeading,$other"
    }

    private fun awaitRead(instrumentation: Instrumentation, read: () -> CommandGateway.Outcome,
                          audits: MutableList<Int>, stage: String, counts: OptionsResume?, detail: () -> String) {
        val before = ui(instrumentation) { audits.size }
        val deadline = SystemClock.elapsedRealtime() + 10_000
        var attempts = 0
        var last: String
        do {
            attempts++
            val result = read()
            if (result.status() == "done" && result.payload().getJSONObject("document").optString("summary").contains("Fixture heading")) {
                check(result.payload().getJSONObject("document").optString("summary").contains("Fixture link"))
                ui(instrumentation) { check(audits.size > before && audits.last() == 2) }
                return
            }
            last = when (result.payload().optString("code")) {
                "owner_required" -> "owner_required"
                "offline" -> "offline"
                else -> if (result.status() == "done") "missing heading" else "other refusal"
            }
            counts?.result(last)
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        val state = ui(instrumentation) { "audits=${audits.size - before} ${detail()}" }
        val original = "Watch $stage did not return the two audited loopback results (attempts=$attempts last=$last $state)"
        error(counts?.timeout(original) ?: original)
    }

    private class FixtureGateway : MiniWatchConnection.WatchGateway {
        private val device = UUID.randomUUID()
        private val client = UUID.randomUUID()
        private val grant = UUID.randomUUID()
        val permit = CommandGateway.Permit(CommandGateway.Mode.WATCH, UUID.randomUUID(), null, null, 1, Instant.now().plusSeconds(720))
        val attach = Attach(UUID.randomUUID().toString(), UUID.randomUUID().toString(), Instant.now().plusSeconds(260))
        private val pending = mutableMapOf<UUID, PendingRequest>()
        @Volatile var recipient: CommandGateway.Recipient? = null
            private set
        @Volatile var approvals = 0
            private set
        var stops = 0
            private set
        private var attempt = 0
        var nextInstall: CompletableFuture<Unit>? = null
        lateinit var mount: (() -> Boolean) -> Unit

        fun pending(session: UUID = permit.session(), current: Boolean = true): AccessRequest {
            val request = AccessRequest(UUID.randomUUID(), client, "Fixture chat", CommandGateway.Mode.WATCH, "attach",
                session, emptyList(), "Read these fixture results", 5, Instant.now().plusSeconds(60))
            pending[request.id()] = PendingRequest(request) { current }
            return request
        }

        override fun hasStartPage() = true
        var lastRead: UUID? = null
            private set
        val rejectionReports = mutableMapOf<UUID, RejectionReport>()
        fun observeReport(message: Int, toast: Toast) {
            if (message != R.string.mini_watch_request_unavailable) return
            val id = lastRead ?: return
            rejectionReports[id]?.observe(toast)
        }

        override fun pendingRequest(id: UUID): CompletableFuture<PendingRequest?> {
            lastRead = id
            return CompletableFuture.completedFuture(pending[id])
        }
        override fun start(setup: Setup) = window()
        @Volatile var lastResume = 0L
            private set
        override fun resume(paused: Started): CompletableFuture<Started> {
            lastResume = SystemClock.elapsedRealtime()
            return window()
        }
        private fun window(): CompletableFuture<Started> {
            val request = ++attempt
            val install = nextInstall ?: CompletableFuture.completedFuture(Unit)
            nextInstall = null
            return install.thenApply {
                mount { request == attempt }
                Started(permit, attach)
            }
        }
        override fun approveAttach(session: UUID, reference: String, request: UUID, client: UUID): CompletableFuture<UUID> {
            val matching = checkNotNull(pending[request])
            check(matching.current() && matching.access.session() == session && session == permit.session() &&
                matching.access.client() == client && reference == attach.reference())
            approvals++
            return CompletableFuture.completedFuture(grant)
        }
        @Volatile var lastConnect = 0L
            private set
        override fun connect(permit: CommandGateway.Permit, kit: CommandGateway.Recipient): CommandGateway.Lease {
            lastConnect = SystemClock.elapsedRealtime()
            recipient = kit
            return object : CommandGateway.Lease {
                override fun pause() = close()
                override fun close() { if (recipient === kit) recipient = null }
            }
        }
        override fun pause(session: UUID, reason: BrowserSessionHost.Pause) = Unit
        override fun stop() {
            attempt++
            stops++
            recipient = null
        }
        override fun close() { recipient = null }

        fun submit(kind: Kind, args: JSONObject = JSONObject(),
                   counts: OptionsResume? = null): CompletableFuture<CommandGateway.Outcome> {
            val open = recipient
            if (open == null) {
                counts?.branch(false)
                return CompletableFuture.completedFuture(CommandGateway.Outcome.refused("owner_required"))
            }
            counts?.branch(true)
            val now = Instant.now()
            val expires = now.plusSeconds(5)
            val command = CommandGateway.Queued(UUID.randomUUID(), UUID.randomUUID(), device, UUID.randomUUID(),
                permit.session(), grant, permit.epoch(), 1, 1, kind, now, expires, "watch-fixture")
            val claim = CommandGateway.Claimed(command.id(), device, command.session(), 1, kind, now, expires, command.nonce(), args)
            return open.run(CommandGateway.Work(command, claim, permit) { recipient === open })
        }
    }

    private const val WATCH = "org.lemma.browser.agent.watch."
    private const val FIXTURE_ORIGIN = "https://watch.fixture.invalid"

    private fun installLoopbackWatch(runtime: GeckoRuntime): GeckoResult<WebExtension> {
        val type = Class.forName(WATCH + "WatchSession")
        val companion = type.getField("Companion").get(null)
        val install = companion.javaClass.methods.single { it.name.startsWith("install$") && it.parameterCount == 4 }
        val site = Class.forName(WATCH + "ResultsSite")
        val field = Class.forName(WATCH + "FilterField")
        val effect = Class.forName(WATCH + "FilterEffect")
        val factory = Class.forName(WATCH + "SavedWatchFilter").getConstructor(site, field, String::class.java, effect)
        fun constant(enum: Class<*>, name: String) = enum.enumConstants.single { (it as Enum<*>).name == name }
        fun filter(text: String, action: String) = factory.newInstance(constant(site, "AMAZON"), constant(field, "TITLE"), text, constant(effect, action))
        @Suppress("UNCHECKED_CAST")
        return install.invoke(companion, runtime, listOf(filter("Saved fixture exclusion", "HIDE"), filter("Fixture link", "DIM")),
            "resource://android/assets/lemma-view-fixture/", NetworkAudit {}) as GeckoResult<WebExtension>
    }

    /** Exact BF4 fixture scope: the only HTTP document admitted is the disposable localhost fixture. */
    private fun attachLoopbackWatch(controller: Any, mini: View, binding: MiniWatchConnection.Binding, page: URI,
                                    owner: () -> Boolean): WatchSession {
        val bindingType = Class.forName("org.lemma.browser.shell.mini.MiniWatchBinding")
        val gecko = B39.call(mini, "getGeckoView") as GeckoView
        val attach = controller.javaClass.methods.single { it.name.startsWith("attachWatch$") && it.parameterCount == 1 }
        var session: WatchSession? = null
        val make: (() -> Boolean) -> Any = { available ->
            val actualOwner = { owner() && available() }
            val origin: (URI) -> Origin? = { address -> Origin.parse(FIXTURE_ORIGIN).takeIf { address == page } }
            // The Kit's internal constructor lets the device fixture admit only its exact loopback address.
            val watch = WatchSession::class.java.getConstructor(
                GeckoView::class.java, WebExtension::class.java, Function0::class.java, WatchAudit::class.java,
                WatchPolicy::class.java, Function1::class.java, android.view.Window::class.java, View::class.java,
                Function0::class.java, LiveWatchInput::class.java,
            ).newInstance(gecko, binding.extension, actualOwner, binding.audit, binding.policy, origin, null, null, { false }, null)
            session = watch
            proxy(bindingType) { method, _ -> B39.call(watch, method.name) }
        }
        attach.invoke(controller, make)
        return checkNotNull(session)
    }

    private fun proxy(type: Class<*>, run: (Method, Array<out Any>) -> Any?) = Proxy.newProxyInstance(
        type.classLoader, arrayOf(type),
    ) { _, method, args -> run(method, args ?: emptyArray()) }

    private class Loopback(private val content: ByteArray) : Closeable {
        private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val address = URI("http://127.0.0.1:${server.localPort}/bf4-watch.html")
        init {
            thread(name = "a24-watch-fixture", isDaemon = true) {
                while (!server.isClosed) runCatching {
                    server.accept().use { socket ->
                        socket.soTimeout = 1_000
                        val reader = socket.getInputStream().bufferedReader()
                        val path = reader.readLine()?.split(' ')?.getOrNull(1)
                        while (reader.readLine()?.isNotEmpty() == true) Unit
                        val body = if (path == "/bf4-watch.html") content else byteArrayOf()
                        val output = socket.getOutputStream()
                        output.write("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        output.write(body)
                    }
                }
            }
        }
        override fun close() = server.close()
    }

    private fun visible(activity: MiniBrowserHostInstrumentation.FixtureActivity, controller: Any) =
        activity.hasWindowFocus() && B39.call(checkNotNull(B39.call(controller, "getSnapshot")), "getPageVisible") == true

    private fun tapButton(instrumentation: Instrumentation, root: View, label: String, waitForIdle: Boolean = true) {
        val button = awaitValue(instrumentation, "The Companion button $label was absent") {
            root.findButtons(label).firstOrNull { it.isShown && it.isEnabled && it.height > 0 }
        }
        tap(instrumentation, button, waitForIdle)
    }

    private fun shareTarget(instrumentation: Instrumentation, root: View, label: String,
                            window: WatchWindow, stage: String,
                            diagnostics: MiniKitInstrumentation.CardAdvances? = null): Pair<Button, Rect> {
        var state = ""
        return awaitValue(instrumentation, "The Companion button $label did not settle", {
            if (diagnostics == null) state
            else "$state ${window.shareHistory()} ${diagnostics.summary()} postCardDocumentRejection=unresolved"
        }) {
            val current = root.findButtons(label).firstOrNull { it.isShown && it.isEnabled && it.height > 0 }
            val hit = window.shareTarget(current, diagnostics)
            state = "button=${current != null} ${window.shareDetail()} ${window.state(stage)}"
            if (current != null && hit != null) current to hit else null
        }
    }

    private fun tapShare(instrumentation: Instrumentation, button: Button, hit: Rect) {
        tap(instrumentation, hit, waitForIdle = false)
        button.post { button.jumpDrawablesToCurrentState() }
    }

    private fun View.hasWatchTouchTarget(label: String): Boolean {
        val minimum = (48 * resources.displayMetrics.density).toInt()
        return findButtons(label).any { button ->
            val hit = Rect()
            button.isShown && button.getLocalVisibleRect(hit) && hit.width() >= minimum && hit.height() >= minimum
        }
    }

    private data class OptionsTarget(val anchor: View, val hit: Rect, val viewport: Rect, val card: Rect,
                                     val capture: Rect, val window: Rect)
    private data class OptionsRow(val windowId: Int, val hit: Rect)

    private fun currentCapture(activity: MiniBrowserHostInstrumentation.FixtureActivity): Boolean {
        val web = activity.web
        val capture = field(web.parent, "capture") as? WorkspaceBrowserSafety.Capture ?: return false
        return MiniOptionsFrame.currentCapture(web.width, web.height, capture.right() - capture.left(),
            capture.bottom() - capture.top())
    }

    // Observe the first real Options interaction. No extra tap, listener replacement or
    // workspace check. The existing gate retains its last deadline even after cancellation.
    private class OptionsTrace(private val activity: MiniBrowserHostInstrumentation.FixtureActivity,
                               private val gateway: FixtureGateway) :
        ViewTreeObserver.OnWindowFocusChangeListener, ViewTreeObserver.OnPreDrawListener {
        private val safety = field(activity.layer, "safety") as WorkspaceBrowserSafety
        private val observer = activity.window.decorView.viewTreeObserver
        private val gate = checkNotNull(field(activity.layer, "ownerAction"))
        private val previousDeadline = field(gate, "deadline") as Long
        private val start = SystemClock.elapsedRealtime()
        val document = safety.documentEpoch()
        var anchorDown = 0L
        var anchorReturned = 0L
        var rowDown = 0L
        var rowReturned = 0L
        private var lost = 0L
        private var restored = 0L
        private var originalAtLoss = false
        private var originalAtReturn = false

        private var accepted = 0L
        private var acceptedReply = 0L
        private var lastSample = 0L
        private var maxGap = 0L
        private var originalPopup: PopupMenu? = null
        private var sawClose = false
        private var lastEpoch = document
        private var lastObscured = false
        private val events = mutableListOf<String>()

        init {
            observer.addOnWindowFocusChangeListener(this)
            observer.addOnPreDrawListener(this)
        }

        fun accepted() {
            accepted = SystemClock.elapsedRealtime()
            acceptedReply = field(safety, "lastReply") as Long
            sample("accepted")
        }

        // Observe only existing traversals, focus changes and test polls. Keep first
        // transitions even if the document recovers before the next instrumentation poll.
        fun sample(where: String) {
            if (accepted == 0L || rowDown != 0L) return
            val now = SystemClock.elapsedRealtime()
            val gap = if (lastSample == 0L) 0L else now - lastSample
            maxGap = maxOf(maxGap, gap)
            lastSample = now
            val popup = field(activity.layer, "options") as? PopupMenu
            val opened = originalPopup == null && popup != null
            if (opened) originalPopup = popup
            val closed = originalPopup != null && popup !== originalPopup && !sawClose
            if (closed) sawClose = true
            val epoch = safety.documentEpoch()
            val obscured = (field(safety, "status") as WorkspaceBrowserSafety.Status).obscured()
            if (events.size < 10 && (where == "accepted" || where == "returned" || opened || closed ||
                    lastEpoch != epoch || lastObscured != obscured)) {
                val age = now - (field(safety, "lastReply") as Long)
                events += "$where+${now - start}/gap=$gap/replyAge=$age/popup=${popup != null}" +
                    "/closed=$closed/epochDelta=${epoch - document}/obscured=$obscured"
            }
            lastEpoch = epoch
            lastObscured = obscured
        }

        override fun onPreDraw(): Boolean {
            sample("draw")
            return true
        }

        override fun onWindowFocusChanged(hasFocus: Boolean) {
            sample("focus")
            if (!hasFocus && lost == 0L) {
                lost = SystemClock.elapsedRealtime()
                originalAtLoss = safety.documentEpoch() == document
            } else if (hasFocus && lost != 0L && restored == 0L) {
                restored = SystemClock.elapsedRealtime()
                originalAtReturn = safety.documentEpoch() == document
            }
        }

        fun close() {
            val tree = if (observer.isAlive) observer else activity.window.decorView.viewTreeObserver
            tree.removeOnPreDrawListener(this)
            tree.removeOnWindowFocusChangeListener(this)
            fun offset(time: Long) = if (time >= start) (time - start).toString() else "absent"
            val deadline = (field(gate, "deadline") as Long).takeIf { it != previousDeadline } ?: 0L
            val age = if (accepted != 0L && anchorDown != 0L) (anchorDown - acceptedReply).toString() else "absent"
            Log.w(BrowserIdle.TAG, "Options observations accepted=${offset(accepted)} downReplyAgeMs=$age " +
                "maxGapMs=$maxGap observedPopup=${originalPopup != null} observedClose=$sawClose events=$events")
            Log.w(BrowserIdle.TAG, "Options Resume offsetsMs anchor=${offset(anchorDown)}/${offset(anchorReturned)} " +
                "lost=${offset(lost)} row=${offset(rowDown)}/${offset(rowReturned)} restored=${offset(restored)} " +
                "deadline=${offset(deadline)} resume=${offset(gateway.lastResume)} connect=${offset(gateway.lastConnect)} " +
                "originalAtLoss=$originalAtLoss originalAtReturn=$originalAtReturn originalNow=${safety.documentEpoch() == document} " +
                "lease=${gateway.recipient != null}")
        }
    }

    private fun tapOwnerOptions(instrumentation: Instrumentation, activity: MiniBrowserHostInstrumentation.FixtureActivity,
                                adapter: MiniBrowserKit, controller: Any, label: Int, original: Long? = null,
                                trace: OptionsTrace? = null, observeStart: Boolean = false) {
        val workspace = ui(instrumentation) { activity.web.parent as MiniBrowserWorkspace }
        val anchor = ui(instrumentation) { workspace.options() }
        val kit = ui(instrumentation) { adapter.view() }
        val panel = ui(instrumentation) { field(kit, "card") as View }
        val safety = ui(instrumentation) { field(activity.layer, "safety") as WorkspaceBrowserSafety }
        val document = original ?: ui(instrumentation) { safety.documentEpoch() }
        val frame = MiniOptionsFrame<OptionsTarget>(document)
        val reply = ui(instrumentation) { MiniKitInstrumentation.WorkspaceReply<OptionsTarget>(activity, document, intervals = 2) }
        val history = ui(instrumentation) { MiniKitInstrumentation.WorkspaceHistory(activity, document) }
        val size = (48 * activity.resources.displayMetrics.density).roundToInt()
        var state = ""
        fun target(): OptionsTarget? {
            if (!anchor.isAttachedToWindow || anchor !== workspace.options() || !anchor.isShown || !anchor.isEnabled ||
                !anchor.isClickable || !anchor.hasOnClickListeners() || !anchor.hasWindowFocus() || !currentCapture(activity) ||
                listOf(workspace, activity.web, kit, panel, anchor, anchor.parent as View).any {
                    !it.isLaidOut || it.isLayoutRequested
                }) return null
            val hit = screenBounds(anchor)
            val viewport = screenBounds(kit)
            val window = Rect().also(anchor::getWindowVisibleDisplayFrame)
            val local = Rect()
            if (!anchor.getLocalVisibleRect(local) || local != Rect(0, 0, anchor.width, anchor.height) ||
                hit.width() < size || hit.height() < size || !viewport.contains(hit) || !window.contains(hit)) return null
            val capture = Rect(field(workspace, "protectedCapture") as Rect)
            val overlay = screenBounds(anchor.parent as View)
            capture.offset(overlay.left, overlay.top)
            if (Rect.intersects(hit, capture)) return null
            return OptionsTarget(anchor, hit, viewport, screenBounds(panel), capture, window)
        }
        // Kit posts a second layout after onSizeChanged. The WebView can also deliver new
        // normalized Capture bounds after that resize. Start observing in the next animation
        // frame. As for the Ask button, require the same drawn target across two healthy
        // reply intervals before the single tap. Repeated reads of one reply never count.
        val draw = ViewTreeObserver.OnDrawListener { frame.onDraw(safety.documentEpoch(), target()) }
        val arm = Runnable {
            workspace.viewTreeObserver.addOnDrawListener(draw)
            workspace.invalidate()
        }
        val hit = try {
            ui(instrumentation) { workspace.postOnAnimation(arm) }
            val counts = if (observeStart) MiniKitInstrumentation.OptionsStart() else null
            awaitValue(instrumentation, "The native Options button was absent", { state }, counts) {
                val eligible = visible(activity, controller) && adapter.watchPageVisible() && safety.ready() &&
                    field(activity.layer, "options") == null
                val epoch = safety.documentEpoch()
                val candidate = if (eligible) target() else null
                val current = frame.current(epoch, candidate)
                if (eligible && current == null) workspace.postInvalidateOnAnimation()
                val settled = reply.observed(current, counts)
                counts?.frame(eligible, candidate != null, current != null)
                state = "eligible=$eligible currentCapture=${currentCapture(activity)} drawn=${current != null} " +
                    "bounds=${screenBounds(anchor)} settled=$settled ${history.sample("options")}"
                current?.hit?.takeIf { settled }?.also { trace?.accepted() }
            }.also {
                tap(instrumentation, it, waitForIdle = false) {
                    trace?.anchorDown = SystemClock.elapsedRealtime()
                }
                trace?.anchorReturned = SystemClock.elapsedRealtime()
            }
        } finally {
            ui(instrumentation) {
                workspace.removeCallbacks(arm)
                workspace.viewTreeObserver.removeOnDrawListener(draw)
                trace?.sample("returned")
            }
        }
        var firstPopup: PopupMenu? = null
        var sawFocusLoss = false
        var sawHidden = false
        awaitValue(instrumentation, "The Options popup did not withdraw B39 page visibility", { state }) {
            val popup = field(activity.layer, "options") as? PopupMenu
            if (firstPopup == null) firstPopup = popup
            trace?.sample("popup")
            val focused = activity.hasWindowFocus()
            val page = B39.call(checkNotNull(B39.call(controller, "getSnapshot")), "getPageVisible")
            sawFocusLoss = sawFocusLoss || !focused
            sawHidden = sawHidden || page == false
            val sameDocument = safety.documentEpoch() == document
            val current = popup != null && popup === firstPopup
            val enabled = popup?.menu?.findItem(label)?.isEnabled == true
            state = "tap=$hit bounds=${screenBounds(anchor)} shown=${anchor.isShown} popup=${popup != null} " +
                "sawPopup=${firstPopup != null} current=$current enabled=$enabled ownerFocus=$focused " +
                "pageVisible=$page sawFocusLoss=$sawFocusLoss sawHidden=$sawHidden sameDocument=$sameDocument " +
                "ready=${safety.ready()} ${history.sample("popup")}"
            Unit.takeIf { current && enabled && sameDocument && safety.ready() && !focused && page == false }
        }
        val text = activity.getString(label)
        val automation = instrumentation.uiAutomation
        // A popup can already have an accessibility node while its row is still moving.
        // Keep the same window and rectangle across two timely replies on the original document.
        val deadline = SystemClock.elapsedRealtime() + 5_000
        val rowReply = ui(instrumentation) { MiniKitInstrumentation.WorkspaceReply<OptionsRow>(activity, document, intervals = 2) }
        while (SystemClock.elapsedRealtime() < deadline) {
            val node = automation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text)
                ?.firstOrNull { it.text?.toString() == text && it.isEnabled && it.isVisibleToUser }
            val bounds = Rect()
            node?.getBoundsInScreen(bounds)
            val row = if (node != null && !bounds.isEmpty) OptionsRow(node.windowId, bounds) else null
            val settled = ui(instrumentation) {
                check(field(activity.layer, "options") === firstPopup && safety.ready() &&
                    safety.documentEpoch() == document && !activity.hasWindowFocus() &&
                    B39.call(checkNotNull(B39.call(controller, "getSnapshot")), "getPageVisible") == false) {
                    "The original Options popup lost its document or focus before the owner action ($state)"
                }
                trace?.sample("row")
                val enabled = firstPopup?.menu?.findItem(label)?.isEnabled == true
                val ready = rowReply.observed(row?.takeIf { enabled })
                state = "row=$row enabled=$enabled settled=$ready ${history.sample("row")}"
                ready
            }
            if (settled && row != null && SystemClock.elapsedRealtime() < deadline) {
                // The caller checks the resulting Watch session and its audited read.
                trace?.rowDown = SystemClock.elapsedRealtime()
                tap(instrumentation, row.hit, waitForIdle = false)
                trace?.rowReturned = SystemClock.elapsedRealtime()
                return
            }
            SystemClock.sleep(50)
        }
        error("The real native Options popup did not settle on $text ($state)")
    }

    private fun View.findButtons(label: String): List<Button> = when {
        this is Button && text.toString() == label -> listOf(this)
        this is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).findButtons(label) }
        else -> emptyList()
    }

    private fun tap(instrumentation: Instrumentation, view: View, waitForIdle: Boolean = true) {
        val rect = ui(instrumentation) {
            Rect().also { area ->
                check(view.getLocalVisibleRect(area) && !area.isEmpty)
                val position = IntArray(2)
                view.getLocationOnScreen(position)
                area.offset(position[0], position[1])
            }
        }
        tap(instrumentation, rect, waitForIdle)
    }

    private fun screenBounds(view: View): Rect {
        val position = IntArray(2)
        view.getLocationOnScreen(position)
        return Rect(position[0], position[1], position[0] + view.width, position[1] + view.height)
    }

    private fun tap(instrumentation: Instrumentation, rect: Rect, waitForIdle: Boolean = true,
                    beforeDown: (() -> Unit)? = null) {
        val started = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(started, SystemClock.uptimeMillis(), action, rect.exactCenterX(), rect.exactCenterY(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try {
                if (action == MotionEvent.ACTION_DOWN) beforeDown?.invoke()
                instrumentation.sendPointerSync(event)
            } finally { event.recycle() }
        }
        if (waitForIdle) BrowserIdle.await(instrumentation, "MiniKit after the Watch gesture")
    }

    private fun field(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name).let {
        it.isAccessible = true
        it.get(target)
    }

    private fun await(instrumentation: Instrumentation, message: String, condition: () -> Boolean) {
        awaitValue(instrumentation, message) { Unit.takeIf { condition() } }
    }

    private fun <T> awaitValue(instrumentation: Instrumentation, message: String,
                               detail: (() -> String)? = null, counts: MiniKitInstrumentation.OptionsStart? = null,
                               ready: () -> T?): T {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            ui(instrumentation, ready)?.let { return it }
            SystemClock.sleep(50)
        }
        val original = if (detail == null) message else "$message (${detail()})"
        error(counts?.timeout(original) ?: original)
    }

    private fun <T> ui(instrumentation: Instrumentation, action: () -> T): T {
        val value = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { value.set(runCatching(action)) }
        return value.get().getOrThrow()
    }

    private fun <T> gecko(instrumentation: Instrumentation, action: () -> GeckoResult<T>): T {
        val result = CompletableFuture<T>()
        ui(instrumentation) { action().accept({ value -> result.complete(value) }, { error -> result.completeExceptionally(requireNotNull(error)) }) }
        return result.get(15, TimeUnit.SECONDS)
    }
}
