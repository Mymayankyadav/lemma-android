package io.github.mymayankyadav.lemma.usage;

import static io.github.mymayankyadav.lemma.usage.ForegroundUsage.Event.*;
import static io.github.mymayankyadav.lemma.usage.UsageSync.Result.*;
import static org.junit.Assert.*;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public final class UsageSyncTest {
    private static final ZoneId ZONE = ZoneId.of("America/New_York");
    private static final LocalDate DAY = LocalDate.of(2026, 11, 1);
    private static final long MINUTE = TimeUnit.MINUTES.toMillis(1);

    private final List<List<UsageHost.Row>> writes = new ArrayList<>();
    private final Fixture source = new Fixture();
    private final List<LocalDate> uploaded = new ArrayList<>();
    private final Pending cursor = new Pending(DAY);
    private String owner = "owner-a";
    private boolean enabled;
    private boolean failWrite;
    private final UsageHost host = new UsageHost() {
        @Override public String usageOwnerId() { return owner; }

        @Override public void upsertUsageDay(String expectedOwner, LocalDate day, List<Row> rows)
            throws IOException {
            assertEquals(owner, expectedOwner);
            if (failWrite) throw new IOException();
            uploaded.add(day);
            writes.add(rows);
        }
    };
    private final UsageSync sync = new UsageSync(host, source, () -> enabled);

    @Test public void offAndMismatchedOwnerAvoidUsageAccessAndEvents() {
        assertEquals(DISABLED, run());
        enabled = true;
        owner = "owner-b";
        assertEquals(DISABLED, run());
        assertEquals(0, source.permissionChecks);
        assertEquals(0, source.reads);
        assertTrue(writes.isEmpty());
    }

    @Test public void deniedPermissionAvoidsUsageEventsAndUpload() {
        enabled = true;
        source.granted = false;
        assertEquals(PERMISSION_REQUIRED, run());
        assertEquals(1, source.permissionChecks);
        assertEquals(0, source.reads);
        assertTrue(writes.isEmpty());
    }

    @Test public void dailyRowsUseTheFullLocalDayAndExcludeUnlistedPackages() {
        enabled = true;
        assertEquals(SYNCED, run());
        assertEquals(1, source.reads);
        assertEquals(Instant.parse("2026-11-01T04:00:00Z").toEpochMilli(), source.start);
        assertEquals(Instant.parse("2026-11-02T05:00:00Z").toEpochMilli(), source.end);
        assertEquals(List.of(List.of(
            new UsageHost.Row(UsageHost.Dimension.CATEGORY, "audio", 7),
            new UsageHost.Row(UsageHost.Dimension.CATEGORY, "social", 16),
            new UsageHost.Row(UsageHost.Dimension.APP, "example.listed", 9),
            new UsageHost.Row(UsageHost.Dimension.APP, "example.unused", 0))), writes);
    }

    @Test public void permissionOrConsentRevokedDuringUsageReadDiscardsRows() {
        enabled = true;
        source.afterRead = () -> source.granted = false;
        assertEquals(PERMISSION_REQUIRED, run());
        source.granted = true;
        source.afterRead = () -> enabled = false;
        assertEquals(DISABLED, run());
        assertTrue(writes.isEmpty());
    }

    @Test public void aCompletedDayWithNoRowsStillReplacesEarlierServerData() {
        enabled = true;
        source.empty = true;

        assertEquals(SYNCED, run());
        assertEquals(List.of(DAY), uploaded);
        assertEquals(List.of(List.of()), writes);
    }

    @Test public void aFull25HourDayFitsTheWriterMinuteLimit() {
        long start = DAY.atStartOfDay(ZONE).toInstant().toEpochMilli();
        long end = DAY.plusDays(1).atStartOfDay(ZONE).toInstant().toEpochMilli();
        ForegroundUsage totals = new ForegroundUsage(start, end, Set.of("example.listed"), app -> "maps");
        totals.accept(start, RESUMED, "example.listed", "Main");

        assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "maps", 1500),
            new UsageHost.Row(UsageHost.Dimension.APP, "example.listed", 1500)), totals.finish());
    }

    @Test public void unavailableEventsAndUnacknowledgedWriteCanRetry() {
        enabled = true;
        source.unavailable = true;
        assertEquals(RETRY, run());
        assertTrue(writes.isEmpty());
        source.unavailable = false;
        failWrite = true;
        assertEquals(RETRY, run());
        assertTrue(writes.isEmpty());
        failWrite = false;
        assertEquals(SYNCED, run());
        assertEquals(1, writes.size());
    }

    @Test public void retryAfterMidnightSendsTheDeferredDayBeforeTheNewCompletedDay() {
        enabled = true;
        failWrite = true;
        assertEquals(RETRY, run());
        assertEquals(DAY, cursor.nextDay());
        assertTrue(uploaded.isEmpty());

        failWrite = false;
        assertEquals(SYNCED, sync.syncPendingDays(owner, DAY.plusDays(2), ZONE, Set.of("example.listed"), cursor));
        assertEquals(List.of(DAY, DAY.plusDays(1)), uploaded);
        assertEquals(DAY.plusDays(2), cursor.nextDay());
        assertEquals(SYNCED, sync.syncPendingDays(owner, DAY.plusDays(2), ZONE, Set.of("example.listed"), cursor));
        assertEquals(2, uploaded.size());
    }

    @Test public void cursorSkipsALocalDateWithNoElapsedTime() {
        enabled = true;
        LocalDate skipped = LocalDate.of(2011, 12, 30);
        cursor.day = skipped;
        assertEquals(SYNCED, sync.syncPendingDays(owner, skipped.plusDays(1), ZoneId.of("Pacific/Apia"),
            Set.of("example.listed"), cursor));
        assertEquals(skipped.plusDays(1), cursor.nextDay());
        assertEquals(0, source.reads);
        assertTrue(writes.isEmpty());
    }

    @Test public void catchUpBeginsWithinTheEventWindow() {
        enabled = true;
        cursor.day = DAY.minusWeeks(3);
        assertEquals(SYNCED, run());
        assertEquals(List.of(DAY.minusDays(2), DAY.minusDays(1), DAY), uploaded);
    }

    @Test public void stopWithoutPauseEndsAnActivityAndKeepsItsForegroundSibling() {
        ForegroundUsage totals = new ForegroundUsage(0, 60 * MINUTE, Set.of("example.listed"), app -> "maps");
        totals.accept(0, RESUMED, "example.listed", "First");
        totals.accept(5 * MINUTE, RESUMED, "example.listed", "Second");
        totals.accept(8 * MINUTE, STOPPED, "example.listed", "First");
        totals.accept(12 * MINUTE, STOPPED, "example.listed", "Second");
        assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "maps", 12),
            new UsageHost.Row(UsageHost.Dimension.APP, "example.listed", 12)), totals.finish());
    }

    @Test public void overlappingInstancesOfTheSameActivityCountOnceUntilBothPause() {
        String app = "example.listed";
        String activity = "SharedActivity";
        ForegroundUsage totals = new ForegroundUsage(0, 60 * MINUTE, Set.of(app), id -> "maps");
        totals.accept(0, RESUMED, app, activity);
        totals.accept(5 * MINUTE, RESUMED, app, activity);
        totals.accept(8 * MINUTE, PAUSED, app, activity);
        totals.accept(9 * MINUTE, STOPPED, app, activity);
        totals.accept(12 * MINUTE, PAUSED, app, activity);
        totals.accept(13 * MINUTE, STOPPED, app, activity);
        assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "maps", 12),
            new UsageHost.Row(UsageHost.Dimension.APP, app, 12)), totals.finish());
    }

    @Test public void sameClassHandoffKeepsTheResumedInstanceActiveWhenThePreviousOneStops() {
        String app = "example.listed";
        String activity = "SharedActivity";
        ForegroundUsage totals = new ForegroundUsage(0, 60 * MINUTE, Set.of(app), id -> "maps");
        totals.accept(0, RESUMED, app, activity);
        totals.accept(5 * MINUTE, PAUSED, app, activity);
        totals.accept(6 * MINUTE, RESUMED, app, activity);
        totals.accept(7 * MINUTE, STOPPED, app, activity);
        totals.accept(20 * MINUTE, PAUSED, app, activity);
        totals.accept(21 * MINUTE, STOPPED, app, activity);
        assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "maps", 19),
            new UsageHost.Row(UsageHost.Dimension.APP, app, 19)), totals.finish());
    }

    private UsageSync.Result run() {
        return sync.syncPendingDays("owner-a", DAY.plusDays(1), ZONE,
            Set.of("example.listed", "example.unused"), cursor);
    }

    private static final class Pending implements UsageSync.Cursor {
        LocalDate day;

        Pending(LocalDate day) {
            this.day = day;
        }

        @Override public LocalDate nextDay() {
            return day;
        }

        @Override public boolean acknowledge(LocalDate expected, LocalDate next) {
            assertEquals(day, expected);
            day = next;
            return true;
        }
    }

    private static final class Fixture implements UsageSync.Source {
        boolean granted = true;
        boolean unavailable;
        boolean empty;
        Runnable afterRead = () -> {};
        int permissionChecks;
        int reads;
        long start;
        long end;

        @Override public boolean hasUsageAccess() {
            permissionChecks++;
            return granted;
        }

        @Override public List<UsageHost.Row> rows(long lookback, long start, long end, Set<String> apps)
            throws IOException {
            reads++;
            if (unavailable) throw new IOException();
            if (empty) return List.of();
            this.start = start;
            this.end = end;
            assertTrue(lookback < start - TimeUnit.HOURS.toMillis(24));
            ForegroundUsage totals = new ForegroundUsage(start, end, apps,
                app -> app.equals("example.player") ? "audio" : "social");
            // Two social apps overlap at midnight. Their category counts elapsed time once.
            totals.accept(start - MINUTE, RESUMED, "example.listed", null);
            totals.accept(start + 4 * MINUTE, RESUMED, "example.other", null);
            totals.accept(start + 6 * MINUTE, SCREEN_OFF, null, null);
            totals.accept(start + 8 * MINUTE, LOCKED, null, null);
            totals.accept(start + 10 * MINUTE, SCREEN_ON, null, null);
            totals.accept(start + 12 * MINUTE, UNLOCKED, null, null);
            totals.accept(start + 15 * MINUTE, PAUSED, "example.listed", null);
            totals.accept(start + 22 * MINUTE, RESET, null, null);
            // The final session crosses midnight and stops at the sought day's end.
            totals.accept(end - 7 * MINUTE, RESUMED, "example.player", null);
            totals.accept(end + 9 * MINUTE, PAUSED, "example.player", null);
            afterRead.run();
            return totals.finish();
        }
    }
}
