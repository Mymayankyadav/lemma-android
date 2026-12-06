package io.github.mymayankyadav.lemma.health;

import static io.github.mymayankyadav.lemma.health.HealthSync.Result.*;
import static org.junit.Assert.*;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public final class HealthSyncTest {
    private static final ZoneId ZONE = ZoneId.of("America/New_York");
    private static final LocalDate DAY = LocalDate.of(2026, 3, 8);
    private static final LocalDate TODAY = DAY.plusDays(1);

    private final List<HealthHost.Day> rows = new ArrayList<>();
    private String owner = "owner-a";
    private boolean enabled;
    private boolean failWrite;
    private final Fixture source = new Fixture();
    private final HealthHost host = new HealthHost() {
        @Override public String healthOwnerId() { return owner; }

        @Override public void upsertHealthDay(String expectedOwner, Day row) throws IOException {
            assertEquals(owner, expectedOwner);
            if (failWrite) throw new IOException();
            rows.add(row);
        }
    };
    private final HealthSync sync = new HealthSync(host, source, () -> enabled);

    @Test public void offAndDifferentOwnerNeverContactHealthConnect() {
        assertEquals(DISABLED, run(false));
        enabled = true;
        owner = "owner-b";
        assertEquals(DISABLED, run(false));
        assertEquals(0, source.permissionChecks);
        assertEquals(0, source.reads);
        assertTrue(rows.isEmpty());
    }

    @Test public void unavailableAndDeniedNeverReadOrUpload() {
        enabled = true;
        source.access = new HealthSync.Access(false, false, false);
        assertEquals(UNAVAILABLE, run(false));
        source.access = new HealthSync.Access(true, false, false);
        assertEquals(PERMISSION_REQUIRED, run(false));
        source.access = new HealthSync.Access(true, true, false);
        assertEquals(PERMISSION_REQUIRED, run(true));
        assertEquals(0, source.reads);
        assertTrue(rows.isEmpty());
    }

    @Test public void healthConnectMetricFixtureWritesOneLocalDayAcrossDst() {
        enabled = true;
        assertEquals(SYNCED, run(false));
        assertEquals(1, source.reads);
        assertEquals(Instant.parse("2026-03-08T05:00:00Z"), source.start);
        assertEquals(Instant.parse("2026-03-09T04:00:00Z"), source.end);
        assertEquals(List.of(new HealthHost.Day(DAY, 8432L, 411, 36)), rows);
    }

    @Test public void healthConnectEnforcesItsGrantDateHistoryBoundaryAndBackgroundIsSeparate() {
        enabled = true;
        LocalDate older = DAY.minusDays(64);
        source.access = new HealthSync.Access(true, true, false);
        source.earliest = older.atStartOfDay(ZONE).toInstant();
        assertEquals(PERMISSION_REQUIRED, sync.sync(owner, older.minusDays(1), TODAY, ZONE, false));
        assertTrue(rows.isEmpty());
        assertEquals(SYNCED, sync.sync(owner, older, TODAY, ZONE, false));
        assertEquals(PERMISSION_REQUIRED, sync.sync(owner, older, TODAY, ZONE, true));
        source.access = new HealthSync.Access(true, true, true);
        assertEquals(SYNCED, run(true));
        assertEquals(List.of(older, DAY), rows.stream().map(HealthHost.Day::day).toList());
    }

    @Test public void skippedLocalDateDoesNotReachHealthConnect() {
        enabled = true;
        LocalDate skipped = LocalDate.of(2011, 12, 30);
        assertEquals(SKIPPED_DATE, sync.sync(owner, skipped, skipped.plusDays(1), ZoneId.of("Pacific/Apia"), false));
        assertEquals(0, source.permissionChecks);
        assertTrue(rows.isEmpty());
    }

    @Test public void deniedDuringReadNeverUploads() {
        enabled = true;
        source.afterRead = () -> source.access = new HealthSync.Access(true, false, false);
        assertEquals(PERMISSION_REQUIRED, run(false));
        assertTrue(rows.isEmpty());
        source.access = new HealthSync.Access(true, true, false);
        source.afterRead = () -> { throw new SecurityException(); };
        assertEquals(PERMISSION_REQUIRED, run(false));
        assertTrue(rows.isEmpty());
    }

    @Test public void turningOffDuringReadDiscardsTheRow() {
        enabled = true;
        source.afterRead = () -> enabled = false;
        assertEquals(DISABLED, run(false));
        assertTrue(rows.isEmpty());
    }

    @Test public void preservesAbsentMetricsAndRetriesAnUnacknowledgedWrite() {
        enabled = true;
        source.totals = new HealthSync.Totals(0L, null, null);
        failWrite = true;
        assertEquals(RETRY, run(false));
        assertTrue(rows.isEmpty());
        failWrite = false;
        assertEquals(SYNCED, run(false));
        assertEquals(List.of(new HealthHost.Day(DAY, 0L, null, null)), rows);
    }

    @Test public void invalidProviderDurationDoesNotCrashOrUpload() {
        enabled = true;
        source.totals = new HealthSync.Totals(8432L, Duration.ofMinutes((long) Integer.MAX_VALUE + 1), null);
        assertEquals(RETRY, run(false));
        assertTrue(rows.isEmpty());
    }

    private HealthSync.Result run(boolean background) {
        return sync.sync("owner-a", DAY, TODAY, ZONE, background);
    }

    private static final class Fixture implements HealthSync.Source {
        HealthSync.Access access = new HealthSync.Access(true, true, false);
        HealthSync.Totals totals = new HealthSync.Totals(8432L, Duration.ofMinutes(411), Duration.ofMinutes(36));
        Runnable afterRead = () -> {};
        int permissionChecks;
        int reads;
        Instant earliest = Instant.MIN;
        Instant start;
        Instant end;

        @Override public HealthSync.Access access() {
            permissionChecks++;
            return access;
        }

        @Override public HealthSync.Totals aggregate(Instant start, Instant end) {
            reads++;
            if (start.isBefore(earliest)) throw new SecurityException();
            this.start = start;
            this.end = end;
            afterRead.run();
            return totals;
        }
    }
}
