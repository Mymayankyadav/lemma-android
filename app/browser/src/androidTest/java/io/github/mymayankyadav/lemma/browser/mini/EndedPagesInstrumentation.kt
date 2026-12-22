package io.github.mymayankyadav.lemma.browser.mini

import android.app.Instrumentation
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import io.github.mymayankyadav.lemma.browser.BrowserEntryInstrumentation
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.lemma.browser.shell.ManualTabView
import org.lemma.browser.shell.SharedPersonalTabs
import org.lemma.browser.shell.omnibox.BrowserChromePreferences

/**
 * Android ends the page process of a background tab when memory is short. GeckoView then closes that session itself, and only
 * after that tells its owner. Closing the session here leaves the same state: a tab with a title and an address that can draw
 * nothing. MiniKitInstrumentation runs these checks.
 */
internal object EndedPagesInstrumentation {
    private const val LAST_COLOR = 0xff0a7a4b.toInt()
    private const val PAGE = """<!doctype html><meta name="viewport" content="width=device-width"><script>
        const last = location.pathname === '/a51-last';
        document.title = last ? 'A51 last' : 'A51 first';
        document.documentElement.style.background = last ? '#0a7a4b' : '#b00020';
        </script>"""

    private val opened = mutableListOf<SharedPersonalTabs.Page>()

    fun run(instrumentation: Instrumentation, activity: MiniBrowserHostInstrumentation.FixtureActivity) {
        ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(name = "A51 coloured pages", isDaemon = true) { BrowserEntryInstrumentation.serveFixture(server, PAGE) }
            val origin = "http://127.0.0.1:${server.localPort}"
            // A registry of its own keeps the tabs of the other checks out of the Drive hand-off.
            val file = File(activity.cacheDir, "a51-ended-tabs")
            check(!file.exists() || file.delete())
            val registry = ui(instrumentation) { SharedPersonalTabs(activity, "about:blank", file) }
            try {
                theFullBrowserDrawsItAgain(instrumentation, activity, registry, origin)
                reloadOnTheCrashPageDrawsIt(instrumentation, activity, registry, origin)
                theMiniWindowsPageIsLeftAlone(instrumentation, registry, origin)
                driveStartsWithAnEndedTab(instrumentation, activity, registry, origin)
            } finally {
                ui(instrumentation) { opened.forEach { page -> runCatching { page.browserPage.close() } } }
                opened.clear()
                file.delete()
            }
        }
    }

    /** The browser screen was closed, the page ended behind it, and the owner opens the browser again. */
    private fun theFullBrowserDrawsItAgain(instrumentation: Instrumentation,
        activity: MiniBrowserHostInstrumentation.FixtureActivity, registry: SharedPersonalTabs, origin: String) {
        val page = open(instrumentation, registry, origin)
        val ended = shown(instrumentation, activity, registry) { full ->
            check(ui(instrumentation) { full.selectSharedTab(page.id) })
            awaitColor(instrumentation, page)
            ui(instrumentation) { checkNotNull(page.fullView.session) }
        }
        ui(instrumentation) { ended.close() }
        shown(instrumentation, activity, registry) { full ->
            check(ui(instrumentation) { full.selectSharedTab(page.id) }) { "The ended tab could not be selected" }
            ui(instrumentation) {
                val next = checkNotNull(page.fullView.session) { "The tab came back without a session" }
                check(next !== ended && next.isOpen) { "The tab came back with its ended session" }
            }
            awaitColor(instrumentation, page)
        }
    }

    /** The browser screen is open, so its v12 crash page appears. Its button must bring the page back. */
    private fun reloadOnTheCrashPageDrawsIt(instrumentation: Instrumentation,
        activity: MiniBrowserHostInstrumentation.FixtureActivity, registry: SharedPersonalTabs, origin: String) {
        val chrome = BrowserChromePreferences(activity)
        val look = chrome.v12Look
        val page = open(instrumentation, registry, origin)
        try {
            ui(instrumentation) { chrome.v12Look = true }
            shown(instrumentation, activity, registry) { full ->
                check(ui(instrumentation) { full.selectSharedTab(page.id) })
                awaitColor(instrumentation, page)
                val button = activity.resources.getIdentifier("browser_error_action", "id", activity.packageName)
                ui(instrumentation) {
                    val session = checkNotNull(page.fullView.session)
                    val owner = checkNotNull(session.contentDelegate)
                    session.close()
                    owner.onKill(session)
                    check(checkNotNull(full.findViewById<View>(button)) { "No crash page" }.performClick())
                    check(page.fullView.session?.isOpen == true && page.fullView.session !== session) { "Reload kept the ended session" }
                }
                awaitColor(instrumentation, page)
            }
        } finally {
            ui(instrumentation) { chrome.v12Look = look }
        }
    }

    private fun theMiniWindowsPageIsLeftAlone(instrumentation: Instrumentation, registry: SharedPersonalTabs, origin: String) {
        val page = open(instrumentation, registry, origin)
        ui(instrumentation) {
            val browser = page.browserPage
            val session = checkNotNull(page.fullView.releaseSession())
            session.close()
            check(registry.page(page.id) === page && page.browserPage === browser && page.fullView.session == null) {
                "A session that the mini window has borrowed was replaced"
            }
            page.fullView.setSession(session)
            check(registry.page(page.id) === page && page.fullView.session?.isOpen == true) { "The page stayed ended after its return" }
        }
    }

    /** The hand-off that Drive uses: the browser releases every Personal page and takes them back afterwards. */
    private fun driveStartsWithAnEndedTab(instrumentation: Instrumentation,
        activity: MiniBrowserHostInstrumentation.FixtureActivity, registry: SharedPersonalTabs, origin: String) {
        val ended = open(instrumentation, registry, origin)
        val live = open(instrumentation, registry, origin)
        shown(instrumentation, activity, registry) { full ->
            check(ui(instrumentation) { full.selectSharedTab(live.id) })
            awaitColor(instrumentation, live)
            val released = ui(instrumentation) {
                checkNotNull(ended.fullView.session).close()
                full.suspendForSession()
            }
            released.get(5, TimeUnit.SECONDS)
            ui(instrumentation) {
                listOf(ended, live).forEach { it.onTitle("") }
                full.resumeAfterSession()
                check(full.selectSharedTab(ended.id) && ended.fullView.session?.isOpen == true) { "The ended tab did not return" }
            }
            awaitColor(instrumentation, ended)
            check(ui(instrumentation) { full.selectSharedTab(live.id) })
            awaitColor(instrumentation, live)
            await(instrumentation, "A tab did not return at its last address after Drive") {
                true.takeIf { ended.title == "A51 last" && live.title == "A51 last" }
            }
        }
    }

    /** A tab that began at the red page and is now at the green one. */
    private fun open(instrumentation: Instrumentation, registry: SharedPersonalTabs, origin: String): SharedPersonalTabs.Page {
        val page = ui(instrumentation) { checkNotNull(registry.create("$origin/a51-first")) { "No room for a tab" }.also(opened::add) }
        await(instrumentation, "The first page did not load") { true.takeIf { page.title == "A51 first" } }
        ui(instrumentation) { checkNotNull(page.fullView.session).loadUri("$origin/a51-last") }
        await(instrumentation, "The last page did not load") {
            true.takeIf { page.title == "A51 last" && page.address == "$origin/a51-last" && !page.loading }
        }
        return page
    }

    private fun <T> shown(instrumentation: Instrumentation, activity: MiniBrowserHostInstrumentation.FixtureActivity,
        registry: SharedPersonalTabs, body: (ManualTabView) -> T): T {
        val full = ui(instrumentation) {
            ManualTabView.sharedPersonal(activity, "about:blank", registry, {}, emptyList()) { false }.also {
                activity.content.addView(it, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
        }
        try {
            return body(full)
        } finally {
            ui(instrumentation) {
                activity.content.removeView(full)
                full.close()
            }
        }
    }

    /** The phone's own screen, not Gecko's word: a page without a live session leaves this area black or empty. */
    private fun awaitColor(instrumentation: Instrumentation, page: SharedPersonalTabs.Page) {
        var seen = "no visible page"
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val center = ui(instrumentation) {
                val view = page.fullView
                val place = IntArray(2).also(view::getLocationOnScreen)
                if (!view.isShown || view.width <= 0 || view.height <= 0) null
                else place[0] + view.width / 2 to place[1] + view.height / 2
            }
            val picture = if (center == null) null else instrumentation.uiAutomation.takeScreenshot()
            if (center != null && picture != null) {
                val copy = picture.copy(Bitmap.Config.ARGB_8888, false)
                val color = try { copy.getPixel(center.first, center.second) } finally {
                    copy.recycle()
                    picture.recycle()
                }
                if (near(color, LAST_COLOR)) return
                seen = Integer.toHexString(color)
            }
            SystemClock.sleep(100)
        }
        error("The last page was not drawn. Its center shows $seen, not ${Integer.toHexString(LAST_COLOR)}")
    }

    private fun near(left: Int, right: Int) = listOf(0, 8, 16).all { shift ->
        kotlin.math.abs((left shr shift and 0xff) - (right shr shift and 0xff)) <= 12
    }

    private fun <T> await(instrumentation: Instrumentation, failure: String, resolve: () -> T?): T {
        val deadline = SystemClock.elapsedRealtime() + 10_000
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
