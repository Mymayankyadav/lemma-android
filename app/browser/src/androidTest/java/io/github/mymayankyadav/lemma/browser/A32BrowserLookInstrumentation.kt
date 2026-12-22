package io.github.mymayankyadav.lemma.browser

import android.app.Instrumentation
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionPane
import org.lemma.browser.shell.ManualTabView
import org.lemma.browser.shell.MenuContext
import org.lemma.browser.shell.MenuIds
import org.lemma.browser.shell.MenuTarget
import org.lemma.browser.shell.omnibox.BrowserChromePreferences

/**
 * A32 · the installed browser with the v12 look on: no Picture in picture button and no pane at rest, the Menu's
 * Picture-in-picture, Watch with Claude and Let Claude drive rows in their place, the pane for setup and a session,
 * and the look switched off and on while the browser is open.
 */
object A32BrowserLookInstrumentation {
    private const val NOTICE = "Notifications are unavailable in this build. You can still start here."
    private const val PICTURE_IN_PICTURE_BUTTON = "Picture in picture"
    private const val TASK = "Read the selected page"
    private val PAGE = MenuContext(MenuTarget.PAGE, false, url = "https://example.invalid/a32")
    private val PRIVATE = PAGE.copy(isPrivate = true)
    private val ROWS = setOf("Picture-in-picture", "Watch with Claude", "Let Claude drive")

    @JvmStatic fun run(instrumentation: Instrumentation) {
        val context = instrumentation.targetContext
        val chrome = BrowserChromePreferences(context)
        BrowserEntryInstrumentation.resetFixturePersonalTabs(context)
        chrome.v12Look = true
        val video = instrumentation.context.assets.open("a26/lecture.mp4").use { it.readBytes() }
        var activity: BrowserActivity? = null
        try {
            activity = instrumentation.startActivitySync(Intent(context, BrowserActivity::class.java)
                .setAction(Intent.ACTION_MAIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as BrowserActivity
            val shell = mounted(instrumentation, activity)
            atRest(instrumentation, activity, "The v12 browser showed the pane or Picture in picture at rest")
            menuRows(instrumentation, activity, shell)
            watchSetup(instrumentation, activity, shell)
            A26MediaLoopback(video).use { fixture ->
                driveSession(instrumentation, activity, shell, fixture)
                switchingTheLook(instrumentation, activity, shell, chrome)
                pictureInPicture(instrumentation, activity, shell)
            }
        } finally {
            activity?.let { opened -> instrumentation.runOnMainSync { opened.finish() } }
            instrumentation.waitForIdleSync()
            chrome.v12Look = false
            BrowserEntryInstrumentation.resetFixturePersonalTabs(context)
        }
    }

    private fun mounted(instrumentation: Instrumentation, activity: BrowserActivity): ManualTabView {
        var shell: ManualTabView? = null
        await(instrumentation, "The v12 browser did not mount its shell and pane") {
            shell = BrowserEntryInstrumentation.find(content(activity), ManualTabView::class.java) { it.isShown }
            shell != null && pane(activity).visibleAndUnlocked()
        }
        return checkNotNull(shell)
    }

    /** At rest the page has no Picture in picture button and the pane takes no space, above the gesture bar. */
    private fun atRest(instrumentation: Instrumentation, activity: BrowserActivity, failure: String) {
        await(instrumentation, failure) {
            val pane = pane(activity)
            !pane.isLayoutRequested && pane.height == 0 && pane.launchAvailable() &&
                label(content(activity), PICTURE_IN_PICTURE_BUTTON) == null &&
                BrowserEntryInstrumentation.find(pane, TextView::class.java) { it.isShown } == null
        }
        instrumentation.runOnMainSync { paneClearsTheGestureBar(pane(activity)) }
    }

    private fun menuRows(instrumentation: Instrumentation, activity: BrowserActivity, shell: ManualTabView) {
        val supported = activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        instrumentation.runOnMainSync {
            val rows = shell.menuRegistry.actions(PAGE).map { it.label }
            check(("Picture-in-picture" in rows) == supported) { "The Menu's Picture-in-picture row does not follow the device" }
            check("Watch with Claude" in rows && "Let Claude drive" in rows) { "The Menu has no Watch or Drive row" }
            check(shell.menuRegistry.actions(PRIVATE).none { it.label in ROWS }) { "A private tab offered a v12 session row" }
            check("Drive tasks" in rows) { "The Menu has no Drive tasks row" }
            check(!shell.menuRegistry.isAvailable(MenuIds.DriveTasks, PRIVATE)) { "A private tab offered Drive tasks" }
            // This fixture has no Life runtime, so the row only says that Drive is not available.
            check(shell.menuRegistry.perform(MenuIds.DriveTasks, PAGE)) { "The Drive tasks row did not run" }
        }
        atRest(instrumentation, activity, "The Drive tasks row changed the browser without Drive")
    }

    private fun watchSetup(instrumentation: Instrumentation, activity: BrowserActivity, shell: ManualTabView) {
        instrumentation.runOnMainSync {
            val pane = pane(activity)
            check(shell.menuRegistry.perform(MenuIds.WatchWithClaude, PAGE)) { "The Watch row did not run" }
            check(label(pane, "Watch with Claude") != null) { "The Watch row did not open the Watch setup" }
            check(label(pane, "Let Claude drive") == null) { "The v12 pane showed the Drive button" }
            val notice = checkNotNull(label(pane, NOTICE)) { "The setup form has no notifications line" }
            check(notice.parent !== pane) { "The notifications line is outside the setup form" }
            check(!shell.menuRegistry.isAvailable(MenuIds.WatchWithClaude, PAGE) &&
                !shell.menuRegistry.isAvailable(MenuIds.LetClaudeDrive, PAGE)) { "The Menu offered a second setup" }
        }
        await(instrumentation, "The Watch setup was not laid out") { !pane(activity).isLayoutRequested && pane(activity).height > 0 }
        instrumentation.runOnMainSync {
            val pane = pane(activity)
            paneClearsTheGestureBar(pane)
            check(pane.background != null) { "The setup is not drawn as a v12 sheet" }
            checkNotNull(label(pane, "Cancel")).performClick()
        }
        atRest(instrumentation, activity, "Cancel left the setup on screen")
        instrumentation.runOnMainSync {
            check(shell.menuRegistry.isAvailable(MenuIds.WatchWithClaude, PAGE)) { "The Watch row did not return after Cancel" }
        }
    }

    /** Drive from the Menu, through page selection, to a session that the fixture's missing Life runtime ends. */
    private fun driveSession(instrumentation: Instrumentation, activity: BrowserActivity, shell: ManualTabView,
                             fixture: A26MediaLoopback) {
        instrumentation.runOnMainSync {
            val pane = pane(activity)
            check(shell.menuRegistry.perform(MenuIds.LetClaudeDrive, PAGE)) { "The Drive row did not run" }
            check(label(pane, "Let Claude drive") != null) { "The Drive row did not open the Drive setup" }
            checkNotNull(BrowserEntryInstrumentation.find(pane, EditText::class.java) { it.isShown }).setText(TASK)
            checkNotNull(label(pane, "Start")).performClick()
            check(label(pane, "Open an HTTPS page in this browser") != null) { "Blank-page Start skipped page selection" }
            check(label(pane, NOTICE) == null) { "The notifications line showed outside the setup form" }
        }
        val selected = fixture.address
        BrowserEntryInstrumentation.openFixture(instrumentation, activity, fixture, link(instrumentation, selected)) {
            await(instrumentation, "The browser did not select $selected") {
                BrowserEntryInstrumentation.find(content(activity), ManualTabView::class.java) { true }
                    ?.selectedPersonalTab()?.address == selected
            }
        }
        await(instrumentation, "The selected page did not return to the Drive setup") {
            val pane = pane(activity)
            if (!pane.visibleAndUnlocked()) return@await false
            label(pane, "Continue setup")?.performClick() ?: return@await false
            if (label(pane, TASK) !is EditText) return@await false
            checkNotNull(label(pane, "Start")).performClick()
            // Start reaches the host at once and the gateway's answer is posted, so the session is still starting.
            check(label(pane, "Starting session…") != null && label(pane, "Stop") is Button) {
                "The pane did not show the starting session"
            }
            check(!shell.menuRegistry.isAvailable(MenuIds.LetClaudeDrive, PAGE)) { "The Menu offered setup during a session" }
            true
        }
        // The fixture has no Life runtime: Core answers that Watch and Drive need an update, and the session ends.
        atRest(instrumentation, activity, "The pane stayed after the session ended")
        instrumentation.runOnMainSync {
            check(BrowserEntryInstrumentation.find(content(activity), ManualTabView::class.java) { it.isShown } === shell) {
                "The session's end replaced the personal shell"
            }
            check(shell.menuRegistry.isAvailable(MenuIds.LetClaudeDrive, PAGE)) { "The Drive row did not return" }
        }
    }

    /** The look changes while the browser is open: the host's controls redraw in place, without a reload. */
    private fun switchingTheLook(instrumentation: Instrumentation, activity: BrowserActivity, shell: ManualTabView,
                                 chrome: BrowserChromePreferences) {
        val supported = activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        chrome.v12Look = false
        await(instrumentation, "Turning the look off did not bring back the earlier controls") {
            val pane = pane(activity)
            label(pane, "Watch with Claude") is Button && label(pane, "Let Claude drive") is Button &&
                label(pane, NOTICE)?.parent === pane &&
                (label(content(activity), PICTURE_IN_PICTURE_BUTTON) is Button) == supported &&
                !shell.menuRegistry.isAvailable(MenuIds.WatchWithClaude, PAGE) &&
                !shell.menuRegistry.isAvailable(MenuIds.DriveTasks, PAGE)
        }
        chrome.v12Look = true
        atRest(instrumentation, activity, "Turning the look on again kept the earlier controls")
        instrumentation.runOnMainSync {
            check(!activity.isDestroyed && BrowserEntryInstrumentation.find(content(activity), ManualTabView::class.java) {
                it.isShown
            } === shell) { "Switching the look reloaded the browser" }
            check(shell.menuRegistry.isAvailable(MenuIds.WatchWithClaude, PAGE)) { "The Watch row did not return with the look" }
        }
    }

    /** Last, as it leaves the screen: the row enters picture-in-picture as the page's button did. */
    private fun pictureInPicture(instrumentation: Instrumentation, activity: BrowserActivity, shell: ManualTabView) {
        if (!activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        instrumentation.runOnMainSync {
            check(shell.menuRegistry.perform(MenuIds.PagePictureInPicture, PAGE)) { "The Picture-in-picture row did not run" }
        }
        await(instrumentation, "The Picture-in-picture row did not enter picture-in-picture") { activity.isInPictureInPictureMode }
    }

    /** lemma-android #50: the pane ends above the gesture bar. */
    private fun paneClearsTheGestureBar(pane: View) {
        val insets = pane.rootWindowInsets
        if (Build.VERSION.SDK_INT < 30 || insets == null) return
        val bar = insets.getInsets(WindowInsets.Type.navigationBars()).bottom
        val at = IntArray(2)
        pane.getLocationInWindow(at)
        check(at[1] + pane.height <= pane.rootView.height - bar) { "The session pane sits under the gesture bar" }
    }

    private fun content(activity: BrowserActivity): View = activity.findViewById(android.R.id.content)

    private fun pane(activity: BrowserActivity): BrowserSessionPane =
        checkNotNull(BrowserEntryInstrumentation.find(content(activity), BrowserSessionPane::class.java) { true }) {
            "The browser has no session pane"
        }

    private fun label(root: View, text: String): TextView? =
        BrowserEntryInstrumentation.find(root, TextView::class.java) { it.isShown && text.contentEquals(it.text) }

    private fun link(instrumentation: Instrumentation, address: String) = Intent(Intent.ACTION_VIEW, Uri.parse(address))
        .addCategory(Intent.CATEGORY_BROWSABLE)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        .setPackage(instrumentation.targetContext.packageName)

    private fun await(instrumentation: Instrumentation, failure: String, condition: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 20_000
        while (true) {
            var met = false
            instrumentation.runOnMainSync { met = condition() }
            if (met) return
            check(SystemClock.uptimeMillis() < until) { failure }
            SystemClock.sleep(100)
        }
    }
}
