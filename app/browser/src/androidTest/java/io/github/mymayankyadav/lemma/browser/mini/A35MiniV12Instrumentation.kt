package io.github.mymayankyadav.lemma.browser.mini

import android.app.Dialog
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import io.github.mymayankyadav.lemma.browser.BrowserEntryInstrumentation
import io.github.mymayankyadav.lemma.browser.BrowserIdle
import io.github.mymayankyadav.lemma.browser.R
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKit.Mode
import org.json.JSONObject
import org.mozilla.geckoview.GeckoView
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Exercises the app host against the real Personal mini kit and a local workspace document. */
object A35MiniV12Instrumentation {
    @JvmStatic fun run(instrumentation: Instrumentation) {
        exercise(instrumentation, startV12 = true)
        exercise(instrumentation, startV12 = false)
    }

    private fun exercise(instrumentation: Instrumentation, startV12: Boolean) {
        val prefs = instrumentation.targetContext.getSharedPreferences(MiniLook.PREFERENCES, Context.MODE_PRIVATE)
        val hadLook = prefs.contains(MiniLook.KEY)
        val oldLook = prefs.getBoolean(MiniLook.KEY, false)
        try {
            ui(instrumentation) { prefs.edit().putBoolean(MiniLook.KEY, startV12).apply() }
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
                Thread({
                    BrowserEntryInstrumentation.serveFixture(server, "<!doctype html><title>A35 page</title><p>Reference page</p>")
                }, "a35-mini-fixture").apply { isDaemon = true; start() }
                val activity = instrumentation.startActivitySync(
                    Intent(instrumentation.targetContext, MiniBrowserHostInstrumentation.FixtureActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ) as MiniBrowserHostInstrumentation.FixtureActivity
                var draws: BrowserIdle.DrawSample? = null
                try {
                    val layer = await(instrumentation, "The mini host did not install") {
                        activity.layer?.takeIf { activity.hasWindowFocus() }
                    }
                    val workspace = ui(instrumentation) { activity.web.parent as MiniBrowserWorkspace }
                    val adapter = ui(instrumentation) { field(layer, "kit") as MiniBrowserKit }
                    val sample = ui(instrumentation) {
                        BrowserIdle.DrawSample(activity, B39.call(adapter.view(), "getGeckoView") as GeckoView,
                            "A35MiniV12 startV12=$startV12")
                    }
                    draws = sample
                    val url = "http://127.0.0.1:${server.localPort}/a35"
                    val tab = ui(instrumentation) {
                        var reply: JSONObject? = null
                        layer.peek(JSONObject().put("url", url)
                            .put("mode", "float"), { reply = it })
                        check(checkNotNull(reply).optBoolean("shown"))
                        checkNotNull(reply).getString("tabId")
                    }
                    val labels = listOf(R.string.mini_host_send_tutor, R.string.mini_host_send_notes,
                        R.string.mini_host_open_adjacent, R.string.mini_host_start_watch)
                        .map(activity::getString)
                    if (!startV12) {
                        liveSwitch(instrumentation, activity, layer, workspace, adapter, tab, url, labels)
                        return@use
                    }
                    await(instrumentation, "The fixture did not become shareable") {
                        val snapshot = field(layer, "snapshot") as? MiniBrowserKit.Snapshot
                        true.takeIf { snapshot?.title() == "A35 page" && !snapshot.loading() &&
                            layer.menuRows(tab).map { it.label().toString() } == labels }
                    }
                    assertMode(instrumentation, layer, workspace, Mode.FLOAT, View.GONE)

                    ui(instrumentation) { prefs.edit().putBoolean(MiniLook.KEY, false).apply() }
                    assertMode(instrumentation, layer, workspace, Mode.FLOAT, View.VISIBLE)
                    ui(instrumentation) { check(layer.menuRows(tab).isEmpty()) }
                    ui(instrumentation) { prefs.edit().putBoolean(MiniLook.KEY, true).apply() }
                    assertMode(instrumentation, layer, workspace, Mode.FLOAT, View.GONE)

                    ui(instrumentation) {
                        adapter.setWideLayout(false)
                        check(adapter.show(Mode.DOCK_BOTTOM, null))
                    }
                    assertMode(instrumentation, layer, workspace, Mode.DOCK_BOTTOM, View.GONE)
                    ui(instrumentation) {
                        adapter.setWideLayout(true)
                        check(adapter.show(Mode.DOCK_SIDE, null))
                    }
                    assertMode(instrumentation, layer, workspace, Mode.DOCK_SIDE, View.GONE)
                    ui(instrumentation) { check(adapter.show(Mode.FLOAT, null)) }
                    assertMode(instrumentation, layer, workspace, Mode.FLOAT, View.GONE)

                    val sends = AtomicInteger()
                    var firstSend: ContextRead? = null
                    ui(instrumentation) {
                        layer.setContextReadyListener { destination ->
                            check(destination == "tutor")
                            if (sends.get() == 0) firstSend = readContext(layer)
                            sends.incrementAndGet()
                        }
                        val rows = layer.menuRows(tab)
                        check(rows.map { it.label().toString() } == labels)
                        check(rows.all { it.enabled() })
                        layer.onMenuShown(true)
                        rows.first().run().run()
                        // Poll on the UI thread before the one-second deadline, as the posted dispatch does.
                        layer.javaClass.getDeclaredMethod("performPendingAction").apply {
                            isAccessible = true
                            invoke(layer)
                        }
                        check(sends.get() == 0 && field(layer, "pendingAction") != null) {
                            "The owner action did not wait for the kit menu to close"
                        }
                        layer.onMenuShown(false)
                    }
                    await(instrumentation, "The owner action did not run after menu close") {
                        true.takeIf { sends.get() == 1 }
                    }
                    awaitOwnerDispatch(workspace, layer, "first owner send")
                    ui(instrumentation) {
                        sample.mark("first owner send")
                        check(sends.get() == 1) { "The menu-close action ran more than once" }
                        checkNotNull(firstSend).verify(url)

                        // The shipped kit calls closed before running the selected row.
                        val rows = layer.menuRows(tab)
                        check(rows.map { it.label().toString() } == labels)
                        layer.onMenuShown(true)
                        layer.onMenuShown(false)
                        rows.first().run().run()
                        rows.first().run().run()
                    }
                    await(instrumentation, "The close-before-run row lost its captured page") {
                        true.takeIf { sends.get() == 2 }
                    }
                    awaitOwnerDispatch(workspace, layer, "close-before-run rows")
                    check(sends.get() == 2) { "A selected row ran more than once" }
                } finally {
                    try {
                        ui(instrumentation) { activity.finish() }
                        await(instrumentation, "The mini fixture did not close") { true.takeIf { activity.isDestroyed } }
                    } finally {
                        ui(instrumentation) { draws?.close() }
                    }
                }
            }
        } finally {
            ui(instrumentation) {
                val edit = prefs.edit()
                if (hadLook) edit.putBoolean(MiniLook.KEY, oldLook) else edit.remove(MiniLook.KEY)
                edit.apply()
            }
        }
    }

    // The layer posts dispatch and expiry on the workspace. After seeing the send, queue a
    // marker behind the row's UI work and prove the action was consumed before counting sends.
    // A live Gecko texture can keep producing frames long after that work has completed.
    private fun awaitOwnerDispatch(workspace: MiniBrowserWorkspace, layer: MiniBrowserLayer, stage: String) {
        val reached = CountDownLatch(1)
        val result = AtomicReference<Result<Unit>>()
        val marker = Runnable {
            result.set(runCatching {
                check(workspace.isAttachedToWindow && field(layer, "kitMenuOpen") == false) {
                    "$stage: workspace detached or menu still open"
                }
                check(field(layer, "pendingAction") == null && field(checkNotNull(field(layer, "ownerAction")), "target") == null) {
                    "$stage: owner action still armed"
                }
                if (Build.VERSION.SDK_INT >= 29) {
                    val handler = checkNotNull(workspace.handler)
                    for (name in listOf("dispatchPendingAction", "expirePendingAction")) {
                        check(!handler.hasCallbacks(field(layer, name) as Runnable)) { "$stage: $name still queued" }
                    }
                }
            })
            reached.countDown()
        }
        check(workspace.post(marker)) { "$stage: workspace rejected the dispatch marker" }
        if (!reached.await(20, TimeUnit.SECONDS)) {
            workspace.removeCallbacks(marker)
            error("$stage: workspace dispatch marker did not run within 20000 ms")
        }
        result.get().getOrThrow()
    }

    // The host gives the owner a one-use, expiring grant. Read it when the owner is notified.
    private data class ContextRead(val sent: JSONObject?, val replay: JSONObject?) {
        fun verify(url: String) {
            val result = checkNotNull(sent)
            check(result.getBoolean("ok")) { "The notified owner could not consume context" }
            check(result.getString("url") == url && result.getString("title") == "A35 page") {
                "The owner received a different page"
            }
            check(checkNotNull(replay).optString("error") == "consent_required") {
                "The same owner grant was usable twice"
            }
        }
    }

    private fun readContext(layer: MiniBrowserLayer): ContextRead {
        var sent: JSONObject? = null
        var replay: JSONObject? = null
        layer.context { sent = it }
        layer.context { replay = it }
        return ContextRead(sent, replay)
    }

    /** A kit view built in legacy must serve the actual menu for this tab after the live switch. */
    private fun liveSwitch(instrumentation: Instrumentation, activity: MiniBrowserHostInstrumentation.FixtureActivity,
                           layer: MiniBrowserLayer, workspace: MiniBrowserWorkspace, adapter: MiniBrowserKit,
                           tab: String, url: String, labels: List<String>) {
        val prefs = activity.getSharedPreferences(MiniLook.PREFERENCES, Context.MODE_PRIVATE)
        val kit = ui(instrumentation) { adapter.view() }
        fun samePage(): Boolean {
            val snapshot = field(layer, "snapshot") as? MiniBrowserKit.Snapshot
            return adapter.view() === kit && snapshot?.tabId() == tab && snapshot.url() == url &&
                snapshot.title() == "A35 page" && !snapshot.loading()
        }

        assertMode(instrumentation, layer, workspace, Mode.FLOAT, View.VISIBLE)
        val document = await(instrumentation, "Legacy fixture has no shareable page") {
            val safety = field(layer, "safety") as WorkspaceBrowserSafety
            safety.documentEpoch().takeIf { samePage() && activity.hasWindowFocus() && safety.ready() }
        }
        ui(instrumentation) { prefs.edit().putBoolean(MiniLook.KEY, true).apply() }
        val sends = mutableListOf<Pair<String, Boolean>>()
        var firstSend: ContextRead? = null
        var state = ""
        val (card, history) = ui(instrumentation) {
            MiniKitInstrumentation.CardReadiness(activity, kit) to MiniKitInstrumentation.WorkspaceHistory(activity, document)
        }
        fun originalPage() = card.sameDocument(document) && card.workspaceReady() && samePage()
        val sheet = MiniKitInstrumentation.withMenuMotion(instrumentation, kit) {
            // Options can hide before this same page and the switched menu are ready.
            assertMode(instrumentation, layer, workspace, Mode.FLOAT, View.GONE, { state }) {
                val menu = field(kit, "menu") as View
                val eligible = originalPage() && activity.hasWindowFocus() && adapter.watchPageVisible() &&
                    menu.isLaidOut && !menu.isLayoutRequested && menu.getGlobalVisibleRect(Rect())
                val target = card.sample(menu, eligible, forTap = true)
                state = "${card.detail} ${history.sample("switch")} card=[${card.history()}]"
                target?.document == document
            }
            // Use the real button and Dialog. Calling layer.menuRows directly misses a kit that cached the old look.
            ui(instrumentation) {
                check(originalPage() && activity.hasWindowFocus() && adapter.watchPageVisible())
                layer.setContextReadyListener { destination ->
                    if (sends.isEmpty()) firstSend = readContext(layer)
                    sends.add(destination to (activity.hasWindowFocus() && field(layer, "kitMenuOpen") == false))
                }
                val menu = field(kit, "menu") as View
                check(menu.isShown && menu.isEnabled && menu.performClick())
                val dialog = field(checkNotNull(field(kit, "menus")), "sheet") as Dialog
                check(dialog.window?.attributes?.windowAnimations == 0) {
                    "The shipped v12 sheet did not use the Kit's reduced motion setting"
                }
                dialog
            }
        }
        val scroll = await(instrumentation, "The kit did not open the v12 menu", { state }) {
            val root = sheet.window?.decorView
            val content = root?.let(::findScroll)
            val original = originalPage()
            val hostOpen = field(layer, "kitMenuOpen") == true
            state = "showing=${sheet.isShowing} focused=${root?.hasWindowFocus() == true} scroll=${content != null} " +
                "hostOpen=$hostOpen ownerFocus=${activity.hasWindowFocus()} originalPage=$original ${history.sample("sheet")}"
            content?.takeIf { original && hostOpen && activity.resumed && sheet.isShowing &&
                root?.hasWindowFocus() == true && it.isShown && it.height > 0 }
        }
        ui(instrumentation) {
            check(originalPage() && activity.resumed && sheet.isShowing && scroll.hasWindowFocus())
            check(field(layer, "kitMenuOpen") == true && sends.isEmpty())
            val content = scroll.getChildAt(0) as ViewGroup
            scroll.scrollTo(0, content.height)
            val start = content.childCount - labels.size
            val rows = labels.indices.map { content.getChildAt(start + it) }
            check(rows.map { (it as? TextView)?.text?.toString() } == labels) {
                "The live v12 menu did not end with the app actions in order"
            }
            check(start >= 2 && content.getChildAt(start - 1).importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO)
            check(rows.all { it.isEnabled && it.isClickable && it.isShown })
            check(rows.first().getGlobalVisibleRect(Rect()) && rows.first().performClick())
        }
        await(instrumentation, "Send to Tutor did not run after the real menu closed") {
            true.takeIf { !sheet.isShowing && activity.hasWindowFocus() && sends.isNotEmpty() }
        }
        awaitOwnerDispatch(workspace, layer, "Send to Tutor")
        ui(instrumentation) {
            check(samePage() && sends == listOf("tutor" to true))
            checkNotNull(firstSend).verify(url)
            prefs.edit().putBoolean(MiniLook.KEY, false).apply()
        }

        assertMode(instrumentation, layer, workspace, Mode.FLOAT, View.VISIBLE)
        ui(instrumentation) {
            check(samePage() && workspace.options().performClick())
            val popup = field(layer, "options") as PopupMenu
            try {
                val items = (0 until popup.menu.size()).map(popup.menu::getItem)
                check(items.map { it.title.toString() } == labels && items.all { it.isEnabled })
            } finally {
                popup.dismiss()
            }
        }
    }

    private fun findScroll(view: View): ScrollView? = when (view) {
        is ScrollView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findScroll(view.getChildAt(it)) }
        else -> null
    }

    private fun assertMode(instrumentation: Instrumentation, layer: MiniBrowserLayer,
                           workspace: MiniBrowserWorkspace, mode: Mode, visibility: Int,
                           detail: (() -> String)? = null, ready: () -> Boolean = { true }) {
        await(instrumentation, "Options did not become visibility $visibility in $mode", detail) {
            val snapshot = field(layer, "snapshot") as? MiniBrowserKit.Snapshot
            true.takeIf { snapshot?.mode() == mode && snapshot.layout()?.browser() != null &&
                workspace.options().visibility == visibility && !workspace.isLayoutRequested && ready() }
        }
    }

    private fun field(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name).let {
        it.isAccessible = true
        it.get(target)
    }

    private fun <T : Any> await(instrumentation: Instrumentation, failure: String,
                                detail: (() -> String)? = null, resolve: () -> T?): T {
        val deadline = SystemClock.elapsedRealtime() + 12_000
        while (SystemClock.elapsedRealtime() < deadline) {
            ui(instrumentation, resolve)?.let { return it }
            SystemClock.sleep(50)
        }
        error(if (detail == null) failure else "$failure (${detail()})")
    }

    private fun <T> ui(instrumentation: Instrumentation, action: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(action)) }
        return result.get().getOrThrow()
    }
}
