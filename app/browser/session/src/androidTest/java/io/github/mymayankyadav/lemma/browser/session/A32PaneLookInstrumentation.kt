package io.github.mymayankyadav.lemma.browser.session

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Attach
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Gateway
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Pause
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Setup
import io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.Started
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Lease
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Outcome
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Permit
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Recipient
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

/**
 * A32 · the session pane in the v12 look, on a real Android pane with a fixture gateway: no pane at rest, the v12
 * sheet for setup and a session, the notifications line only in setup, the button styles, night mode, and turning
 * the look off and on again while the pane is open.
 */
object A32PaneLookInstrumentation {
    private const val NOTICE = "Notifications are unavailable in this build. You can still start here."

    @JvmStatic fun run(instrumentation: Instrumentation) {
        nightFollowsTheApp(instrumentation)
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, FixtureActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as FixtureActivity
        try {
            val pane = activity.pane
            await(instrumentation, "The fixture pane did not become focused and unlocked") { pane.visibleAndUnlocked() }
            atRest(instrumentation, pane, "The v12 pane took space before any setup")
            setupAndSession(instrumentation, activity, pane)
            stopEndsTheSession(instrumentation, activity, pane)
            switchingTheLook(instrumentation, pane)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
    }

    private fun nightFollowsTheApp(instrumentation: Instrumentation) {
        val context = instrumentation.targetContext
        fun mode(night: Int) = context.createConfigurationContext(Configuration(context.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
        })
        check(V12PaneLook.palette(mode(Configuration.UI_MODE_NIGHT_YES)) == V12PaneLook.NIGHT) { "Night mode kept the day colours" }
        check(V12PaneLook.palette(mode(Configuration.UI_MODE_NIGHT_NO)) == V12PaneLook.DAY) { "Day mode drew the night colours" }
        check(V12PaneLook.NIGHT.accent() == 0xFFD885A2.toInt() && V12PaneLook.DAY.accent() == 0xFFA8476D.toInt()) {
            "The pane's accent is not B42's"
        }
    }

    private fun setupAndSession(instrumentation: Instrumentation, activity: FixtureActivity, pane: BrowserSessionPane) {
        val colors = V12PaneLook.palette(activity)
        instrumentation.runOnMainSync {
            check(pane.launchAvailable()) { "The resting pane did not offer setup" }
            pane.startSetup(Mode.WATCH)
            check(!pane.launchAvailable()) { "The pane offered a second setup while one is open" }
            check(label(pane, "Watch with Claude") != null) { "The Menu entry did not open the Watch setup" }
            check(label(pane, "Let Claude drive") == null) { "The v12 pane still shows the Drive button" }
            val notice = checkNotNull(label(pane, NOTICE)) { "The setup form has no notifications line" }
            check(notice.parent !== pane) { "The notifications line is outside the setup form" }
        }
        val form = awaitSheet(instrumentation, pane, colors)
        instrumentation.runOnMainSync {
            val heading = checkNotNull(label(pane, "Watch with Claude"))
            check(heading.textSize >= sp(pane, 18f) - 0.5f) { "The setup title is under 18" }
            check(form.paddingLeft == 0) { "The setup form keeps its own inset inside the sheet" }
            primary(checkNotNull(label(pane, "Start")) as Button, colors)
            outline(checkNotNull(label(pane, "Cancel")) as Button, colors)
            val task = checkNotNull(find(pane, EditText::class.java) { it.isShown }) { "The setup form has no task" }
            task.setText("Read the fixture page")
            activity.next = Started(Permit(Mode.WATCH, UUID.randomUUID(), null, null, 7, Instant.now().plusSeconds(850)),
                Attach("LMA-123", "fixture-attach", Instant.now().plusSeconds(250)))
            checkNotNull(label(pane, "Start")).performClick()
        }
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync {
            check(activity.starts == 1 && activity.submitted?.mode() == Mode.WATCH) { "Start did not reach the gateway" }
            check(label(pane, "Claude is watching") != null) { "The session did not become active" }
            check(label(pane, NOTICE) == null) { "The notifications line showed outside setup" }
            tonal(checkNotNull(label(pane, "Stop")) as Button, colors)
            tonal(checkNotNull(label(pane, "Open Claude")) as Button, colors)
            outline(checkNotNull(label(pane, "Copy")) as Button, colors)
            check(!pane.launchAvailable()) { "The pane offered setup during a session" }
        }
        awaitSheet(instrumentation, pane, colors)
        instrumentation.runOnMainSync { pane.ownerTookOver() }
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync {
            check(label(pane, "You are driving") != null) { "Taking over did not pause the session" }
            primary(checkNotNull(label(pane, "Give back to Claude")) as Button, colors)
            tonal(checkNotNull(label(pane, "Stop")) as Button, colors)
        }
        awaitSheet(instrumentation, pane, colors)
        instrumentation.runOnMainSync { pane.sessionEnded() }
        atRest(instrumentation, pane, "The v12 pane stayed after the session ended")
    }

    private fun stopEndsTheSession(instrumentation: Instrumentation, activity: FixtureActivity, pane: BrowserSessionPane) {
        instrumentation.runOnMainSync {
            pane.startSetup(Mode.DRIVE)
            check(label(pane, "Let Claude drive") != null) { "The Menu entry did not open the Drive setup" }
            checkNotNull(find(pane, EditText::class.java) { it.isShown }).setText("Compare the fixture catalogue")
            activity.next = Started(Permit(Mode.DRIVE, UUID.randomUUID(), null, null, 7, Instant.now().plusSeconds(850)),
                Attach("LMA-456", "fixture-drive", Instant.now().plusSeconds(250)))
            checkNotNull(label(pane, "Start")).performClick()
        }
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync {
            check(label(pane, "Claude is driving") != null) { "The Drive session did not become active" }
            checkNotNull(label(pane, "Stop")).performClick()
            check(activity.stops == 1) { "Stop did not reach the gateway" }
        }
        atRest(instrumentation, pane, "The v12 pane stayed after Stop")
    }

    /** The look can change while the browser is open: the pane redraws in place, with an open form kept. */
    private fun switchingTheLook(instrumentation: Instrumentation, pane: BrowserSessionPane) {
        instrumentation.runOnMainSync {
            pane.setV12Look(false)
            check(label(pane, "Watch with Claude") is Button && label(pane, "Let Claude drive") is Button) {
                "Turning the look off did not bring back the pane's buttons"
            }
            val notice = checkNotNull(label(pane, NOTICE)) { "Turning the look off hid the notifications line" }
            check(notice.parent === pane) { "The earlier look's notifications line moved" }
            check(pane.background == null && pane.paddingTop == 0) { "The earlier look kept the v12 sheet" }
            pane.startSetup(Mode.DRIVE)
            pane.setV12Look(true)
            check(label(pane, "Watch with Claude") == null) { "The v12 look kept the Watch button" }
            check(checkNotNull(label(pane, NOTICE)).parent !== pane) { "The notifications line left the open form" }
        }
        val form = awaitSheet(instrumentation, pane, V12PaneLook.palette(pane.context))
        instrumentation.runOnMainSync {
            check(form.paddingLeft == 0) { "The open form was not redrawn in the v12 look" }
            pane.setV12Look(false)
            val inset = Math.round(16 * pane.resources.displayMetrics.density)
            check(form.paddingLeft == inset && form.paddingTop == inset) { "The open form did not get its inset back" }
            val heading = checkNotNull(label(form, "Let Claude drive")) { "The open form was lost" }
            check(Math.abs(heading.textSize - sp(pane, 18f)) < 0.5f) { "The earlier look's title size changed" }
            val start = checkNotNull(label(pane, "Start")) as Button
            check(start.stateListAnimator != null && start.currentTextColor != V12PaneLook.palette(pane.context).onAccent()) {
                "Start kept the v12 button look"
            }
            check(checkNotNull(label(pane, NOTICE)).parent === pane) { "The notifications line did not return to the pane" }

            // Exercise both exits on the same live form, including a new value before re-entry.
            heading.letterSpacing = .035f
            pane.setLook(true, true)
            check(heading.letterSpacing < 0f) { "Line heading was not styled" }
            pane.setV12Look(true)
            check(heading.letterSpacing == .035f) { "Beta kept the Line heading spacing" }
            heading.letterSpacing = .075f
            pane.setLook(true, true)
            check(heading.letterSpacing < 0f) { "Line heading was not styled on re-entry" }
            pane.setV12Look(false)
            check(heading.letterSpacing == .075f) { "The earlier look lost its latest heading spacing" }
            checkNotNull(label(pane, "Cancel")).performClick()
            pane.setV12Look(true)
        }
        atRest(instrumentation, pane, "Turning the look on again left the pane on screen")
    }

    private fun atRest(instrumentation: Instrumentation, pane: BrowserSessionPane, failure: String) {
        await(instrumentation, failure) {
            !pane.isLayoutRequested && pane.height == 0 && pane.background == null && pane.launchAvailable() &&
                find(pane, TextView::class.java) { it.isShown } == null
        }
    }

    /** The pane is a raised v12 sheet: B42's surface, top corners 24, a 16 inset, text of 14 or more, 44 targets. */
    private fun awaitSheet(instrumentation: Instrumentation, pane: BrowserSessionPane, colors: V12PaneLook.Palette): View {
        await(instrumentation, "The v12 sheet was not laid out") { !pane.isLayoutRequested && pane.height > 0 }
        var form: View? = null
        instrumentation.runOnMainSync {
            val sheet = pane.background as? GradientDrawable ?: error("The pane is not a v12 sheet")
            check(sheet.color?.defaultColor == colors.surface()) { "The sheet is not B42's surface colour" }
            val corners = checkNotNull(sheet.cornerRadii) { "The sheet has no top corners" }
            check(corners[0] == dp(pane, 24).toFloat() && corners[4] == 0f) { "The sheet's corners are not 24 at the top" }
            val inset = dp(pane, 16)
            check(pane.paddingLeft == inset && pane.paddingTop == inset && pane.paddingRight == inset) {
                "The sheet's inset is not 16"
            }
            check(pane.elevation > 0f) { "The sheet is not raised" }
            each(pane) { view ->
                if (view is TextView && view.isShown) {
                    check(view.textSize >= sp(pane, 14f) - 0.5f) { "\"${view.text}\" is under 14" }
                    if (view is Button || view is EditText || view is CompoundButton) {
                        check(view.height >= dp(pane, 44)) { "\"${view.text}\" is under the 44 target" }
                    }
                }
            }
            form = (0 until pane.childCount).map(pane::getChildAt).firstOrNull { it is LinearLayout && it.isShown &&
                (it as LinearLayout).childCount > 0 && it.getChildAt(0) is TextView && it.getChildAt(0).isShown &&
                (it.getChildAt(0) as TextView).textSize >= sp(pane, 18f) - 0.5f } ?: pane
        }
        return checkNotNull(form)
    }

    private fun primary(button: Button, colors: V12PaneLook.Palette) = fill(button, colors.accent(), colors.onAccent(), "filled accent")

    private fun tonal(button: Button, colors: V12PaneLook.Palette) = fill(button, colors.accentSoft(), colors.accentInk(), "tonal")

    private fun outline(button: Button, colors: V12PaneLook.Palette) = fill(button, colors.surface(), colors.text(), "outlined")

    private fun fill(button: Button, fill: Int, ink: Int, kind: String) {
        val shape = (button.background as? RippleDrawable)?.getDrawable(0) as? GradientDrawable
        check(shape?.color?.defaultColor == fill && button.currentTextColor == ink) { "\"${button.text}\" is not the $kind button" }
        check(button.minimumHeight >= dp(button, 44)) { "\"${button.text}\" is under the 44 target" }
    }

    private fun each(view: View, visit: (View) -> Unit) {
        visit(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) each(view.getChildAt(index), visit)
    }

    private fun label(root: View, text: String): TextView? = find(root, TextView::class.java) { it.isShown && text.contentEquals(it.text) }

    private fun <T : View> find(root: View, type: Class<T>, matches: (T) -> Boolean): T? {
        if (type.isInstance(root) && matches(type.cast(root)!!)) return type.cast(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) find(root.getChildAt(index), type, matches)?.let { return it }
        return null
    }

    private fun dp(view: View, value: Int) = Math.round(value * view.resources.displayMetrics.density)

    private fun sp(view: View, value: Float) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, view.resources.displayMetrics)

    private fun await(instrumentation: Instrumentation, failure: String, condition: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 10_000
        while (true) {
            var met = false
            instrumentation.runOnMainSync { met = condition() }
            if (met) return
            check(SystemClock.uptimeMillis() < until) { failure }
            SystemClock.sleep(25)
        }
    }

    /** A disposable browser-like screen: a page above the pane, and a gateway that answers each Start. */
    class FixtureActivity : Activity(), Gateway {
        lateinit var pane: BrowserSessionPane
        var next: Started? = null
        var submitted: Setup? = null
        var starts = 0
        var stops = 0

        override fun onCreate(saved: Bundle?) {
            super.onCreate(saved)
            pane = BrowserSessionPane(this, this, { CompletableFuture.completedFuture(Outcome.refused("denied")) }) { true }
            pane.setNotificationsAvailable(false)
            pane.setV12Look(true)
            setContentView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(View(this@FixtureActivity), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                addView(pane, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            })
        }

        override fun onResume() {
            super.onResume()
            pane.setResumed(true)
        }

        override fun onPause() {
            pane.setResumed(false)
            super.onPause()
        }

        override fun onDestroy() {
            pane.close()
            super.onDestroy()
        }

        override fun onTopResumedActivityChanged(top: Boolean) {
            super.onTopResumedActivityChanged(top)
            pane.setTopResumed(top)
        }

        override fun start(setup: Setup): CompletionStage<Started> {
            starts++
            submitted = setup
            return CompletableFuture.completedFuture(checkNotNull(next))
        }

        override fun resume(paused: Started): CompletionStage<Started> = CompletableFuture.completedFuture(paused)

        override fun approveAttach(session: UUID, reference: String, request: UUID, client: UUID): CompletionStage<UUID> =
            error("Unexpected attach")

        override fun connect(permit: Permit, kit: Recipient): Lease {
            check(next?.permit() == permit) { "Unexpected connection" }
            return object : Lease {
                override fun pause() {}
                override fun close() {}
            }
        }

        override fun pause(session: UUID, reason: Pause) {}

        override fun stop() {
            stops++
        }
    }
}
