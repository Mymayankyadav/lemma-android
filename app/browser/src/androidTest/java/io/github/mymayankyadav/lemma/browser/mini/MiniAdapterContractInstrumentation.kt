package io.github.mymayankyadav.lemma.browser.mini

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import io.github.mymayankyadav.lemma.browser.BrowserIdle
import io.github.mymayankyadav.lemma.browser.BrowserActivity
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKit.Mode
import org.json.JSONObject
import org.lemma.browser.core.InstalledDriveRuntime
import org.lemma.browser.shell.ManualTabView
import org.mozilla.geckoview.GeckoView
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Exercises the bridge's native entry and observable state against the actual B39 adapter. */
internal object MiniAdapterContractInstrumentation {
    fun run(instrumentation: Instrumentation, activity: MiniBrowserHostInstrumentation.FixtureActivity,
            adapter: MiniBrowserKit, controller: Any) {
        await(instrumentation, "The workspace did not become available for bridge calls") { activity.hasWindowFocus() }
        opensInternationalizedAddress(instrumentation, activity, adapter)
        closesOneTabFullWindow(instrumentation, activity, adapter, controller)
        backReturnsTheAcceptedTabBeforeFullShellMount(instrumentation, activity, adapter, controller)
    }

    private fun opensInternationalizedAddress(instrumentation: Instrumentation,
        activity: MiniBrowserHostInstrumentation.FixtureActivity, adapter: MiniBrowserKit) = ui(instrumentation) {
        val layer = checkNotNull(MiniBrowserLayer.find(activity))
        val reply = AtomicReference<JSONObject>()
        layer.peek(JSONObject().put("url", "https://例え.example/参考").put("mode", "float").put("from", "tutor"), reply::set)
        val result = checkNotNull(reply.get())
        check(result.optBoolean("ok") && result.optBoolean("shown")) { "The accepted IDNA browserPeek did not open a tab" }
        val id = result.getString("tabId")
        val page = checkNotNull(PersonalBrowserSession.registry(activity).knownPage(id))
        check(page.address == "https://xn--r8jz45g.example/%E5%8F%82%E8%80%83") {
            "The Kit boundary received an uncanonicalized internationalized address: ${page.address}"
        }
        val controller = checkNotNull(B39.call(adapter.view(), "getController"))
        val selected = checkNotNull(B39.call(controller, "getSelectedTab"))
        check(B39.call(selected, "getId") == id && B39.call(selected, "getSession") ===
            (B39.call(adapter.view(), "getGeckoView") as GeckoView).session)
        layer.closeBrowser { check(it.optBoolean("ok")) }
    }

    private fun closesOneTabFullWindow(instrumentation: Instrumentation,
        activity: MiniBrowserHostInstrumentation.FixtureActivity, adapter: MiniBrowserKit, controller: Any) {
        val state = AtomicReference<JSONObject>()
        val layer = ui(instrumentation) { checkNotNull(MiniBrowserLayer.find(activity)) }
        val registry = ui(instrumentation) { PersonalBrowserSession.registry(activity) }
        val id = ui(instrumentation) {
            B39.call(controller, "returnTabsToFull")
            layer.setStateListener(state::set)
            checkNotNull(adapter.open("https://example.invalid/a24-single-full-close", Mode.FLOAT))
        }
        val session = ui(instrumentation) { checkNotNull((B39.call(adapter.view(), "getGeckoView") as GeckoView).session) }
        val monitor = instrumentation.addMonitor(BrowserActivity::class.java.name, null, false)
        var receiver: Activity? = null
        try {
            ui(instrumentation) {
                check((B39.call(controller, "getMiniTabs") as List<*>).size == 1)
                check(adapter.openInSeparateWindow()) { "The one-tab adjacent handoff was declined" }
            }
            receiver = checkNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 10_000)) {
                "The adjacent full browser did not launch"
            }
            val full = checkNotNull(receiver)
            check(full.intent.flags and Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT != 0)
            await(instrumentation, "The real full shell did not receive the original Personal tab") {
                val shell = full.javaClass.getDeclaredField("browser").apply { isAccessible = true }.get(full) as? ManualTabView
                shell?.selectedOrdinaryTabId() == id && registry.knownPage(id)?.fullView?.session === session
            }
            ui(instrumentation) {
                check((B39.call(controller, "getMiniTabs") as List<*>).isEmpty())
                check(state.get().optString("mode") == "full")
                check(state.get().getString("tabId") == id) { "Full advertised a different Personal tab" }
                val reply = AtomicReference<JSONObject>()
                layer.closeBrowser(reply::set)
                check(reply.get().optBoolean("ok"))
                val closed = state.get()
                val snapshot = checkNotNull(B39.call(controller, "getSnapshot"))
                val kitClosed = B39.call(snapshot, "getClosed") == true
                val hasSelection = B39.call(snapshot, "getSelectedTabId") != null
                check(closed.isNull("mode") && closed.isNull("tabId")) {
                    "browserPeekClose left the bridge in Full (kitClosed=$kitClosed, selected=$hasSelection, " +
                        "destroyed=${activity.isDestroyed})"
                }
                check(closed.has("mode") && closed.has("tabId")) { "Close omitted the explicit null fields" }
                check(kitClosed && !hasSelection) { "The mini controller retained the transferred tab" }
                check(layer.workspaceLayout() == "none") { "Closing Full left the workspace dock reservation" }
                check(registry.knownPage(id)?.fullView?.session === session && session.isOpen) {
                    "Closing the mini browser disturbed the ordinary full-browser session"
                }
                check((B39.call(adapter.view(), "getGeckoView") as GeckoView).session == null)
            }
        } finally {
            receiver?.let { full -> ui(instrumentation, full::finish) }
            instrumentation.removeMonitor(monitor)
            BrowserIdle.await(instrumentation, "MiniKit after the full-browser handoff")
        }
        await(instrumentation, "The workspace did not regain focus after the full-browser fixture") { activity.hasWindowFocus() }
    }

    private fun backReturnsTheAcceptedTabBeforeFullShellMount(instrumentation: Instrumentation,
        activity: MiniBrowserHostInstrumentation.FixtureActivity, adapter: MiniBrowserKit, controller: Any) {
        val transition = InstalledDriveRuntime::class.java.getDeclaredField("transition").apply { isAccessible = true }
        val existing = ui(instrumentation) { transition.get(InstalledDriveRuntime) as CompletableFuture<*> }
        existing.get(10, TimeUnit.SECONDS)
        val held = CompletableFuture<Unit>()
        val id = ui(instrumentation) {
            B39.call(controller, "returnTabsToFull")
            checkNotNull(adapter.open("https://example.invalid/a24-pending-full-back", Mode.FLOAT))
        }
        val miniView = ui(instrumentation) { B39.call(adapter.view(), "getGeckoView") as GeckoView }
        val original = ui(instrumentation) { checkNotNull(miniView.session) }
        val originalFullView = ui(instrumentation) { checkNotNull(PersonalBrowserSession.registry(activity).knownPage(id)).fullView }
        val monitor = instrumentation.addMonitor(BrowserActivity::class.java.name, null, false)
        var receiver: Activity? = null
        try {
            ui(instrumentation) {
                check((transition.get(InstalledDriveRuntime) as CompletableFuture<*>).isDone)
                transition.set(InstalledDriveRuntime, held)
                check(adapter.show(Mode.FULL, null)) { "The Personal tab was not handed to the full browser" }
            }
            val full = checkNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 10_000)) {
                "The receiving BrowserActivity did not launch"
            }
            receiver = full
            val shell = full.javaClass.getDeclaredField("browser").apply { isAccessible = true }
            val incoming = full.javaClass.getDeclaredField("incomingPersonalTab").apply { isAccessible = true }
            await(instrumentation, "The receiving Activity never accepted the handoff with its shell pending") {
                full.hasWindowFocus() && incoming.get(full) == id && shell.get(full) == null && originalFullView.session === original
            }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            await(instrumentation, "Back did not return the original Personal tab before the full shell was available") {
                val snapshot = checkNotNull(B39.call(controller, "getSnapshot"))
                activity.hasWindowFocus() && B39.call(snapshot, "getSelectedTabId") == id && miniView.session === original &&
                    originalFullView.session == null && shell.get(full) == null && !held.isDone
            }
        } finally {
            held.complete(Unit)
            receiver?.let { full -> ui(instrumentation, full::finish) }
            instrumentation.removeMonitor(monitor)
            BrowserIdle.await(instrumentation, "MiniKit after Back during shell creation")
        }
    }

    private fun await(instrumentation: Instrumentation, failure: String, predicate: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < until) {
            if (ui(instrumentation, predicate)) return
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
