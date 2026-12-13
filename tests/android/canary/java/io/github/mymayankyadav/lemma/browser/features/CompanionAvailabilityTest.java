package io.github.mymayankyadav.lemma.browser.features;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** A34 · when attaching a chat cannot start, the owner is told why and what to do. */
public final class CompanionAvailabilityTest {
    @Test public void theLivePathNeedsSdk30AccountServicesAndSignIn() {
        assertEquals(CompanionAvailability.READY, CompanionAvailability.of(34, true, true, true, true));
        assertEquals(CompanionAvailability.ANDROID_TOO_OLD, CompanionAvailability.of(29, true, true, true, true));
        assertEquals(CompanionAvailability.NOT_STARTED, CompanionAvailability.of(34, true, false, true, true));
        assertEquals(CompanionAvailability.NOT_STARTED, CompanionAvailability.of(34, true, true, false, false));
        assertEquals(CompanionAvailability.NOT_STARTED, CompanionAvailability.of(34, false, true, true, true));
        assertEquals(CompanionAvailability.NOT_SIGNED_IN, CompanionAvailability.of(34, true, true, true, false));
    }

    @Test public void everyStateTellsTheOwnerWhatToDo() {
        for (CompanionAvailability state : CompanionAvailability.values()) {
            String message = CompanionAvailability.attachMessage(state);
            assertTrue(state + " has no message", message.length() > 20);
            assertNotEquals("Could not send your question.", message);
        }
        assertTrue(CompanionAvailability.attachMessage(CompanionAvailability.NOT_SIGNED_IN).contains("Sign in"));
        assertTrue(CompanionAvailability.attachMessage(CompanionAvailability.ANDROID_TOO_OLD).contains("Android 11"));
        assertTrue(CompanionAvailability.attachMessage(CompanionAvailability.ANDROID_TOO_OLD).contains("Ask still opens Claude"));
    }
}
