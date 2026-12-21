package io.github.mymayankyadav.lemma.browser.journey

import org.junit.Assert.*
import org.junit.Test

/** The legacy Kit adapter keeps the landed Drive workflow path; the journey adapter keeps every gate. */
class A47LegacyKitTest {
    @Test fun legacyAdapterDiscoversRunsWithoutJourneyAdmission() {
        assertTrue(WorkflowGates.discovery(legacyKit = true, admitted = false))
        assertTrue(WorkflowGates.admissionCurrent(legacyKit = true, unchanged = false))
    }

    @Test fun journeyAdapterStillNeedsAdmissionEvenWhenItsRuntimeCheckFails() {
        assertFalse(WorkflowGates.discovery(legacyKit = false, admitted = false))
        assertTrue(WorkflowGates.discovery(legacyKit = false, admitted = true))
        assertFalse(WorkflowGates.admissionCurrent(legacyKit = false, unchanged = false))
        assertTrue(WorkflowGates.admissionCurrent(legacyKit = false, unchanged = true))
    }

    @Test fun legacyAdapterBindsARunWithoutNativeControlsAndAddsNoSchedule() {
        val stand = WorkflowGates.withoutControls(legacyKit = true)
        assertNotNull(stand)
        stand!!.close()
        assertFalse(WorkflowGates.schedules(legacyKit = true))
        assertFalse(WorkflowGates.sharedCompanion(legacyKit = true))
    }

    @Test fun journeyAdapterRefusesARunWithoutControlsAndKeepsSchedules() {
        assertNull(WorkflowGates.withoutControls(legacyKit = false))
        assertTrue(WorkflowGates.schedules(legacyKit = false))
        assertTrue(WorkflowGates.sharedCompanion(legacyKit = false))
    }
}
