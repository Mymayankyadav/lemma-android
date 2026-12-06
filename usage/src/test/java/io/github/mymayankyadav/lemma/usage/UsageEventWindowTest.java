package io.github.mymayankyadav.lemma.usage;

import static io.github.mymayankyadav.lemma.usage.ForegroundUsage.Event.*;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public final class UsageEventWindowTest {
    private static final long MINUTE = TimeUnit.MINUTES.toMillis(1);
    private static final String APP = "example.listed";
    private static final long END = 60 * MINUTE;
    private record Sample(long time, ForegroundUsage.Event kind, String app) {}

    @Test public void realQueryWindowIncludesAvailablePostMidnightLifecycleContext() throws Exception {
        List<Sample> samples = List.of(
            new Sample(0, RESUMED, APP), new Sample(5 * MINUTE, PAUSED, APP),
            new Sample(6 * MINUTE, RESUMED, APP), new Sample(7 * MINUTE, STOPPED, APP),
            new Sample(65 * MINUTE, PAUSED, APP), new Sample(66 * MINUTE, STOPPED, APP),
            new Sample(80 * MINUTE, RESUMED, "example.nextday"),
            new Sample(90 * MINUTE, STOPPED, "example.nextday"));
        UsageSync.Capture captured = UsageEventWindow.collect(-MINUTE, 0, END, Set.of(APP),
            app -> app.equals(APP) ? "maps" : "news", 120 * MINUTE, (from, until, totals) -> {
                assertEquals(-MINUTE, from);
                assertEquals(120 * MINUTE, until);
                for (Sample sample : samples) {
                    if (sample.time() >= from && sample.time() < until) {
                        totals.accept(sample.time(), sample.kind(), sample.app(), "SharedActivity");
                    }
                }
            });
        assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "maps", 59),
            new UsageHost.Row(UsageHost.Dimension.APP, APP, 59)), captured.rows());
        assertTrue(captured.hasHistory());
    }

    @Test public void oldDayQueriesUseAtMostOneAdditionalDayOfContext() throws Exception {
        long day = TimeUnit.DAYS.toMillis(1);
        UsageSync.Capture captured = UsageEventWindow.collect(-MINUTE, 0, END, Set.of(APP),
            app -> "maps", END + 3 * day, (from, until, totals) -> {
                assertEquals(END + day, until);
                totals.accept(0, RESUMED, APP, "Main");
                totals.accept(10 * MINUTE, STOPPED, APP, "Main");
            });
        assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "maps", 10),
            new UsageHost.Row(UsageHost.Dimension.APP, APP, 10)), captured.rows());
        assertTrue(captured.hasHistory());
    }

    @Test public void emptyOrOnlyLaterEventsCannotAttestToTheDaysHistory() throws Exception {
        for (boolean laterEvents : List.of(false, true)) {
            UsageSync.Capture captured = UsageEventWindow.collect(-MINUTE, 0, END, Set.of(APP),
                app -> "maps", END + 3 * MINUTE, (from, until, totals) -> {
                    if (laterEvents) totals.accept(END + MINUTE, RESUMED, APP, "Main");
                });
            assertFalse(captured.hasHistory());
            assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.APP, APP, 0)), captured.rows());
        }
    }

    @Test public void historyFingerprintIgnoresLaterContextButDetectsMissingEarlierEvents() throws Exception {
        String[] fingerprints = new String[3];
        for (int variant = 0; variant < fingerprints.length; variant++) {
            int sample = variant;
            UsageSync.Capture captured = UsageEventWindow.collect(-MINUTE, 0, END, Set.of(APP),
                app -> "maps", END + 3 * MINUTE, (from, until, totals) -> {
                    if (sample != 2) totals.accept(0, RESUMED, APP, "Main");
                    totals.accept(5 * MINUTE, PAUSED, APP, "Main");
                    if (sample == 1) totals.accept(END + MINUTE, STOPPED, APP, "Main");
                });
            assertTrue(captured.hasHistory());
            fingerprints[variant] = captured.historyFingerprint();
            assertTrue(fingerprints[variant].matches("[0-9a-f]{64}"));
        }
        assertEquals(fingerprints[0], fingerprints[1]);
        assertFalse(fingerprints[0].equals(fingerprints[2]));
    }

    @Test public void fingerprintIncludesTheCategoryUsedForTheCountedRows() throws Exception {
        int[] lookups = {0};
        UsageEventWindow.Query events = (from, until, totals) -> {
            totals.accept(0, RESUMED, APP, "Main");
            totals.accept(42 * MINUTE, PAUSED, APP, "Main");
        };
        UsageSync.Capture first = UsageEventWindow.collect(-MINUTE, 0, END, Set.of(APP),
            app -> lookups[0]++ == 0 ? "game" : "other", END + MINUTE, events);
        assertEquals(1, lookups[0]);
        assertEquals(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "game", 42), first.rows().get(0));
        UsageSync.Capture changed = UsageEventWindow.collect(-MINUTE, 0, END, Set.of(APP),
            app -> "other", END + MINUTE, events);
        assertEquals(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "other", 42), changed.rows().get(0));
        assertFalse(first.historyFingerprint().equals(changed.historyFingerprint()));
    }

    @Test public void fingerprintIncludesBothCountedDayBoundaries() throws Exception {
        long[][] boundaries = {{0, END}, {MINUTE, END}, {0, END + MINUTE}};
        String[] fingerprints = new String[boundaries.length];
        for (int i = 0; i < boundaries.length; i++) {
            UsageSync.Capture captured = UsageEventWindow.collect(-MINUTE, boundaries[i][0], boundaries[i][1],
                Set.of(APP), app -> "maps", END + 5 * MINUTE, (from, until, totals) -> {
                    totals.accept(0, RESUMED, APP, "Main");
                    totals.accept(42 * MINUTE, PAUSED, APP, "Main");
                });
            fingerprints[i] = captured.historyFingerprint();
            assertEquals(i == 1 ? 41 : 42, captured.rows().get(0).minutes());
        }
        assertFalse(fingerprints[0].equals(fingerprints[1]));
        assertFalse(fingerprints[0].equals(fingerprints[2]));
    }
    @Test public void laterStartupInvalidatesTheProvisionalTailWithoutChangingPreEndHistory() throws Exception {
        long minute = 60_000L;
        UsageSync.Capture provisional = UsageEventWindow.collect(0, 0, 60 * minute, Set.of("listed"),
            app -> "maps", 61 * minute, (from, until, totals) -> {
                totals.accept(10 * minute, ForegroundUsage.Event.RESUMED, "listed", "Main");
                totals.accept(15 * minute, ForegroundUsage.Event.PAUSED, "listed", "Main");
                totals.accept(20 * minute, ForegroundUsage.Event.RESUMED, "listed", "Main");
            });
        UsageSync.Capture afterStartup = UsageEventWindow.collect(0, 0, 60 * minute, Set.of("listed"),
            app -> "maps", 66 * minute, (from, until, totals) -> {
                totals.accept(10 * minute, ForegroundUsage.Event.RESUMED, "listed", "Main");
                totals.accept(15 * minute, ForegroundUsage.Event.PAUSED, "listed", "Main");
                totals.accept(20 * minute, ForegroundUsage.Event.RESUMED, "listed", "Main");
                totals.accept(65 * minute, ForegroundUsage.Event.STARTUP, null, null);
            });
        assertEquals(provisional.historyFingerprint(), afterStartup.historyFingerprint());
        assertTrue(provisional.hasHistory());
        assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "maps", 45),
            new UsageHost.Row(UsageHost.Dimension.APP, "listed", 45)), provisional.rows());
        assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "maps", 5),
            new UsageHost.Row(UsageHost.Dimension.APP, "listed", 5)), afterStartup.rows());
    }

    @Test public void startupUsesTheSavedFingerprintEncodingSoExistingTotalsCanBeCorrected() {
        ForegroundUsage previous = new ForegroundUsage(0, 180 * 60_000L, Set.of("listed"), app -> "maps");
        ForegroundUsage corrected = new ForegroundUsage(0, 180 * 60_000L, Set.of("listed"), app -> "maps");
        for (ForegroundUsage capture : List.of(previous, corrected)) {
            capture.accept(10 * 60_000L, ForegroundUsage.Event.RESUMED, "listed", "Main");
            capture.accept(130 * 60_000L, capture == previous ? ForegroundUsage.Event.RESET : ForegroundUsage.Event.STARTUP,
                null, null);
            capture.accept(140 * 60_000L, ForegroundUsage.Event.RESUMED, "listed", "Main");
            capture.accept(145 * 60_000L, ForegroundUsage.Event.PAUSED, "listed", "Main");
        }
        assertEquals(previous.historyFingerprint(), corrected.historyFingerprint());
        assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "maps", 125),
            new UsageHost.Row(UsageHost.Dimension.APP, "listed", 125)), previous.finish());
        assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "maps", 5),
            new UsageHost.Row(UsageHost.Dimension.APP, "listed", 5)), corrected.finish());
    }


}
