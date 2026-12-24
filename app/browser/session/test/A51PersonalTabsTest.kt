package org.lemma.browser.shell

import android.app.Activity
import android.content.Context
import java.util.concurrent.CompletionException
import org.lemma.browser.core.BrowserPage
import org.lemma.browser.core.ProfileManager
import org.lemma.browser.shell.history.HistoryStore
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.MediaSession

/**
 * The real registry, the Kit's BrowserPage, its tab model and its visit recorder. Android, GeckoView and the tab file are the
 * stand-ins in personal-tabs/. Their session follows GeckoView 145: when the page process ends it closes itself, and a closed
 * session ignores a load without an error.
 */
internal object A51PersonalTabsTest {
    private const val FIRST = "https://example.invalid/first"
    private const val LAST = "https://example.invalid/last?part=2"
    private const val OTHER = "https://example.invalid/other"

    fun runAll() {
        aLivePageKeepsItsSession()
        anEndedPageOpensAgainAtItsLastAddress()
        theFullBrowserConfiguresItAgainBeforeTheLoad()
        reloadOnTheCrashPageLoadsTheAddressItAsksFor()
        aPageEndedBeforeItsFirstLocationKeepsItsAddress()
        aTabOnTheStartPageReturnsToTheStartPage()
        aFailedOpenKeepsTheAddress()
        anEndedPageDoesNotStopDrive()
        aPageRestoredAfterDriveRemembersItsLastAddress()
        aRestoredFormGoesToItsOwnPage()
        aTypedAddressWinsOverTheSavedPage()
        aRestoredStartPageCanBeSavedAgain()
        aBorrowedPageIsLeftAlone()
        aTabHeldByTheMiniWindowIsLeftAlone()
        undoBringsAnEndedTabBack()
        playbackWorksAgain()
        println("A51_PERSONAL_TABS_PASS")
    }

    private class Fixture {
        init { ProfileManager.failNext = null }

        val tabs = SharedPersonalTabs(Context(), "about:blank")

        fun open(address: String): SharedPersonalTabs.Page = checkNotNull(tabs.create(address)).also { it.session.commit(address) }

        /** Drive takes the browser and gives it back. */
        fun release() {
            val owner = Any()
            tabs.suspendForGuard(owner, { true }) {}.join()
            tabs.resumeAfterGuard(owner)
        }

        /** A tab that began at [FIRST] and is now at [LAST]. */
        fun moved(): SharedPersonalTabs.Page = open(FIRST).also { it.session.commit(LAST, "Last page") }
    }

    private val SharedPersonalTabs.Page.session: GeckoSession get() = checkNotNull(fullView.session)

    private fun aLivePageKeepsItsSession() {
        val fixture = Fixture()
        val page = fixture.moved()
        val session = page.session
        val loads = session.loads.toList()
        check(fixture.tabs.page(page.id) === page && page.session === session && session.isOpen && session.loads == loads)
    }

    private fun anEndedPageOpensAgainAtItsLastAddress() {
        val fixture = Fixture()
        val page = fixture.moved()
        val session = page.session
        val view = page.fullView
        HistoryStore.visits.clear()
        session.start("https://example.invalid/unfinished")
        session.killPageProcess()
        check(page.address == LAST && page.title == "Last page")
        check(fixture.tabs.page(page.id) === page)
        val next = page.session
        check(next !== session && next.isOpen && page.fullView !== view && view.session == null) { "The tab kept its ended session" }
        check(next.loads == listOf(LAST)) { "The tab opened ${next.loads}" }
        check(session.contentDelegate == null && session.navigationDelegate == null) { "The ended session still calls the tab" }
        next.location("about:blank")
        next.commit(LAST, "Last page")
        check(HistoryStore.visits == listOf(LAST)) { "History recorded ${HistoryStore.visits}" }
        check(fixture.tabs.page(page.id)?.session === next)
        // Ended again: the address is still the last one.
        next.commit(OTHER)
        next.killPageProcess()
        check(checkNotNull(fixture.tabs.page(page.id)).session.loads == listOf(OTHER))
    }

    private fun theFullBrowserConfiguresItAgainBeforeTheLoad() {
        val fixture = Fixture()
        val page = fixture.moved()
        page.session.killPageProcess()
        val configured = mutableListOf<Boolean>()
        val shown = fixture.tabs.pageForShell(page.id, FIRST, null) { shared, existing ->
            configured += existing
            check(shared.session.isOpen && shared.session.loads == listOf("about:blank")) { "The page loaded before its rules" }
            shared.attach(Activity(), Events, { null }, replay = existing)
        }
        check(shown === page && configured == listOf(false) && page.session.loads == listOf("about:blank", LAST))
        // The next look at the same tab finds it alive.
        val session = page.session
        fixture.tabs.pageForShell(page.id, FIRST, null) { _, existing -> configured += existing }
        check(configured == listOf(false, true) && page.session === session)
    }

    private fun reloadOnTheCrashPageLoadsTheAddressItAsksFor() {
        val fixture = Fixture()
        val page = fixture.moved()
        page.session.killPageProcess()
        page.detach(Events)
        fixture.tabs.pageForShell(page.id, FIRST, OTHER) { shared, _ -> shared.attach(Activity(), Events, { null }, replay = false) }
        check(page.session.isOpen && page.session.loads == listOf("about:blank", OTHER)) { "Reload did ${page.session.loads}" }
    }

    private fun aPageEndedBeforeItsFirstLocationKeepsItsAddress() {
        val fixture = Fixture()
        val page = fixture.moved()
        repeat(2) {
            page.session.killPageProcess()
            fixture.tabs.pageForShell(page.id, FIRST, null) { _, _ -> }
            check(page.session.loads == listOf("about:blank", LAST)) { "Round $it opened ${page.session.loads}" }
            // Gecko reports the empty document first. The process ends again before the address arrives.
            page.session.location("about:blank")
        }
        // The mini window opens a tab without the shell, and its address goes straight to Gecko.
        val direct = checkNotNull(fixture.tabs.create(OTHER))
        direct.session.location("about:blank")
        direct.session.killPageProcess()
        check(checkNotNull(fixture.tabs.page(direct.id)).session.loads == listOf(OTHER)) { "The new tab lost its address" }
    }

    private fun aTabOnTheStartPageReturnsToTheStartPage() {
        val fixture = Fixture()
        val page = fixture.moved()
        page.session.commit("about:blank")
        page.session.killPageProcess()
        check(checkNotNull(fixture.tabs.page(page.id)).session.loads == listOf("about:blank")) { "The tab went back in time" }
        // An address was typed there, and the process ended before the page arrived.
        page.navigate(OTHER)
        page.session.start(OTHER)
        page.session.killPageProcess()
        check(checkNotNull(fixture.tabs.page(page.id)).session.loads == listOf(OTHER)) { "The typed address was lost" }
    }

    private fun aFailedOpenKeepsTheAddress() {
        val fixture = Fixture()
        val page = fixture.moved()
        page.session.killPageProcess()
        ProfileManager.failNext = IllegalStateException("The engine is not ready")
        check(fixture.tabs.page(page.id) == null)
        check(checkNotNull(fixture.tabs.page(page.id)).session.loads == listOf(LAST))
    }

    private fun anEndedPageDoesNotStopDrive() {
        val fixture = Fixture()
        val ended = fixture.moved()
        val live = fixture.open(OTHER)
        val session = live.session
        ended.session.killPageProcess()
        val owner = Any()
        val steps = mutableListOf<String>()
        val released = fixture.tabs.suspendForGuard(owner, { true }) {
            check(session.isOpen && ended.browser != null) { "A page was released before the shell let go of it" }
            steps += "released"
        }
        val failure = runCatching { released.join() }.exceptionOrNull()
        check(failure == null) { "One ended tab stopped Drive: ${(failure as? CompletionException)?.cause ?: failure}" }
        check(steps == listOf("released") && !fixture.tabs.canDisplay && !session.isOpen)
        check(live.browser == null && ended.browser == null) { "A Personal page outlived the hand-off" }
        fixture.tabs.resumeAfterGuard(owner)
        check(checkNotNull(fixture.tabs.page(ended.id)).session.loads == listOf(LAST))
        val restored = checkNotNull(fixture.tabs.page(live.id)).session
        restored.answer()
        check(restored.restored.single().address == OTHER && restored.formGivenTo == OTHER) { "The restored form went to ${restored.formGivenTo}" }
        // A page that the mini window still has is refused, as before.
        live.fullView.releaseSession()
        check(runCatching { fixture.tabs.suspendForGuard(owner, { true }) {} }.isFailure && fixture.tabs.canDisplay)
    }

    private fun aPageRestoredAfterDriveRemembersItsLastAddress() {
        val fixture = Fixture()
        val page = fixture.moved()
        val owner = Any()
        fixture.tabs.suspendForGuard(owner, { true }) {}.join()
        fixture.tabs.resumeAfterGuard(owner)
        checkNotNull(fixture.tabs.page(page.id)).session.location("about:blank")
        page.session.killPageProcess()
        check(checkNotNull(fixture.tabs.page(page.id)).session.loads == listOf(LAST))
    }

    /** A57: the shell installs its rules first, and then the saved page is the first thing that Gecko is asked for. */
    private fun aRestoredFormGoesToItsOwnPage() {
        val fixture = Fixture()
        val page = fixture.moved()
        fixture.release()
        var rules = 0
        fixture.tabs.pageForShell(page.id, FIRST, null) { shared, existing ->
            check(shared.session.loads.isEmpty()) { "A restored tab first loaded ${shared.session.loads}" }
            check(!existing && shared.session.restored.isEmpty()) { "The saved page was asked for before its rules" }
            shared.attach(Activity(), Events, { null }, replay = existing)
            rules++
        }
        page.session.answer()
        check(rules == 1 && page.session.formGivenTo == LAST) { "The restored form went to ${page.session.formGivenTo}" }
        check(page.session.loads.isEmpty() && page.address == LAST) { "A restored tab also loaded ${page.session.loads}" }
    }

    private fun aTypedAddressWinsOverTheSavedPage() {
        val fixture = Fixture()
        val page = fixture.moved()
        fixture.release()
        fixture.tabs.pageForShell(page.id, FIRST, OTHER) { shared, _ ->
            check(shared.session.loads == listOf("about:blank")) { "The page loaded before its rules" }
        }
        check(page.session.loads == listOf("about:blank", OTHER) && page.session.restored.isEmpty()) { "The tab opened ${page.session.loads}" }
    }

    private fun aRestoredStartPageCanBeSavedAgain() {
        val fixture = Fixture()
        val page = checkNotNull(fixture.tabs.page(checkNotNull(fixture.tabs.tabs.open(null))))
        page.session.commit("about:blank")
        repeat(2) {
            fixture.release()
            check(checkNotNull(fixture.tabs.page(page.id)).session.restored.single().address == "about:blank")
            page.session.answer()
        }
        page.navigate(OTHER)
        check(page.session.loads == listOf(OTHER))
    }

    private fun aBorrowedPageIsLeftAlone() {
        val fixture = Fixture()
        val page = fixture.moved()
        val browser = page.browserPage
        val session = checkNotNull(page.fullView.releaseSession())
        session.killPageProcess()
        check(fixture.tabs.page(page.id) === page && page.browserPage === browser && page.fullView.session == null)
        // The mini window gives it back, and the full browser asks for it.
        page.fullView.setSession(session)
        fixture.tabs.pageForShell(page.id, FIRST, null) { _, _ -> }
        check(page.session !== session && page.session.loads == listOf("about:blank", LAST))
    }

    /** The mini window's handle names one session. Releasing it there would make its next tab switch fail. */
    private fun aTabHeldByTheMiniWindowIsLeftAlone() {
        val fixture = Fixture()
        val page = fixture.moved()
        val session = page.session
        val held = mutableSetOf(page.id)
        fixture.tabs.setMiniHooks({}, held::contains)
        session.killPageProcess()
        check(fixture.tabs.page(page.id) === page && page.session === session) { "The mini window's handle went stale" }
        held.clear()
        check(checkNotNull(fixture.tabs.page(page.id)).session.loads == listOf(LAST))
    }

    private fun undoBringsAnEndedTabBack() {
        val fixture = Fixture()
        val page = fixture.moved()
        fixture.open(OTHER)
        val session = page.session
        val closed = checkNotNull(fixture.tabs.tabs.close(page.id))
        fixture.tabs.pruneClosedPages(listOf(page.id))
        check(session.active == false)
        session.killPageProcess()
        check(fixture.tabs.page(page.id) == null) { "A closed tab opened" }
        check(fixture.tabs.tabs.restore(closed))
        fixture.tabs.pruneClosedPages(emptyList())
        check(fixture.tabs.page(page.id) === page && page.session !== session && page.session.loads == listOf(LAST))
        check(page.session.active != false) { "The tab came back parked" }
    }

    private fun playbackWorksAgain() {
        val fixture = Fixture()
        val page = fixture.moved()
        val seen = mutableListOf<Boolean>()
        fixture.tabs.observePlayback { seen += it.playing }
        checkNotNull(page.session.mediaSessionDelegate).onPlay(page.session, MediaSession())
        check(page.playing && seen.last())
        page.session.killPageProcess()
        fixture.tabs.page(page.id)
        check(!page.playing && page.media == null && !seen.last()) { "An ended page still plays" }
        val media = MediaSession()
        checkNotNull(page.session.mediaSessionDelegate).onPlay(page.session, media)
        check(page.playing && page.media === media && seen.last())
    }

    private object Events : BrowserPage.Events { override fun onTitle(title: String) {} }
}

fun main() = A51PersonalTabsTest.runAll()
