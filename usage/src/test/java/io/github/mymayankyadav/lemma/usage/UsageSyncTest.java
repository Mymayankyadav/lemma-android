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
    private String owner = "owner-a";
    private boolean enabled;
    private boolean failWrite;
    private final UsageHost host = new UsageHost() {
        @Override public String usageOwnerId() { return owner; }

        @Override public void upsertUsageDay(String expectedOwner, LocalDate day, List<Row> rows)
            throws IOException {
            assertEquals(owner, expectedOwner);
            assertEquals(DAY, day);
            if (failWrite) throw new IOException();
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

    private UsageSync.Result run() {
        return sync.syncYesterday("owner-a", DAY.plusDays(1), ZONE,
            Set.of("example.listed", "example.unused"));
    }

    private static final class Fixture implements UsageSync.Source {
        boolean granted = true;
        boolean unavailable;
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
            this.start = start;
            this.end = end;
            assertTrue(lookback < start - TimeUnit.HOURS.toMillis(24));
            ForegroundUsage totals = new ForegroundUsage(start, end, apps,
                app -> app.equals("example.player") ? "audio" : "social");
            // Two social apps overlap at midnight. Their category counts elapsed time once.
            totals.accept(start - MINUTE, RESUMED, "example.listed");
            totals.accept(start + 4 * MINUTE, RESUMED, "example.other");
            totals.accept(start + 6 * MINUTE, SCREEN_OFF, null);
            totals.accept(start + 8 * MINUTE, LOCKED, null);
            totals.accept(start + 10 * MINUTE, SCREEN_ON, null);
            totals.accept(start + 12 * MINUTE, UNLOCKED, null);
            totals.accept(start + 15 * MINUTE, PAUSED, "example.listed");
            totals.accept(start + 22 * MINUTE, RESET, null);
            // The final session crosses midnight and stops at the sought day's end.
            totals.accept(end - 7 * MINUTE, RESUMED, "example.player");
            totals.accept(end + 9 * MINUTE, PAUSED, "example.player");
            afterRead.run();
            return totals.finish();
        }
    }
}
