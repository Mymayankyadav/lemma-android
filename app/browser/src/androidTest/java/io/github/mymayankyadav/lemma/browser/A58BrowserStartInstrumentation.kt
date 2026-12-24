package io.github.mymayankyadav.lemma.browser

import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.widget.Button
import io.github.mymayankyadav.lemma.browser.activity.LocalSites
import io.github.mymayankyadav.lemma.browser.journey.InstalledJourneySources
import io.github.mymayankyadav.lemma.browser.journey.JourneyAccess
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.function.LongSupplier
import org.lemma.browser.shell.R as KitR
import org.lemma.browser.shell.companion.CompanionBrowser
import org.lemma.browser.shell.companion.drive.DriveWorkflowBar
import org.lemma.browser.shell.history.HistoryStore

/** Starts the browser with the journey adapter installed as the app installs it, without a flag, a sign-in or a grant. */
object A58BrowserStartInstrumentation {
    @JvmStatic fun run(test: Instrumentation) {
        val app = test.targetContext.applicationContext as Application
        onUi(test) {
            check(!InstalledJourneySources.LEGACY_KIT) { "The build must select the journey adapter" }
            LocalSites.install(app, LongSupplier { 0L })
            if (!InstalledJourneySources.ready()) InstalledJourneySources.install()
            check(InstalledJourneySources.ready()) { "The Kit check must find every part it links" }
            nothingIsOn()
        }
        val started = System.currentTimeMillis()
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val address = "http://127.0.0.1:${server.localPort}/a58-start"
            Thread({ BrowserEntryInstrumentation.serveFixture(server, "<title>Start fixture</title><p>Local page</p>") },
                "a58-start-page").apply { isDaemon = true; start() }
            val activity = test.startActivitySync(Intent(test.targetContext, BrowserActivity::class.java)
                .setAction(Intent.ACTION_VIEW).setData(Uri.parse(address)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as BrowserActivity
            try {
                val content = activity.findViewById<View>(android.R.id.content)
                val browser = await(test, "The browser did not open the page") {
                    BrowserEntryInstrumentation.find(content, CompanionBrowser::class.java) {
                        it.browser.selectedPersonalTab()?.address == address && activity.hasWindowFocus()
                    }
                }
                onUi(test) {
                    val panel = browser.findViewById<View>(KitR.id.companion_panel)
                    check(browser.browser.findViewById<View>(KitR.id.browser_ask).performClick() && panel.isShown)
                    check(BrowserEntryInstrumentation.find(content, DriveWorkflowBar::class.java) { it.isShown } == null) { "A run bar without a run" }
                    check(browser.back() && !panel.isShown)
                    check(BrowserEntryInstrumentation.find(content, Button::class.java) { it.text.toString() == "Choose a local file" } == null) {
                        "Local files without a grant"
                    }
                    nothingIsOn()
                }
                historyCanBeCleared(test, HistoryStore.personal(activity), address, started)
            } finally {
                onUi(test) { activity.finish() }
                test.waitForIdleSync()
            }
        }
    }

    private fun nothingIsOn() {
        val now = SystemClock.elapsedRealtime()
        check(!LocalSites.settingsAvailable() && !JourneyAccess.habits("fixture-owner", "fixture-session", now) &&
            !JourneyAccess.workflows("fixture-owner", "fixture-session", now) &&
            !JourneyAccess.sharing("fixture-owner", "fixture-session", now, "today")) { "A journey is on without its flag" }
    }

    /** The adapter clears its own totals before a visit goes. It has none here, and the owner's request still succeeds. */
    private fun historyCanBeCleared(test: Instrumentation, history: HistoryStore, address: String, since: Long) {
        fun visited(): Boolean {
            val found = CompletableFuture<Boolean>()
            history.historyInRange(since, Long.MAX_VALUE) { rows ->
                rows.fold({ visits -> found.complete(visits.any { it.address == address }) }, found::completeExceptionally)
            }
            return found.get(25, TimeUnit.SECONDS)
        }
        val deadline = SystemClock.uptimeMillis() + 25_000
        while (!visited()) {
            check(SystemClock.uptimeMillis() < deadline) { "The visit is not in the history" }
            SystemClock.sleep(100)
        }
        val cleared = CompletableFuture<Int>()
        onUi(test) {
            history.clearHistory(since, Long.MAX_VALUE) { count ->
                count.fold(cleared::complete, cleared::completeExceptionally)
            }
        }
        check(cleared.get(25, TimeUnit.SECONDS) > 0 && !visited()) { "The visit is still in the history" }
    }

    private fun <T : Any> await(test: Instrumentation, message: String, read: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + 25_000
        do {
            onUi(test, read)?.let { return it }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError(message)
    }

    private fun <T> onUi(test: Instrumentation, block: () -> T): T {
        val result = FutureTask(Callable { block() })
        test.runOnMainSync(result)
        return result.get()
    }
}
