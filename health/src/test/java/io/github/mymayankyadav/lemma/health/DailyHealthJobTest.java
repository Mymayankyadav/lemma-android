package io.github.mymayankyadav.lemma.health;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public final class DailyHealthJobTest {
    private static final String OWNER = "owner";
    private boolean commitAvailable = true;
    private final SharedPreferences preferences = HealthConsentTest.preferences(() -> commitAvailable);
    private HealthConsent consent = new HealthConsent(preferences, OWNER);
    private final List<LocalDate> writes = new ArrayList<>();
    private final Map<LocalDate, HealthHost.Day> server = new HashMap<>();
    private final Map<Instant, HealthSync.Totals> available = new HashMap<>();
    private final List<Instant> readStarts = new ArrayList<>();
    private boolean backgroundGranted = true;
    private boolean writerAvailable = true;
    private boolean receiptAvailable = true;
    private int reads;
    private final HealthHost host = new HealthHost() {
        @Override public String healthOwnerId() { return OWNER; }

        @Override public void upsertHealthDay(String ownerId, Day row) throws IOException {
            assertEquals(OWNER, ownerId);
            if (!writerAvailable) throw new IOException("Writer unavailable");
            writes.add(row.day());
            server.put(row.day(), row);
            if (!receiptAvailable) throw new IOException("Receipt unavailable");
        }
    };
    private final HealthSync.Source source = new HealthSync.Source() {
        @Override public HealthSync.Access access() {
            return new HealthSync.Access(true, true, backgroundGranted);
        }

        @Override public HealthSync.Totals aggregate(Instant start, Instant end) {
            reads++;
            readStarts.add(start);
            return available.getOrDefault(start, new HealthSync.Totals(42L, null, null));
        }
    };

    @Test public void resumesWithinTheWriterWindowWhenBackgroundPermissionIsRestored() {
        String epoch = enableBackground();
        LocalDate pending = consent.pendingDay(epoch);
        LocalDate today = pending.plusDays(37);
        LocalDate oldest = today.minusDays(30);
        backgroundGranted = false;
        assertFalse(run(epoch, today));
        assertEquals(0, reads);
        assertEquals(oldest, consent.pendingDay(epoch));

        backgroundGranted = true;
        assertTrue(run(epoch, today));
        assertEquals(7, writes.size());
        assertEquals(oldest, writes.get(0));
        assertEquals(oldest.plusDays(6), writes.get(6));
        assertEquals(oldest.plusDays(7), consent.pendingDay(epoch));
    }

    @Test public void unsuccessfulWriteRemainsPendingForTheNextRun() {
        String epoch = enableBackground();
        LocalDate pending = consent.pendingDay(epoch);
        LocalDate today = pending.plusDays(1);
        writerAvailable = false;
        assertTrue(run(epoch, today));
        assertEquals(pending, consent.pendingDay(epoch));
        assertTrue(writes.isEmpty());

        writerAvailable = true;
        assertFalse(run(epoch, today));
        assertEquals(List.of(pending), writes);
        assertEquals(today, consent.pendingDay(epoch));
    }

    @Test public void manualSyncKeepsTheBackgroundDaysZoneIncludingAfterBackgroundIsTurnedOff() {
        String epoch = enableBackground();
        LocalDate day = consent.pendingDay(epoch);
        Instant start = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        available.put(start, new HealthSync.Totals(1000L, null, null));
        Clock first = Clock.fixed(day.plusDays(1).atTime(12, 0).toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
        assertFalse(run(epoch, first));
        Clock moved = first.withZone(ZoneOffset.ofHours(1));
        consent = new HealthConsent(preferences, OWNER);
        assertEquals(HealthSync.Result.SYNCED, manual(day, moved));
        assertEquals(Long.valueOf(1000), server.get(day).steps());

        consent.setBackground(false);
        assertFalse(run(epoch, moved));
        assertEquals(HealthSync.Result.SYNCED, manual(day, moved));
        assertEquals(Long.valueOf(1000), server.get(day).steps());
        assertEquals(List.of(start, start, start), readStarts);
    }

    @Test public void manualFirstSyncPinsTheSameDayForManualAndBackgroundRetriesAfterTravel() {
        consent.setEnabled(true);
        LocalDate day = LocalDate.now().minusDays(1);
        Instant start = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        available.put(start, new HealthSync.Totals(1000L, null, null));
        Clock first = Clock.fixed(day.plusDays(1).atTime(12, 0).toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
        assertEquals(HealthSync.Result.SYNCED, manual(day, first));
        consent = new HealthConsent(preferences, OWNER);
        Clock moved = first.withZone(ZoneOffset.ofHours(1));
        assertEquals(HealthSync.Result.SYNCED, manual(day, moved));
        consent.setBackground(true);
        String epoch = consent.backgroundEpoch();
        assertEquals(day, consent.pendingDay(epoch));
        assertFalse(run(epoch, moved));
        assertEquals(List.of(start, start, start), readStarts);
        assertEquals(Long.valueOf(1000), server.get(day).steps());
        assertEquals(day.plusDays(1), consent.pendingDay(epoch));
    }

    @Test public void firstLostReceiptKeepsTheOriginalZoneForManualAndForwardCursorRetries() {
        consent.setEnabled(true);
        LocalDate day = LocalDate.now().minusDays(1);
        Instant start = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        available.put(start, new HealthSync.Totals(1000L, null, null));
        Clock first = Clock.fixed(day.plusDays(1).atTime(0, 15).toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
        receiptAvailable = false;
        assertEquals(HealthSync.Result.RETRY, manual(day, first));
        assertEquals(Long.valueOf(1000), server.get(day).steps());
        consent = new HealthConsent(preferences, OWNER);
        Clock moved = first.withZone(ZoneOffset.ofHours(-12));
        assertEquals(day, LocalDate.now(moved));
        receiptAvailable = true;
        assertEquals(HealthSync.Result.SYNCED, manual(day, moved));
        consent.setBackground(true);
        String epoch = consent.backgroundEpoch();
        receiptAvailable = false;
        assertTrue(DailyHealthJob.hasWork(consent, epoch, moved));
        assertTrue(run(epoch, moved));
        assertEquals(day, consent.pendingDay(epoch));
        consent = new HealthConsent(preferences, OWNER);
        receiptAvailable = true;
        assertFalse(run(epoch, moved));
        assertEquals(List.of(start, start, start, start), readStarts);
        assertEquals(Long.valueOf(1000), server.get(day).steps());
        assertEquals(day.plusDays(1), consent.pendingDay(epoch));
    }

    @Test public void failedZoneCommitBlocksUploadEvenWhenPreferencesExposeTheValueInMemory() {
        consent.setEnabled(true);
        LocalDate day = LocalDate.now().minusDays(1);
        Clock first = Clock.fixed(day.plusDays(1).atTime(12, 0).toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
        commitAvailable = false;
        assertEquals(HealthSync.Result.RETRY, manual(day, first));
        assertEquals(HealthSync.Result.RETRY, manual(day, first.withZone(ZoneOffset.ofHours(1))));
        assertTrue(readStarts.isEmpty());
        assertTrue(writes.isEmpty());
        commitAvailable = true;
        assertEquals(HealthSync.Result.SYNCED, manual(day, first.withZone(ZoneOffset.ofHours(1))));
        assertEquals(List.of(day.atStartOfDay(ZoneOffset.UTC).toInstant()), readStarts);
    }

    @Test public void midnightCannotTurnAnUnreservedManualDateIntoAnUpload() {
        consent.setEnabled(true);
        LocalDate day = LocalDate.now().minusDays(1);
        Instant midnight = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        AtomicInteger samples = new AtomicInteger();
        Clock crossingMidnight = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) {
                assertEquals(ZoneOffset.UTC, zone);
                return this;
            }
            @Override public Instant instant() {
                return samples.getAndIncrement() < 2 ? midnight.minusSeconds(1) : midnight;
            }
        };
        assertEquals(HealthSync.Result.UNFINISHED_DAY, manual(day, crossingMidnight));
        assertTrue(readStarts.isEmpty());
        assertTrue(writes.isEmpty());
        assertFalse(preferences.getAll().keySet().stream().anyMatch(key -> key.startsWith("dayZone.")));
        assertEquals(HealthSync.Result.SYNCED, manual(day, Clock.fixed(midnight, ZoneOffset.UTC)));
        assertEquals(List.of(day), writes);
        assertTrue(preferences.getAll().keySet().stream().anyMatch(key -> key.startsWith("dayZone.")));
    }

    @Test public void anOlderManualSnapshotCannotOverwriteTheLaterBackgroundSnapshot() throws Exception {
        assertConcurrentSnapshots(true);
    }

    @Test public void anOlderBackgroundSnapshotCannotOverwriteTheLaterManualSnapshot() throws Exception {
        assertConcurrentSnapshots(false);
    }

    private void assertConcurrentSnapshots(boolean olderIsManual) throws Exception {
        String epoch = enableBackground();
        String manualEpoch = consent.enabledEpoch();
        LocalDate day = consent.pendingDay(epoch);
        Clock now = Clock.fixed(day.plusDays(30).atTime(23, 55).toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
        Map<LocalDate, HealthHost.Day> stored = new ConcurrentHashMap<>();
        CountDownLatch olderRead = new CountDownLatch(1);
        CountDownLatch allowOlderUpload = new CountDownLatch(1);
        CountDownLatch newerFinished = new CountDownLatch(1);
        HealthHost concurrentHost = new HealthHost() {
            @Override public String healthOwnerId() { return OWNER; }
            @Override public void upsertHealthDay(String owner, Day row) {
                assertEquals(OWNER, owner);
                stored.put(row.day(), row);
            }
        };
        class SnapshotSource implements HealthSync.Source {
            private final int minutes;
            private int checks;
            SnapshotSource(int minutes) { this.minutes = minutes; }
            @Override public HealthSync.Access access() throws InterruptedException {
                if (++checks == 2 && minutes == 420) {
                    olderRead.countDown();
                    assertTrue(allowOlderUpload.await(5, TimeUnit.SECONDS));
                }
                return new HealthSync.Access(true, true, true);
            }
            @Override public HealthSync.Totals aggregate(Instant start, Instant end) {
                return totals(minutes);
            }
        }
        HealthSync manualSync = new HealthSync(concurrentHost, new SnapshotSource(olderIsManual ? 420 : 510),
            () -> manualEpoch.equals(consent.enabledEpoch()));
        HealthSync backgroundSync = new HealthSync(concurrentHost, new SnapshotSource(olderIsManual ? 510 : 420),
            () -> epoch.equals(consent.backgroundEpoch()));
        FutureTask<Object> manualAttempt = new FutureTask<>(() ->
            manualSync.syncManual(OWNER, day, consent, manualEpoch, now));
        FutureTask<Object> backgroundAttempt = new FutureTask<>(() ->
            DailyHealthJob.syncPendingDays(OWNER, epoch, consent, backgroundSync, now));
        FutureTask<Object> older = olderIsManual ? manualAttempt : backgroundAttempt;
        FutureTask<Object> newer = olderIsManual ? backgroundAttempt : manualAttempt;
        Thread olderWorker = new Thread(older);
        Thread newerWorker = new Thread(() -> {
            try { newer.run(); }
            finally { newerFinished.countDown(); }
        });
        olderWorker.start();
        try {
            assertTrue(olderRead.await(5, TimeUnit.SECONDS));
            newerWorker.start();
            // Let the competing operation either finish (the old race) or wait for the older
            // read/write transaction. Only then release the deliberately delayed old snapshot.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (newerFinished.getCount() != 0 && newerWorker.getState() != Thread.State.BLOCKED
                    && System.nanoTime() < deadline) {
                newerFinished.await(10, TimeUnit.MILLISECONDS);
            }
            assertTrue(newerFinished.getCount() == 0 || newerWorker.getState() == Thread.State.BLOCKED);
            allowOlderUpload.countDown();
            older.get(5, TimeUnit.SECONDS);
            newer.get(5, TimeUnit.SECONDS);
            assertEquals(HealthSync.Result.SYNCED, manualAttempt.get());
            assertEquals(Integer.valueOf(510), stored.get(day).sleepMinutes());
            Clock expired = Clock.offset(now, Duration.ofMinutes(10));
            assertFalse(consent.acknowledgedDays(epoch, LocalDate.now(expired)).containsKey(day));
            DailyHealthJob.syncPendingDays(OWNER, epoch, consent, backgroundSync, expired);
            assertEquals(Integer.valueOf(510), stored.get(day).sleepMinutes());
        } finally {
            allowOlderUpload.countDown();
            olderWorker.join(5000);
            newerWorker.join(5000);
        }
    }

    @Test public void lateSleepReplacesAMissingValueAfterSameDayProcessRecreation() {
        assertLateSleepRefresh(null);
    }

    @Test public void anotherLateSleepSessionUpdatesAnAlreadyNonemptyDay() {
        assertLateSleepRefresh(420);
    }

    private void assertLateSleepRefresh(Integer initialMinutes) {
        String epoch = enableBackground();
        LocalDate day = consent.pendingDay(epoch);
        Instant start = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        available.put(start, totals(initialMinutes));
        Clock early = Clock.fixed(day.plusDays(1).atTime(0, 15).toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
        assertFalse(run(epoch, early));
        assertEquals(initialMinutes, server.get(day).sleepMinutes());
        assertEquals(day.plusDays(1), consent.pendingDay(epoch));
        assertEquals(1, readStarts.size());

        consent = new HealthConsent(preferences, OWNER);
        assertTrue(DailyHealthJob.hasWork(consent, epoch, early));
        assertFalse(run(epoch, early));
        assertEquals(initialMinutes, server.get(day).sleepMinutes());
        int completedMinutes = (initialMinutes == null ? 0 : initialMinutes) + 90;
        available.put(start, totals(completedMinutes));
        Clock afterWake = Clock.offset(early, Duration.ofHours(8));
        assertFalse(run(epoch, afterWake));
        assertEquals(Integer.valueOf(completedMinutes), server.get(day).sleepMinutes());
        assertEquals(day.plusDays(1), consent.pendingDay(epoch));

        assertFalse(run(epoch, Clock.offset(early, Duration.ofDays(1))));
        assertEquals(Integer.valueOf(completedMinutes), server.get(day).sleepMinutes());
        assertEquals(day.plusDays(2), consent.pendingDay(epoch));
        assertEquals(2, server.size());
    }

    @Test public void delayedCorrectionKeepsTheAcknowledgedDaysZoneAfterAWeekWithoutUploads() {
        String epoch = enableBackground();
        LocalDate day = consent.pendingDay(epoch);
        Instant start = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        available.put(start, totals(420));
        assertFalse(run(epoch, day.plusDays(1)));
        available.put(start, totals(510));
        writerAvailable = false;
        assertTrue(run(epoch, day.plusDays(2)));
        consent = new HealthConsent(preferences, OWNER);
        writerAvailable = true;
        readStarts.clear();
        ZoneId moved = ZoneOffset.ofHours(-1);
        Clock renewed = Clock.fixed(day.plusDays(8).atTime(8, 30).toInstant(ZoneOffset.UTC), moved);
        assertFalse(run(epoch, renewed));
        assertEquals(Integer.valueOf(510), server.get(day).sleepMinutes());
        assertTrue(readStarts.contains(start));
        assertFalse(readStarts.contains(day.atStartOfDay(moved).toInstant()));
        assertEquals(day.plusDays(8), consent.pendingDay(epoch));
    }

    @Test public void refreshUsesSavedZoneEvenWhenTravelMakesTheDateLookUnfinishedLocally() {
        String epoch = enableBackground();
        LocalDate day = consent.pendingDay(epoch);
        Instant start = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        available.put(start, totals(420));
        Clock first = Clock.fixed(day.plusDays(1).atTime(0, 15).toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
        assertFalse(run(epoch, first));
        available.put(start, totals(510));
        Clock moved = Clock.offset(first, Duration.ofHours(8)).withZone(ZoneOffset.ofHours(-12));
        assertEquals(day, LocalDate.now(moved));
        assertTrue(DailyHealthJob.hasWork(consent, epoch, moved));
        assertFalse(run(epoch, moved));
        assertEquals(Integer.valueOf(510), server.get(day).sleepMinutes());
        assertEquals(day.plusDays(1), consent.pendingDay(epoch));
    }

    @Test public void aLostCorrectionReceiptRemainsRetryableEvenIfTheSourceReturnsToItsOldTotal() {
        String epoch = enableBackground();
        LocalDate day = consent.pendingDay(epoch);
        Instant start = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        available.put(start, totals(420));
        assertFalse(run(epoch, day.plusDays(1)));
        available.put(start, totals(510));
        receiptAvailable = false;
        assertTrue(run(epoch, day.plusDays(1)));
        assertEquals(Integer.valueOf(510), server.get(day).sleepMinutes());
        assertEquals(day.plusDays(1), consent.pendingDay(epoch));
        consent = new HealthConsent(preferences, OWNER);
        available.put(start, totals(420));
        receiptAvailable = true;
        assertFalse(run(epoch, day.plusDays(1)));
        assertEquals(Integer.valueOf(420), server.get(day).sleepMinutes());
        assertTrue(DailyHealthJob.hasWork(consent, epoch,
            Clock.fixed(day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)));
    }

    @Test public void revokedBackgroundPermissionBlocksRefreshWithoutLosingItsAcknowledgedDate() {
        String epoch = enableBackground();
        LocalDate day = consent.pendingDay(epoch);
        Instant start = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        available.put(start, totals(420));
        assertFalse(run(epoch, day.plusDays(1)));
        int previousReads = reads;
        available.put(start, totals(510));
        backgroundGranted = false;
        assertFalse(run(epoch, day.plusDays(1)));
        assertEquals(previousReads, reads);
        assertEquals(Integer.valueOf(420), server.get(day).sleepMinutes());
        backgroundGranted = true;
        assertFalse(run(epoch, day.plusDays(1)));
        assertEquals(Integer.valueOf(510), server.get(day).sleepMinutes());

        consent.setEnabled(false);
        previousReads = reads;
        assertFalse(run(epoch, day.plusDays(1)));
        assertEquals(previousReads, reads);
        assertTrue(consent.acknowledgedDays(epoch, day.plusDays(1)).isEmpty());
    }

    private static HealthSync.Totals totals(Integer sleepMinutes) {
        return new HealthSync.Totals(2000L, sleepMinutes == null ? null : Duration.ofMinutes(sleepMinutes),
            Duration.ofMinutes(25));
    }

    private String enableBackground() {
        consent.setEnabled(true);
        consent.setBackground(true);
        return consent.backgroundEpoch();
    }

    private boolean run(String epoch, LocalDate today) {
        Clock clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC);
        return run(epoch, clock);
    }

    private boolean run(String epoch, Clock clock) {
        HealthSync sync = new HealthSync(host, source, () -> epoch.equals(consent.backgroundEpoch()));
        return DailyHealthJob.syncPendingDays(OWNER, epoch, consent, sync, clock);
    }

    private HealthSync.Result manual(LocalDate day, Clock clock) {
        String epoch = consent.enabledEpoch();
        HealthSync sync = new HealthSync(host, source, () -> epoch.equals(consent.enabledEpoch()));
        return sync.syncManual(OWNER, day, consent, epoch, clock);
    }
}
