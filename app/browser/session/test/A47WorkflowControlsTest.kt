package io.github.mymayankyadav.lemma.browser.journey

import org.junit.Assert.*
import org.junit.Test
import org.lemma.browser.agent.tabs.*
import org.lemma.browser.sample.B56Host
import org.lemma.browser.shell.companion.drive.*

/** Exercise the actual B56 link against the Android guard and an isolated editor. */
class A47WorkflowControlsTest {
    private val fixture = B56Host()
    private val id = "12345678-1234-4123-8123-123456789abc"
    private val owner = fixture.owner
    private val tab = fixture.tab
    private val binding = fixture.binding.copy(expiresAtMillis = 500)
    private var permit: ControlLease? = ControlLease(owner, id, "step", "resource", tab, 1, 0, 1, 600)
    private val controls = WorkflowControls { fixture.clock }
    private val link = DriveWorkflowLink(controls, { fixture.task }, { fixture.clock }, fixture.files::availability)
    private var observe = true
    private val observer = object : DriveObservationHost {
        override val taskId = owner.taskId
        override fun workflowsEnabled() = observe
        override fun current() = fixture.selected.current
        override fun onInvalidated(listener: () -> Unit) = AutoCloseable {}
    }
    private var stopped = 0
    private val opens = mutableListOf<String>()
    private val returns = mutableListOf<() -> Unit>()
    private val registration = controls.attach(fixture, observer, { permit },
        { route, after -> opens += route; returns += after }, { stopped++ })

    init {
        fixture.selected = fixture.selected.copy(runId = id, current = binding)
        fixture.run = checkNotNull(fixture.run).copy(id = id, binding = binding)
    }

    private fun shown() = checkNotNull(link.status())

    @Test fun onlyTheLibraryAndExactOwnerRunAreLinkable() {
        val route = "/life?section=workflows&task=fixture-task&run=$id"
        assertEquals(route, WorkflowRoute.run(owner.taskId, id))
        assertTrue(WorkflowRoute.accepted(route))
        assertTrue(WorkflowRoute.accepted(WorkflowRoute.LIBRARY))
        for (bad in listOf("https://example.invalid$route", "$route&task=fixture-task", "$route#decision",
            "$route&approve=1", "$route&run=$id", route.replace("fixture-task", "a"),
            route.replace("fixture-task", "other%26action"), route.replace(id, "1-2-3-4-5"),
            route.replace("section=workflows", "section=workflows&section=other"), "$route\n")) {
            assertFalse(WorkflowRoute.accepted(bad))
        }
    }

    @Test fun readsRequireSeparatePositiveGatesEvenWithAValidRun() {
        assertNotNull(shown().run)
        observe = false
        assertNull(link.status())
        observe = true
        fixture.enabled = false
        assertNull(link.status())
        fixture.enabled = true
        fixture.available = false
        assertNull(link.status())
        fixture.available = true
        permit = null
        assertNull(link.status())
    }

    @Test fun everyPermissionRevisionAndSelectedBindingIsRechecked() {
        val grant = checkNotNull(permit)
        val wrong = listOf(grant.copy(run = id.reversed()), grant.copy(step = "different"),
            grant.copy(resource = "other"), grant.copy(selectionRevision = 0), grant.copy(version = 2),
            grant.copy(tab = tab.copy(tabVersion = 2)), grant.copy(tab = tab.copy(profile = DriveTabProfile.PRIVATE)),
            grant.copy(expiresAtElapsed = 499), grant.copy(owner = owner.copy(generation = 1)),
            grant.copy(owner = owner.copy(participantId = "other")), grant.copy(owner = owner.copy(sessionRef = "new")))
        for (change in wrong) {
            permit = grant
            val prior = shown()
            permit = change
            assertNull(link.status())
            assertFalse(link.pause(prior))
            assertFalse(link.stop(prior))
            assertFalse(link.open(prior) { fail() })
        }
        assertTrue(fixture.commands.isEmpty() && stopped == 0 && opens.isEmpty())
    }

    @Test fun ownerReturnIsOneShotAndDoesNotRestoreAfterReplacement() {
        var restored = 0
        assertTrue(link.open(shown()) { restored++ })
        assertEquals(listOf(WorkflowRoute.run(owner.taskId, id)), opens)
        repeat(2) { returns.single().invoke() }
        assertEquals(1, restored)
        assertTrue(link.open(shown()) { restored++ })
        registration.close()
        returns.last().invoke()
        assertEquals(1, restored)
    }

    @Test fun pauseAndResumeUseTheExactCurrentVersionOnce() {
        val view = shown()
        assertTrue(link.pause(view))
        assertFalse(link.pause(view))
        fixture.pauseState()
        assertNull(link.status())
        permit = checkNotNull(permit).copy(selectionRevision = 2, version = 2)
        assertFalse(link.resume(view))
        assertTrue(link.resume(shown()))
        assertFalse(link.resume(shown()))
        assertEquals(listOf("pause", "resume"), fixture.commands)
    }

    @Test fun singleNativeStopFencesLateCallbacksAndNeverUsesASecondSigner() {
        val original = shown()
        assertTrue(link.stop(original))
        assertFalse(link.stop(original))
        assertFalse(link.resume(original))
        assertNull(link.status())
        assertEquals(1, stopped)
        assertTrue(fixture.commands.isEmpty())
    }

    @Test fun controllerRetiresAReadOnSessionEnd() {
        val seat = controls.observationHost(owner.taskId)
        assertEquals(binding, seat.current())
        var cancelled = 0
        val token = seat.onInvalidated { cancelled++ }
        repeat(2) { registration.close() }
        assertEquals(1, cancelled)
        assertNull(seat.current())
        assertFalse(seat.workflowsEnabled())
        token.close()
    }

    @Test fun changedStepAndClockCutOffBothControlsAndObservations() {
        val seat = controls.observationHost(owner.taskId)
        val before = shown()
        fixture.clock = 500
        assertNull(seat.current())
        assertNull(link.status())
        assertFalse(link.open(before) { fail() })
        assertFalse(link.pause(before))
    }

    @Test fun missingLocalViewerPreventsResume() {
        fixture.pauseState()
        permit = checkNotNull(permit).copy(selectionRevision = 2, version = 2)
        fixture.run = checkNotNull(fixture.run).copy(file = WorkflowFile("local", "pdf", 3))
        assertEquals(WorkflowFileStatus.UNAVAILABLE, shown().file)
        assertFalse(link.resume(shown()))
    }

    @Test fun optedInPersonalHistoryOnlyAndNoRejectedIdsReachTheEditor() {
        fixture.selected = fixture.selected.copy(ownerMayDraft = true, captureWindow = "capture")
        fixture.historyItems = listOf(fixture.item("second", 3), fixture.item("first", 1),
            fixture.item("private", 4).copy(profile = DriveTabProfile.PRIVATE),
            fixture.item("secret", 5).copy(sensitive = true), fixture.item("old", 6).copy(window = "old"))
        val status = shown()
        assertFalse(link.draft(status, setOf("first", "private")))
        assertTrue(link.draft(status, setOf("second", "first")))
        assertFalse(link.draft(status, setOf("second", "first")))
        assertEquals(listOf(listOf("first", "second")), fixture.drafts)
        assertTrue(fixture.commands.isEmpty())
    }
}
