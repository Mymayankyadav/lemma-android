package io.github.mymayankyadav.lemma;

import static org.junit.Assert.*;
import org.junit.Test;

/** Run with both blank and configured Canary Life values; never enable the community timer token. */
public final class LifeDistributionIsolationTest {
    @Test public void lifeUsesItsDedicatedConfigurationWhileTimerFirebaseStaysOff() {
        assertEquals("", BuildConfig.FCM_APPLICATION_ID);
        assertEquals("", BuildConfig.FCM_API_KEY);
        assertEquals("", BuildConfig.FCM_PROJECT_ID);
        assertEquals("", BuildConfig.FCM_SENDER_ID);
        assertFalse(PushToken.configured());
        boolean complete = !BuildConfig.LIFE_FCM_APPLICATION_ID.trim().isEmpty()
                && !BuildConfig.LIFE_FCM_API_KEY.trim().isEmpty()
                && !BuildConfig.LIFE_FCM_PROJECT_ID.trim().isEmpty()
                && !BuildConfig.LIFE_FCM_SENDER_ID.trim().isEmpty();
        assertEquals(complete, CanaryLifeRuntime.lifeConfigured());
    }
}
