package org.lemma.browser.shell

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import android.util.SparseArray
import android.view.DragEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputContentInfo
import org.lemma.browser.agent.watch.LiveWatchInput
import org.lemma.browser.agent.watch.WatchInputState
import org.lemma.browser.core.PageTyping
import org.lemma.browser.core.PageView
import org.lemma.browser.core.ProfileManager
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.TextInputDelegate.Companion.RESTART_REASON_BLUR
import org.mozilla.geckoview.GeckoSession.TextInputDelegate.Companion.RESTART_REASON_FOCUS
import org.mozilla.geckoview.WebResponse

/**
 * A59: GeckoView 145 can lose the text of a page that comes back. The Kit's own BrowserPage, its view and the shared Personal tabs
 * run here against the stand-ins in personal-tabs/. Each case says how often the saved page was asked for: once, or once more.
 */
internal object A59RestoredTextTest {
    private const val FORM = "https://example.invalid/form"
    private const val OTHER = "https://example.invalid/other"
    private const val TEXT = """{"draft":"half a letter"}"""
    private const val EMPTIED = """{"draft":""}"""
    private const val TICKED = """{"draft":"","agree":true}"""

    fun runAll() {
        for (untouched in listOf(null, EMPTIED)) {
            GeckoSession.untouchedForm = untouched
            runCases()
        }
        println("A59_RESTORED_TEXT_PASS")
    }

    private fun runCases() {
        lostTextComesBackOnce()
        textThatCameBackLoadsNothing()
        aLateFirstAnswerLoadsNothing()
        thereIsNeverAThirdRestore()
        aPageThatIsGivenAwayStaysAsItIs()
        aPageThatClaudeWatchesStaysAsItIs()
        aPageInTheMiniWindowStaysAsItIs()
        eachTabGetsItsOwnText()
        aNavigationEndsIt()
        anotherEntryEndsIt()
        inputLeavesThePageAsItIs()
        tapsIntoOneFieldDoNotCount()
        otherTapsLeaveThePageAsItIs()
        tapsBeforeThePageDoNotCount()
        aTapIsGivenTimeToShowItsEffect()
        aKeyAtTheLastMomentLeavesThePage()
        onlyTextOfThatPageCounts()
        theTextSurvivesASaveBeforeItIsBack()
        whatThePersonEmptiedStaysEmpty()
        theKeyboardStillHearsGecko()
    }

    /** A shared tab that was given away with [form] in its page, and is back. Nothing of the page has arrived yet. */
    private class Returned(form: String? = TEXT, address: String = FORM, formAddress: String? = null) {
        val tabs = SharedPersonalTabs(Context(), "about:blank")
        val page: SharedPersonalTabs.Page
        val session: GeckoSession get() = checkNotNull(page.fullView.session)
        val view: PageView get() = page.fullView as PageView

        init {
            Handler.queue.clear()
            ProfileManager.failNext = null
            page = checkNotNull(tabs.create(OTHER))
            session.commit(OTHER)
            session.addEntry()
            session.commit(address)
            session.fields = form
            if (formAddress != null) session.heldAnswers = mutableListOf()
            val owner = Any()
            val released = tabs.suspendForGuard(owner, { true }) {}
            if (formAddress != null) session.report(GeckoSession.SessionState(address, form, formAddress, 1, 2))
            released.join()
            tabs.resumeAfterGuard(owner)
            checkNotNull(tabs.page(page.id))
            check(asked == 1) { "The saved page was not asked for" }
        }

        val asked get() = session.restored.size

        fun arriveWithoutText() = apply {
            session.collectGarbage()
            session.arrive()
        }

        /** As [arriveWithoutText], with something that happens between the page's document and its rest. */
        fun arriveWithoutText(meanwhile: Returned.() -> Unit) = apply {
            session.collectGarbage()
            session.start(checkNotNull(session.restored.last().address))
            session.location(checkNotNull(session.restored.last().address))
            meanwhile()
            rest()
        }

        fun rest() { session.progressDelegate?.onPageStop(session, true) }

        fun save(): GeckoSession.SessionState = page.browserPage.captureState().join()

        /** The Kit's own start of a Live Watch on the Owner's page. */
        fun watch() = LiveWatchInput.attach(Window(object : Window.Callback {}), view, WatchInputState(), {})

        fun tap(x: Float = 50f, y: Float = 50f, focus: Int? = null) {
            touch(MotionEvent.ACTION_DOWN, x, y)
            touch(MotionEvent.ACTION_UP, x, y)
            focus?.let(::focus)
        }

        fun touch(action: Int, x: Float = 50f, y: Float = 50f, held: Long = 0) {
            view.dispatchTouchEvent(MotionEvent(action, x, y, SystemClock.now - held, SystemClock.now))
        }

        fun focus(reason: Int) = session.textInput.delegate.restartInput(session, reason)

        fun later(ms: Long) {
            SystemClock.now += ms
            Handler.queue.toList().forEach {
                if (Handler.queue.remove(it)) it.run()
            }
        }
    }

    private fun Returned.expect(times: Int, why: String) = check(asked == times) { "$why: the saved page was asked for $asked times" }

    private fun lostTextComesBackOnce() {
        val tab = Returned().arriveWithoutText()
        tab.expect(2, "The page came back without its text")
        check(tab.session.restored[1] === tab.session.restored[0] && tab.session.loads.isEmpty())
        tab.session.arrive()
        check(tab.session.fields == TEXT && tab.page.address == FORM) { "The text did not come back" }
        tab.expect(2, "The text was there")
    }

    private fun textThatCameBackLoadsNothing() {
        val tab = Returned()
        // The empty page of a new session can be reported before the saved page, and after its start.
        tab.session.start("about:blank")
        tab.session.navigationDelegate?.onLocationChange(tab.session, "about:blank", emptyList(), false)
        tab.rest()
        tab.session.start(FORM)
        tab.session.start("about:blank")
        tab.rest()
        tab.session.location(FORM)
        tab.rest()
        tab.rest()
        tab.expect(1, "The text had come back")
        val empty = Returned()
        empty.session.collectGarbage()
        empty.session.start(FORM)
        empty.session.start("about:blank")
        empty.session.navigationDelegate?.onLocationChange(empty.session, "about:blank", emptyList(), false)
        empty.rest()
        empty.expect(1, "The page was not there yet")
        empty.session.location(FORM)
        empty.rest()
        empty.expect(2, "A late empty page came between")
    }

    private fun aLateFirstAnswerLoadsNothing() {
        val tab = Returned()
        tab.session.heldAnswers = mutableListOf()
        tab.session.arrive()
        // An update from before the page had its text is still on its way.
        tab.session.report(GeckoSession.SessionState(FORM, null, FORM, 1, 2))
        tab.expect(1, "One answer without the text is not enough")
        tab.session.report()
        tab.expect(1, "The text had come back")
    }

    private fun thereIsNeverAThirdRestore() {
        val tab = Returned().arriveWithoutText()
        tab.arriveWithoutText()
        repeat(3) { tab.rest() }
        tab.later(10_000)
        tab.expect(2, "The text was lost twice")
        check(tab.save().form == TEXT) { "The next save lost the text too" }
    }

    private fun aPageThatIsGivenAwayStaysAsItIs() {
        val tab = Returned()
        tab.session.heldAnswers = mutableListOf()
        val session = tab.session
        val owner = Any()
        val released = tab.tabs.suspendForGuard(owner, { true }) {}
        tab.arriveWithoutText()
        session.report()
        session.report()
        check(released.isDone && !session.isOpen && session.restored.size == 1) { "The page loaded while it was given away" }
        // A hand-over that fails leaves the page as it is too.
        val kept = Returned()
        kept.save()
        kept.arriveWithoutText()
        kept.expect(1, "The browser was about to be given away")
    }

    private fun aPageThatClaudeWatchesStaysAsItIs() {
        Returned().arriveWithoutText { watch() }.expect(1, "Claude watches the page")
        Returned().arriveWithoutText { watch().close() }.expect(1, "Claude had watched the page")
        val early = Returned()
        early.watch()
        early.arriveWithoutText().expect(1, "Claude watched the page before it came")
        // What Claude or the person did there is not known, so an old text must not replace it.
        val saved = Returned()
        saved.watch()
        check(saved.save().form == null) { "An old text was saved for a page that Claude watched" }
    }

    private fun aPageInTheMiniWindowStaysAsItIs() {
        val tab = Returned()
        val session = tab.session
        val view = tab.page.fullView
        view.releaseSession()
        session.collectGarbage()
        session.arrive()
        check(session.restored.size == 1) { "The page loaded in the mini window" }
        val saved = Returned()
        saved.view.releaseSession()
        check(saved.save().form == null) { "An old text was saved for a page of the mini window" }
        view.setSession(session)
        tab.rest()
        tab.expect(1, "What the person did in the mini window is not known")
    }

    private fun eachTabGetsItsOwnText() {
        val first = Returned(TEXT, FORM)
        val second = Returned("""{"other":"another letter"}""", "https://example.invalid/second")
        first.arriveWithoutText()
        second.expect(1, "Another tab lost its text")
        second.arriveWithoutText()
        check(first.session.restored.all { it.address == FORM && it.form == TEXT }) { "A tab got the state of another" }
        check(second.session.restored.all { it.address == "https://example.invalid/second" && "another" in it.form.orEmpty() })
        check(first.asked == 2 && second.asked == 2)
        // Nothing is left for a later page of the same tab.
        first.page.navigate(OTHER)
        first.session.commit(OTHER)
        first.rest()
        first.expect(2, "The tab was at another page")
    }

    private fun aNavigationEndsIt() {
        Returned().arriveWithoutText { page.navigate(OTHER) }.expect(1, "An address was typed")
        Returned().arriveWithoutText { page.browserPage.reload() }.expect(1, "The person reloaded the page")
        Returned().arriveWithoutText { page.browserPage.leavePage() }.expect(1, "The person went back")
        Returned().arriveWithoutText { session.start(OTHER) }.expect(1, "Another load had begun")
        Returned().arriveWithoutText { session.start(FORM) }.expect(1, "The page loaded itself again")
        Returned().arriveWithoutText {
            session.navigationDelegate?.onLoadRequest(session, GeckoSession.NavigationDelegate.LoadRequest(OTHER))
        }.expect(1, "Another address was asked for")
        val redirected = Returned()
        redirected.session.collectGarbage()
        redirected.session.start(FORM)
        redirected.session.location("https://example.invalid/sign-in")
        redirected.rest()
        redirected.expect(1, "The site sent the tab elsewhere")
        val late = Returned()
        late.session.heldAnswers = mutableListOf()
        late.arriveWithoutText()
        val before = late.session.state()
        late.session.report(before)
        late.session.location(OTHER)
        late.session.report(before)
        late.expect(1, "The answer was older than the move to another address")
    }

    private fun anotherEntryEndsIt() {
        Returned().arriveWithoutText { session.addEntry() }.expect(1, "The page had added a history entry")
        val saved = Returned().run {
            session.collectGarbage()
            session.start(FORM)
            session.location(FORM)
            session.addEntry()
            save()
        }
        check(saved.form == GeckoSession.untouchedForm) { "The text of an older entry was saved for a newer one" }
    }

    private fun inputLeavesThePageAsItIs() {
        val inputs = mapOf<String, Returned.() -> Unit>(
            "a key" to { view.dispatchKeyEvent(KeyEvent()) },
            "a key before the keyboard" to { view.onKeyPreIme(66, KeyEvent()) },
            "a filled-in field" to { view.autofill(SparseArray()) },
            "a mouse wheel" to { view.dispatchGenericMotionEvent(MotionEvent(MotionEvent.ACTION_SCROLL, 0f, 0f, 0, 0)) },
            "a dropped text" to { view.onDragEvent(DragEvent(DragEvent.ACTION_DROP)) },
            "a screen reader's click" to { checkNotNull(view.getAccessibilityNodeProvider()).performAction(1, 16, null) },
            "a new tab" to { session.navigationDelegate?.onNewSession(session, OTHER) },
            "a download" to { session.contentDelegate?.onExternalResponse(session, WebResponse()) },
        ) + mapOf<String, PageTyping.() -> Unit>(
            "typed text" to { commitText("a", 1) },
            "typed text on Android 13" to { commitText("a", 1, null) },
            "text being composed" to { setComposingText("a", 1) },
            "text being composed on Android 13" to { setComposingText("a", 1, null) },
            "replaced text" to { replaceText(0, 0, "a", 1, null) },
            "deleted text" to { deleteSurroundingText(1, 0) },
            "a deleted letter" to { deleteSurroundingTextInCodePoints(1, 0) },
            "a picture" to { commitContent(InputContentInfo(), 0, null) },
            "a suggestion" to { commitCompletion(null) },
            "a correction" to { commitCorrection(null) },
            "a key of the keyboard" to { sendKeyEvent(null) },
            "Enter" to { performEditorAction(2) },
            "Paste" to { performContextMenuAction(16908322) },
        ).mapValues { (_, type) -> { (view.onCreateInputConnection(EditorInfo()) as PageTyping).type() } }
        for ((name, input) in inputs) {
            Returned().arriveWithoutText(input).expect(1, "The page had received $name")
            Returned().arriveWithoutText { tap(focus = RESTART_REASON_FOCUS); input(); later(600) }.expect(1, "A field had received $name")
        }
        Returned().arriveWithoutText { view.onCreateInputConnection(EditorInfo()) }.expect(2, "The keyboard only looked at the page")
        Returned().arriveWithoutText { checkNotNull(view.getAccessibilityNodeProvider()).performAction(1, 64, null) }
            .expect(2, "A screen reader only read the page")
    }

    private fun tapsIntoOneFieldDoNotCount() {
        val one = Returned().arriveWithoutText { tap(focus = RESTART_REASON_FOCUS); later(600) }
        one.expect(2, "One tap had put the focus into a field")
        one.session.arrive()
        one.later(600)
        one.expect(2, "The text was there")
        Returned().arriveWithoutText { tap(focus = RESTART_REASON_FOCUS); later(1_000); tap(60f, 300f); later(600) }
            .expect(2, "Two taps had gone into the same field")
        Returned().arriveWithoutText { tap(); later(100); tap(); later(700); tap(focus = RESTART_REASON_FOCUS); later(600) }
            .expect(2, "The same tap was repeated until the field had the focus")
        Returned().arriveWithoutText { focus(RESTART_REASON_FOCUS); tap(); later(600) }.expect(2, "The page had focused its field itself")
    }

    private fun otherTapsLeaveThePageAsItIs() {
        val focused = RESTART_REASON_FOCUS
        val taps = mapOf<String, Returned.() -> Unit>(
            "a tap on a button" to { tap() },
            "a tap into a field and then elsewhere" to { tap(focus = focused); later(600); tap(50f, 500f, RESTART_REASON_BLUR) },
            "a tap from one field to another" to
                { tap(focus = focused); later(600); tap(50f, 500f, RESTART_REASON_BLUR); focus(focused) },
            "a tap on a button and then into a field" to { tap(); later(200); tap(50f, 500f, focused) },
            "a tap on a button, and later one into the field below it" to { tap(); later(1_100); tap(focus = focused) },
            "a tap that ticked a box" to { tap(focus = focused); session.fields = TICKED },
            "a tap that filled a field" to { tap(focus = focused); session.fields = """{"draft":"","city":"Pune"}""" },
            "a tap on a button of a page that had left its own field" to { focus(focused); focus(RESTART_REASON_BLUR); tap() },
            "a scroll" to { touch(MotionEvent.ACTION_DOWN); touch(MotionEvent.ACTION_MOVE, 50f, 90f); touch(MotionEvent.ACTION_UP, 50f, 90f); focus(focused) },
            "a long press" to { touch(MotionEvent.ACTION_DOWN); touch(MotionEvent.ACTION_UP, held = 700); focus(focused) },
            "two fingers" to { touch(MotionEvent.ACTION_DOWN); touch(MotionEvent.ACTION_POINTER_DOWN); touch(MotionEvent.ACTION_UP); focus(focused) },
            "a tap that opened a dialog" to { tap(focus = focused); view.onWindowFocusChanged(false); view.onWindowFocusChanged(true) },
        )
        for ((name, touch) in taps) {
            val tab = Returned().arriveWithoutText { touch(this); later(600) }
            tab.later(600)
            tab.expect(1, "The page had received $name")
        }
    }

    /** Gecko takes no input for a document before it has drawn it, and it names the document's address long before that. */
    private fun tapsBeforeThePageDoNotCount() {
        val tab = Returned()
        tab.tap()
        tab.view.dispatchKeyEvent(KeyEvent())
        tab.session.start(FORM)
        tab.tap(300f, 300f)
        tab.session.collectGarbage()
        tab.session.location(FORM)
        tab.rest()
        tab.expect(2, "Nothing had reached the page")
        // What reaches the page counts, also when the finger was already down.
        Returned().run {
            touch(MotionEvent.ACTION_DOWN)
            arriveWithoutText { touch(MotionEvent.ACTION_UP); later(600) }
            expect(1, "A finger was lifted from the page")
        }
    }

    private fun aTapIsGivenTimeToShowItsEffect() {
        val field = Returned().arriveWithoutText { tap() }
        field.expect(1, "A tap had only just been made")
        field.focus(RESTART_REASON_FOCUS)
        field.later(600)
        field.expect(2, "The tap had put the focus into a field")
        val button = Returned().arriveWithoutText { tap() }
        button.later(600)
        button.later(600)
        button.expect(1, "The tap had done something else")
        val pressed = Returned().arriveWithoutText { touch(MotionEvent.ACTION_DOWN) }
        pressed.expect(1, "A finger was on the page")
        pressed.view.dispatchKeyEvent(KeyEvent())
        pressed.touch(MotionEvent.ACTION_UP)
        pressed.focus(RESTART_REASON_FOCUS)
        pressed.later(600)
        pressed.expect(1, "A key had followed")
        val gone = Returned().arriveWithoutText { tap(focus = RESTART_REASON_FOCUS) }
        val session = gone.session
        gone.page.browserPage.close()
        gone.later(600)
        check(session.restored.size == 1) { "A closed page was restored" }
    }

    private fun aKeyAtTheLastMomentLeavesThePage() {
        val tab = Returned()
        tab.session.heldAnswers = mutableListOf()
        tab.arriveWithoutText()
        tab.session.report()
        // Both questions are out, and the second answer alone decides.
        tab.view.dispatchKeyEvent(KeyEvent())
        tab.session.report()
        tab.expect(1, "A key came before the page was restored")
    }

    private fun onlyTextOfThatPageCounts() {
        Returned(null).run {
            session.heldAnswers = mutableListOf()
            arriveWithoutText().expect(1, "Nothing was saved")
            check(checkNotNull(session.heldAnswers).isEmpty()) { "A page without a saved text was looked at" }
        }
        Returned(EMPTIED).arriveWithoutText().expect(1, "The saved field was empty")
        Returned(TICKED).arriveWithoutText().expect(1, "Only a ticked box was saved")
        Returned(TEXT, FORM, formAddress = OTHER).arriveWithoutText().expect(1, "The saved text was from an earlier page")
        Returned(TEXT, "$FORM#part").arriveWithoutText().expect(2, "The address had a fragment")
        Returned(TEXT, "https://b\u00fccher.invalid/form", formAddress = "https://xn--bcher-kva.invalid/form")
            .arriveWithoutText().expect(2, "The host had a letter outside ASCII")
        // A script that touches the form makes Gecko name an empty text area. That is not the text.
        Returned().arriveWithoutText { session.fields = EMPTIED }.expect(2, "The page itself had touched its form")
        val other = """{"draft":"","notes":"Dear Sir"}"""
        Returned("""{"draft":"half a letter","notes":"Dear Sir"}""").arriveWithoutText { session.fields = other }
            .expect(2, "Only the text that the page always has was there")
        Returned("""{"draft":"Dear Sir, thank you"}""").arriveWithoutText { session.fields = """{"draft":"Dear Sir"}""" }
            .expect(2, "The page had its first text, not the person's")
        Returned("""{"draft":"","notes":"Dear Sir"}""").arriveWithoutText { session.fields = other }
            .expect(1, "The person had typed nothing")
    }

    private fun theTextSurvivesASaveBeforeItIsBack() {
        val soon = Returned()
        soon.session.collectGarbage()
        soon.session.location(FORM)
        check(soon.save().form == TEXT) { "A save before the page was at rest lost the text" }
        val early = Returned()
        early.tap()
        early.view.dispatchKeyEvent(KeyEvent())
        early.session.collectGarbage()
        early.session.start(FORM)
        check(early.save().form == TEXT) { "A tap before the page was there lost the text" }
        val focused = Returned().arriveWithoutText { save(); tap(focus = RESTART_REASON_FOCUS); later(600) }
        check(focused.save().form == TEXT) { "A tap into the empty field lost the text" }
        val kept = Returned()
        kept.session.arrive()
        kept.session.fields = """{"draft":"a new letter"}"""
        check(kept.save().form == """{"draft":"a new letter"}""") { "An old text replaced a new one" }
    }

    private fun whatThePersonEmptiedStaysEmpty() {
        val before = Returned().arriveWithoutText { view.dispatchKeyEvent(KeyEvent()); session.fields = EMPTIED }
        check(before.save().form == EMPTIED && before.asked == 1) { "The text came back into a field that the person had emptied" }
        val after = Returned()
        after.session.arrive()
        after.session.fields = EMPTIED
        check(after.save().form == EMPTIED && after.asked == 1) { "The text came back after it had been removed" }
        val tapped = Returned().arriveWithoutText { save(); tap(); later(600) }
        check(tapped.save().form == GeckoSession.untouchedForm) { "A button may have cleared the form" }
    }

    private fun theKeyboardStillHearsGecko() {
        val tab = Returned()
        tab.focus(RESTART_REASON_FOCUS)
        tab.focus(RESTART_REASON_BLUR)
        check(tab.session.textInput.restarts == 2) { "The keyboard did not hear of the focus" }
    }
}

fun main() = A59RestoredTextTest.runAll()
