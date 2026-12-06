package io.github.mymayankyadav.lemma.usage;

import static io.github.mymayankyadav.lemma.usage.ForegroundUsage.Event.PAUSED;
import static io.github.mymayankyadav.lemma.usage.ForegroundUsage.Event.RESUMED;
import static io.github.mymayankyadav.lemma.usage.ForegroundUsage.Event.RESET;
import static io.github.mymayankyadav.lemma.usage.ForegroundUsage.Event.STOPPED;
import static io.github.mymayankyadav.lemma.usage.ForegroundUsage.Event.STARTUP;
import static org.junit.Assert.assertEquals;

import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public final class ForegroundUsageTest {
    private static final long MINUTE = TimeUnit.MINUTES.toMillis(1);
    private static final String APP = "example.listed";
    private static final String ACTIVITY = "SharedActivity";

    private final ForegroundUsage totals = new ForegroundUsage(0, 60 * MINUTE, Set.of(APP), app -> "maps");

    @Test public void stopEndsTheResumedInstanceAfterAnEarlierPause() {
        totals.accept(0, RESUMED, APP, ACTIVITY);
        totals.accept(5 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(6 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(10 * MINUTE, STOPPED, APP, ACTIVITY);
        assertMinutes(9);
    }

    @Test public void sameClassHandoffKeepsTheNewInstanceActiveUntilItsOwnStop() {
        totals.accept(0, RESUMED, APP, ACTIVITY);
        totals.accept(5 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(6 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(7 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(20 * MINUTE, STOPPED, APP, ACTIVITY);
        assertMinutes(19);
    }

    @Test public void stopAfterResumeLeavesTheOverlappingInstanceActive() {
        totals.accept(0, RESUMED, APP, ACTIVITY);
        totals.accept(3 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(5 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(6 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(10 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(12 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(13 * MINUTE, STOPPED, APP, ACTIVITY);
        assertMinutes(12);
    }

    @Test public void sameClassHandoffUsesPostMidnightEventsWithoutCountingThem() {
        totals.accept(0, RESUMED, APP, ACTIVITY);
        totals.accept(5 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(6 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(7 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(65 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(66 * MINUTE, STOPPED, APP, ACTIVITY);
        assertMinutes(59);
    }

    @Test public void pausedFirstInstanceDoesNotLetItsStopEndAResumedSibling() {
        // Android can start a visible, nonfocused instance paused without a preceding resume.
        totals.accept(MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(2 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(3 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(12 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(13 * MINUTE, STOPPED, APP, ACTIVITY);
        assertMinutes(10);
    }

    @Test public void pausedFirstInstanceCanStillResumeAndStopWithoutASibling() {
        totals.accept(-MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(2 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(3 * MINUTE, STOPPED, APP, ACTIVITY);
        assertMinutes(1);
    }

    @Test public void successivePausedFirstInstancesDoNotLeaveAGhostAfterBothStop() {
        totals.accept(-MINUTE, STARTUP, null, null);
        totals.accept(0, PAUSED, APP, ACTIVITY);
        totals.accept(MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(2 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(3 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(4 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(5 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(6 * MINUTE, STOPPED, APP, ACTIVITY);
        assertMinutes(3);
    }

    @Test public void severalLaterPausedFirstInstancesCanSupplyTheRequiredLiveCount() {
        totals.accept(-MINUTE, STARTUP, null, null);
        totals.accept(0, PAUSED, APP, ACTIVITY);
        totals.accept(MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(2 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(3 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(4 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(5 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(6 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(7 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(8 * MINUTE, STOPPED, APP, ACTIVITY);
        assertMinutes(4);
    }

    @Test public void pausedFirstSiblingKeepsTheResumedInstanceForeground() {
        totals.accept(-MINUTE, RESET, null, null);
        totals.accept(0, RESUMED, APP, ACTIVITY);
        totals.accept(5 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(6 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(10 * MINUTE, STOPPED, APP, ACTIVITY);
        assertMinutes(10);
    }

    @Test public void stopWithoutPauseKeepsThePausedSiblingForItsNextResume() {
        totals.accept(-MINUTE, RESET, null, null);
        totals.accept(0, RESUMED, APP, ACTIVITY);
        totals.accept(3 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(5 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(6 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(8 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(10 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(11 * MINUTE, STOPPED, APP, ACTIVITY);
        assertMinutes(8);
    }

    @Test public void consecutiveStopsKeepAPausedInstanceForItsNextResume() {
        totals.accept(-MINUTE, RESET, null, null);
        totals.accept(0, RESUMED, APP, ACTIVITY);
        totals.accept(MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(2 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(3 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(4 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(5 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(6 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(7 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(8 * MINUTE, STOPPED, APP, ACTIVITY);
        assertMinutes(6);
    }

    @Test public void stoppingAPausedSiblingKeepsTheResumedInstanceNeededByLaterPauses() {
        totals.accept(-MINUTE, STARTUP, null, null);
        totals.accept(0, RESUMED, APP, ACTIVITY);
        totals.accept(MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(2 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(3 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(4 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(5 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(6 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(7 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(8 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(9 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(10 * MINUTE, STOPPED, APP, ACTIVITY);
        assertMinutes(8);
    }

    @Test public void consecutivePausedSiblingStopsPreserveARequiredResumedInstance() {
        totals.accept(-MINUTE, STARTUP, null, null);
        totals.accept(0, RESUMED, APP, ACTIVITY);
        totals.accept(MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(2 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(3 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(4 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(5 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(6 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(7 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(8 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(9 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(10 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(11 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(12 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(13 * MINUTE, STOPPED, APP, ACTIVITY);
        assertMinutes(11);
    }

    @Test public void restartingOneInstanceKeepsItsResumedSiblingForeground() {
        totals.accept(-MINUTE, RESET, null, null);
        totals.accept(0, RESUMED, APP, ACTIVITY);
        totals.accept(MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(2 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(3 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(30 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(31 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(32 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(33 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(34 * MINUTE, STOPPED, APP, ACTIVITY);
        assertMinutes(33);
    }

    @Test public void stopBeforeANewSiblingResumeKeepsTheExistingForegroundSibling() {
        totals.accept(0, RESUMED, APP, ACTIVITY);
        totals.accept(2 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(3 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(4 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(5 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(6 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(7 * MINUTE, STOPPED, APP, ACTIVITY);
        totals.accept(8 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(9 * MINUTE, STOPPED, APP, ACTIVITY);
        assertMinutes(7);
    }

    @Test public void startupDiscardsAnUnclosedPreBootInterval() {
        ForegroundUsage reboot = new ForegroundUsage(0, 180 * MINUTE, Set.of(APP), app -> "maps");
        reboot.accept(10 * MINUTE, RESUMED, APP, ACTIVITY);
        reboot.accept(130 * MINUTE, STARTUP, null, null);
        reboot.accept(140 * MINUTE, RESUMED, APP, ACTIVITY);
        reboot.accept(145 * MINUTE, PAUSED, APP, ACTIVITY);
        reboot.accept(146 * MINUTE, STOPPED, APP, ACTIVITY);
        assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "maps", 5),
            new UsageHost.Row(UsageHost.Dimension.APP, APP, 5)), reboot.finish());
    }

    @Test public void shutdownClosesTheKnownIntervalBeforeTheNextStartup() {
        ForegroundUsage reboot = new ForegroundUsage(0, 180 * MINUTE, Set.of(APP), app -> "maps");
        reboot.accept(10 * MINUTE, RESUMED, APP, ACTIVITY);
        reboot.accept(20 * MINUTE, RESET, null, null);
        reboot.accept(130 * MINUTE, STARTUP, null, null);
        reboot.accept(140 * MINUTE, RESUMED, APP, ACTIVITY);
        reboot.accept(145 * MINUTE, PAUSED, APP, ACTIVITY);
        assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "maps", 15),
            new UsageHost.Row(UsageHost.Dimension.APP, APP, 15)), reboot.finish());
    }

    @Test public void startupKeepsACompletedSiblingWhileDiscardingTheOverlappingOpenOne() {
        totals.accept(5 * MINUTE, RESUMED, APP, "ClosedActivity");
        totals.accept(10 * MINUTE, RESUMED, APP, "UnclosedActivity");
        totals.accept(15 * MINUTE, PAUSED, APP, "ClosedActivity");
        totals.accept(30 * MINUTE, STARTUP, null, null);
        totals.accept(40 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(45 * MINUTE, PAUSED, APP, ACTIVITY);
        assertMinutes(15);
    }

    @Test public void ambiguousSameClassClosingBeforeStartupCountsOnlyTheEstablishedOverlap() {
        totals.accept(10 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(15 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(20 * MINUTE, PAUSED, APP, ACTIVITY);
        totals.accept(30 * MINUTE, STARTUP, null, null);
        totals.accept(40 * MINUTE, RESUMED, APP, ACTIVITY);
        totals.accept(45 * MINUTE, PAUSED, APP, ACTIVITY);
        assertMinutes(10);
    }

    private void assertMinutes(int minutes) {
        assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "maps", minutes),
            new UsageHost.Row(UsageHost.Dimension.APP, APP, minutes)), totals.finish());
    }
}
