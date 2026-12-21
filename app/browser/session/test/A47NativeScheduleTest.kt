package io.github.mymayankyadav.lemma.browser.drive.wake

import io.github.mymayankyadav.lemma.browser.drive.workflow.*
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Replay the real synthetic OS-L70 signed due + start reply through the Android admission path. */
class A47NativeScheduleTest {
    private val fixture = JSONObject(File("app/browser/session/test/A47-due-wire.json").readText())
    private val due = fixture.getJSONObject("due")
    private val slot = due.rows("slots").single()
    private val actor = slot.text("participant_ref")
    private val seat = fixture.getJSONObject("seat").run {
        WorkflowSeat(fixture.text("owner"), fixture.text("device"), fixture.text("task"),
            text("browser_session_ref"), number("generation"), text("tab_ref"), text("profile"), number("tab_version"))
    }
    private var wall = fixture.number("now_ms")
    private var clock = 10L
    private var valid = true
    private var stale = false
    private var starts = 0
    private var failed = false
    private val endpoint = object : WorkflowDevicePort {
        override fun signed(operation: String, args: JSONObject, current: () -> Boolean): JSONObject? {
            check(seat.matches(args) && current())
            if (failed) return null
            return when (operation) {
                "workflow_due" -> {
                    check(args.length() == 5)
                    due.copyObject()
                }
                "workflow_schedule_start" -> {
                    val expected = fixture.getJSONObject("selection")
                    check(args.length() == 8 && expected.keys().asSequence().all { args.get(it) == expected.get(it) ||
                        it == "revision" && args.number(it) == expected.number(it) })
                    starts++
                    if (stale) valid = false
                    fixture.getJSONObject("receipt")
                }
                else -> error("Unexpected operation")
            }
        }
        override fun ownerPause(run: String, epoch: Long, version: Long, paused: Boolean, current: () -> Boolean) = error("Pause")
        override fun ownerStop(run: String, epoch: Long) = error("Stop")
    }
    private val source = NativeSchedule(seat, endpoint, { valid && (it == null || it == actor) }, { clock }, { wall })
    private fun ticket() = checkNotNull(source.discover()).tickets.single()

    @Test fun signedEmptyInputOccurrenceAndNeedsInputAreSeparate() {
        val view = checkNotNull(source.discover())
        assertEquals(1, view.needsInput)
        assertEquals(0, view.unsupported)
        assertEquals(1, view.tickets.size)
        val scheduled = view.tickets.single()
        assertEquals(Authorization.CURRENT, source.access(scheduled))
        assertTrue(source.start(scheduled))
        assertEquals(1, starts)
        assertFalse(scheduled.encode().toString().contains(slot.text("input_ref")))
        assertFalse(scheduled.encode().toString().contains(actor))
        assertFalse(source.publicLookup(scheduled))
        assertNull(source.personalGrantAgeMs(scheduled))
    }

    @Test fun activationNeverOptsIntoAlertsAndServiceQuietHoursExpire() {
        due.put("quiet_until_ms", wall + 8_000L)
        ticket()
        assertFalse(source.alertsAllowed())
        source.optIn(true)
        assertTrue(source.alertsAllowed())
        assertEquals(wall + 8_000L, source.quietUntil())
        clock += 60_000L
        assertFalse(source.alertsAllowed())
        due.put("notifications", false)
        ticket()
        assertFalse(source.alertsAllowed())
    }

    @Test fun changedBindingParticipantGrantOrAdmissionCannotStart() {
        val original = ticket()
        for (key in listOf("input_ref", "participant_ref", "binding_id", "policy", "active")) {
            val old = slot.get(key)
            slot.put(key, "changed")
            assertFalse(source.start(original))
            slot.put(key, old)
        }
        slot.put("has_active_run", true)
        assertEquals(Authorization.ACTIVE_RUN, source.access(original))
        assertFalse(source.start(original))
        slot.put("has_active_run", false)
        valid = false
        assertFalse(source.start(original))
        assertEquals(0, starts)
    }

    @Test fun dueIsInclusiveAndMissedWindowsAreNeverStarted() {
        val original = ticket()
        wall = original.due - 1
        assertFalse(source.start(original))
        wall = original.latest
        assertFalse(source.start(original))
        wall = original.due
        assertTrue(source.start(original))
        source.close()
        assertFalse(source.enabled())
        assertFalse(source.start(original))
        assertEquals(1, starts)
    }

    @Test fun unavailableEndpointAndLateReceiptCannotManufactureCompletion() {
        val original = ticket()
        failed = true
        assertEquals(Authorization.OFFLINE, source.access(original))
        assertFalse(source.start(original))
        failed = false
        stale = true
        assertFalse(source.start(original))
        assertEquals(1, starts)
        assertFalse(source.start(original))
        assertEquals(1, starts)
    }
}
