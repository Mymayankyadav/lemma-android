package io.github.mymayankyadav.lemma.browser.mini

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.View
import io.github.mymayankyadav.lemma.browser.BrowserEntryInstrumentation
import io.github.mymayankyadav.lemma.browser.R
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKit.Mode
import org.json.JSONObject
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Exercises the app host against the real Personal mini kit and a local workspace document. */
object A35MiniV12Instrumentation {
    @JvmStatic fun run(instrumentation: Instrumentation) {
        val prefs = instrumentation.targetContext.getSharedPreferences(MiniLook.PREFERENCES, Context.MODE_PRIVATE)
        val hadLook = prefs.contains(MiniLook.KEY)
        val oldLook = prefs.getBoolean(MiniLook.KEY, false)
        try {
            ui(instrumentation) { prefs.edit().putBoolean(MiniLook.KEY, true).apply() }
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
                Thread({
                    BrowserEntryInstrumentation.serveFixture(server, "<!doctype html><title>A35 page</title><p>Reference page</p>")
                }, "a35-mini-fixture").apply { isDaemon = true; start() }
                val activity = instrumentation.startActivitySync(
                    Intent(instrumentation.targetContext, MiniBrowserHostInstrumentation.FixtureActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ) as MiniBrowserHostInstrumentation.FixtureActivity
                try {
                    val layer = await(instrumentation, "The mini host did not install") {
                        activity.layer?.takeIf { activity.hasWindowFocus() }
                    }
                    val workspace = ui(instrumentation) { activity.web.parent as MiniBrowserWorkspace }
                    val adapter = ui(instrumentation) { field(layer, "kit") as MiniBrowserKit }
                    val tab = ui(instrumentation) {
                        var reply: JSONObject? = null
                        layer.peek(JSONObject().put("url", "http://127.0.0.1:${server.localPort}/a35")
                            .put("mode", "float"), { reply = it })
                        check(checkNotNull(reply).optBoolean("shown"))
                        checkNotNull(reply).getString("tabId")
                    }
                    val labels = listOf(R.string.mini_host_send_tutor, R.string.mini_host_send_notes,
                        R.string.mini_host_open_adjacent, R.string.mini_host_start_watch)
                        .map(activity::getString)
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
                    ui(instrumentation) {
                        layer.setContextReadyListener { destination ->
                            check(destination == "tutor")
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
                    instrumentation.waitForIdleSync()
                    ui(instrumentation) {
                        check(sends.get() == 1)
                        var reply: JSONObject? = null
                        layer.context { reply = it }
                        check(checkNotNull(reply).optBoolean("ok"))
                        layer.context { reply = it }
                        check(checkNotNull(reply).optString("error") == "consent_required")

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
                    instrumentation.waitForIdleSync()
                    check(sends.get() == 2) { "A selected row ran more than once" }
                } finally {
                    ui(instrumentation) { activity.finish() }
                    await(instrumentation, "The mini fixture did not close") { true.takeIf { activity.isDestroyed } }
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

    private fun assertMode(instrumentation: Instrumentation, layer: MiniBrowserLayer,
                           workspace: MiniBrowserWorkspace, mode: Mode, visibility: Int) {
        await(instrumentation, "Options did not become visibility $visibility in $mode") {
            val snapshot = field(layer, "snapshot") as? MiniBrowserKit.Snapshot
            true.takeIf { snapshot?.mode() == mode && snapshot.layout()?.browser() != null &&
                workspace.options().visibility == visibility && !workspace.isLayoutRequested }
        }
    }

    private fun field(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name).let {
        it.isAccessible = true
        it.get(target)
    }

    private fun <T : Any> await(instrumentation: Instrumentation, failure: String, resolve: () -> T?): T {
        val deadline = SystemClock.elapsedRealtime() + 12_000
        while (SystemClock.elapsedRealtime() < deadline) {
            ui(instrumentation, resolve)?.let { return it }
            SystemClock.sleep(50)
        }
        error(failure)
    }

    private fun <T> ui(instrumentation: Instrumentation, action: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(action)) }
        return result.get().getOrThrow()
    }
}
