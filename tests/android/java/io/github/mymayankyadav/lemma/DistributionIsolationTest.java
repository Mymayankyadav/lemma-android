package io.github.mymayankyadav.lemma;

import static org.junit.Assert.*;

import org.junit.Test;

/** Runs against each flavor's real generated BuildConfig and native action constants. */
public final class DistributionIsolationTest {
    private static final String COMMUNITY = "io.github.mymayankyadav.lemma";

    @Test public void nativeIdentifiersBelongToTheInstalledApplication() {
        String applicationId = BuildConfig.FLAVOR.equals("canary") ? COMMUNITY + ".canary" : COMMUNITY;
        assertEquals(applicationId, BuildConfig.APPLICATION_ID);
        assertEquals(applicationId + ".TIMER", TimerActionReceiver.ACTION);
        assertEquals(applicationId + ".REMINDER", Reminders.ACTION_FIRE);
        assertEquals(applicationId + ".REMINDER_ACTION", Reminders.ACTION_DO);
        assertEquals("condition://" + applicationId + "/study", StudyMode.CONDITION_URI);
        assertNotEquals(TimerActionReceiver.ACTION, Reminders.ACTION_FIRE);
        assertNotEquals(Reminders.ACTION_FIRE, Reminders.ACTION_DO);
    }

    @Test public void canaryCannotStartFirebaseWithCommunityConfiguration() {
        if (!BuildConfig.FLAVOR.equals("canary")) return;
        assertEquals("", BuildConfig.FCM_APPLICATION_ID);
        assertEquals("", BuildConfig.FCM_API_KEY);
        assertEquals("", BuildConfig.FCM_PROJECT_ID);
        assertEquals("", BuildConfig.FCM_SENDER_ID);
        assertFalse(PushToken.configured());
    }
}
