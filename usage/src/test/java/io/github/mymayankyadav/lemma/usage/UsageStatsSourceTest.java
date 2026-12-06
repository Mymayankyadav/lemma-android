package io.github.mymayankyadav.lemma.usage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import android.app.usage.UsageEvents;
import org.junit.Test;

public final class UsageStatsSourceTest {
    @Test public void startupAndShutdownHaveDifferentIntervalSemantics() {
        assertEquals(ForegroundUsage.Event.STARTUP, UsageStatsSource.eventType(UsageEvents.Event.DEVICE_STARTUP));
        assertEquals(ForegroundUsage.Event.RESET, UsageStatsSource.eventType(UsageEvents.Event.DEVICE_SHUTDOWN));
        assertEquals(ForegroundUsage.Event.RESUMED, UsageStatsSource.eventType(UsageEvents.Event.ACTIVITY_RESUMED));
        assertEquals(ForegroundUsage.Event.PAUSED, UsageStatsSource.eventType(UsageEvents.Event.ACTIVITY_PAUSED));
        assertEquals(ForegroundUsage.Event.STOPPED, UsageStatsSource.eventType(UsageEvents.Event.ACTIVITY_STOPPED));
        assertNull(UsageStatsSource.eventType(UsageEvents.Event.NONE));
    }
}
