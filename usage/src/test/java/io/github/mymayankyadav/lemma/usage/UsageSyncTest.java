package io.github.mymayankyadav.lemma.usage;

import static io.github.mymayankyadav.lemma.usage.ForegroundUsage.Event.*;
import static io.github.mymayankyadav.lemma.usage.UsageSync.Result.*;
import static org.junit.Assert.*;

import android.content.SharedPreferences;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public final class UsageSyncTest {
    private static final ZoneId ZONE = ZoneId.of("America/New_York");
    private static final LocalDate DAY = LocalDate.of(2026, 11, 1);
    private static final long MINUTE = TimeUnit.MINUTES.toMillis(1);
    private static final String OWNER = "owner-a";
    private static final Set<String> APPS = Set.of("example.listed", "example.unused");

    private final List<List<UsageHost.Row>> writes = new ArrayList<>();
    private final Fixture source = new Fixture();
    private final List<LocalDate> uploaded = new ArrayList<>();
    private final Map<String, Object> persisted = new HashMap<>();
    private SharedPreferences preferences = UsageConsentTest.preferences(persisted);
    private UsageConsent consent = new UsageConsent(preferences, OWNER);
    private String collectionOwner = OWNER;
    private String uploadOwner = OWNER;
    private boolean failWrite;
    private Runnable afterWrite = () -> {};
    private final UsageHost host = new UsageHost() {
        @Override public String usageOwnerId() { return uploadOwner; }

        @Override public String usageCollectionOwnerId() { return collectionOwner; }

        @Override public void upsertUsageDay(String expectedOwner, LocalDate day, List<Row> rows)
            throws IOException {
            assertEquals(uploadOwner, expectedOwner);
            if (failWrite) throw new IOException();
            uploaded.add(day);
            writes.add(rows);
            afterWrite.run();
        }
    };

    @Test public void offAndMismatchedOwnerAvoidUsageAccessAndEvents() {
        enableFrom(DAY);
        UsageSync.PendingDays beforeOptOut = pending();
        consent.setEnabled(false, DAY.plusDays(1));
        assertEquals(DISABLED, sync(DAY.plusDays(1).atTime(12, 0).atZone(ZONE), beforeOptOut));
        enableFrom(DAY);
        collectionOwner = "owner-b";
        assertEquals(DISABLED, run());
        assertEquals(0, source.permissionChecks);
        assertEquals(0, source.reads);
        assertTrue(writes.isEmpty());
    }

    @Test public void deniedPermissionAvoidsUsageEventsAndUpload() {
        enableFrom(DAY);
        source.granted = false;
        assertEquals(PERMISSION_REQUIRED, run());
        assertEquals(1, source.permissionChecks);
        assertEquals(0, source.reads);
        assertTrue(writes.isEmpty());
    }

    @Test public void dailyRowsUseTheFullLocalDayAndExcludeUnlistedPackages() {
        enableFrom(DAY);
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
        enableFrom(DAY);
        source.afterRead = () -> source.granted = false;
        assertEquals(PERMISSION_REQUIRED, run());
        source.granted = true;
        source.afterRead = () -> consent.setEnabled(false, DAY.plusDays(1));
        assertEquals(DISABLED, run());
        assertTrue(writes.isEmpty());
    }

    @Test public void aCompletedDayWithNoRowsStillReplacesEarlierServerData() throws IOException {
        enableFrom(DAY);
        source.empty = true;
        uploadOwner = null;

        assertEquals(SYNCED, run());
        assertEquals(DAY, pending().nextDay());
        assertEquals(List.of(), pending().rows(DAY));
        uploadOwner = OWNER;

        assertEquals(SYNCED, run());
        assertEquals(List.of(DAY), uploaded);
        assertEquals(List.of(List.of()), writes);
        assertEquals(2, source.reads);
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
        enableFrom(DAY);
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
        enableFrom(DAY);
        failWrite = true;
        assertEquals(RETRY, run());
        assertEquals(DAY, pending().nextDay());
        assertTrue(uploaded.isEmpty());

        failWrite = false;
        assertEquals(SYNCED, run(DAY.plusDays(2)));
        assertEquals(List.of(DAY, DAY.plusDays(1)), uploaded);
        assertEquals(DAY.plusDays(2), pending().nextDay());
        assertEquals(SYNCED, run(DAY.plusDays(2)));
        assertEquals(2, uploaded.size());
        assertEquals(5, source.reads);
    }

    @Test public void cursorSkipsALocalDateWithNoElapsedTime() {
        LocalDate skipped = LocalDate.of(2011, 12, 30);
        enableFrom(skipped);
        assertEquals(SYNCED, sync(skipped.plusDays(1).atTime(12, 0).atZone(ZoneId.of("Pacific/Apia")), pending()));
        assertEquals(skipped.plusDays(1), pending().nextDay());
        assertEquals(0, source.reads);
        assertTrue(writes.isEmpty());
    }

    @Test public void catchUpBeginsWithinTheEventWindow() {
        enableFrom(DAY.minusWeeks(3));
        assertEquals(SYNCED, run());
        assertEquals(List.of(DAY.minusDays(2), DAY.minusDays(1), DAY), uploaded);
    }

    @Test public void sevenCompletedDaysSurviveTokenExpiryAndRestartWithRollingEvents() throws IOException {
        enableFrom(DAY);
        uploadOwner = null;
        List<LocalDate> completed = new ArrayList<>();
        for (int days = 1; days <= 7; days++) {
            LocalDate today = DAY.plusDays(days);
            source.oldestEventStart = today.minusDays(3).atStartOfDay(ZONE).toInstant().toEpochMilli();
            assertEquals(SYNCED, run(today));
            completed.add(today.minusDays(1));
            assertEquals(DAY, pending().nextDay());
            assertTrue(uploaded.isEmpty());
            // Recreate both the preferences view and the job's owner-scoped state.
            restart();
        }
        // Refresh each still-queryable day, while retaining dates that leave Android's event window.
        assertEquals(18, source.reads);
        assertEquals(7, persisted.keySet().stream().filter(key -> key.startsWith("pending.")).count());
        assertTrue(persisted.entrySet().stream().filter(entry -> entry.getKey().startsWith("pending."))
            .map(entry -> entry.getValue().toString())
            .allMatch(rows -> !rows.contains("example.other") && !rows.contains("example.player")));

        uploadOwner = OWNER;
        assertEquals(SYNCED, run(DAY.plusDays(7)));
        assertEquals(completed, uploaded);
        assertTrue(writes.stream().allMatch(rows -> rows.size() == 4));
        assertEquals(DAY.plusDays(7), pending().nextDay());
        assertNull(pending().rows(DAY));
        assertEquals(21, source.reads);
        assertFalse(persisted.keySet().stream().anyMatch(key -> key.startsWith("pending.")));
    }

    @Test public void acknowledgmentCannotAdvanceTheCursorIfTheTokenExpiresDuringUpload() throws IOException {
        enableFrom(DAY);
        afterWrite = () -> uploadOwner = null;

        assertEquals(SYNCED, run());
        assertEquals(List.of(DAY), uploaded);
        assertEquals(DAY, pending().nextDay());
        assertNotNull(pending().rows(DAY));

        restart();
        uploadOwner = OWNER;
        afterWrite = () -> {};
        assertEquals(SYNCED, run());
        assertEquals(List.of(DAY, DAY), uploaded);
        assertEquals(DAY.plusDays(1), pending().nextDay());
        assertNull(pending().rows(DAY));
        assertEquals(2, source.reads);
    }

    @Test public void logoutPurgesPendingRowsAndStaleJobsCannotRecreateThem() throws IOException {
        enableFrom(DAY);
        uploadOwner = null;
        assertEquals(SYNCED, run());
        UsageSync.PendingDays signedIn = pending();
        List<UsageHost.Row> saved = signedIn.rows(DAY);
        assertNotNull(saved);

        collectionOwner = null;
        assertTrue(UsageConsent.setCollectionOwner(preferences, null, DAY.plusDays(1)));
        assertNull(signedIn.rows(DAY));
        assertFalse(signedIn.save(DAY, saved, "fixture-history"));
        assertFalse(signedIn.acknowledge(DAY, DAY, saved));

        restart();
        collectionOwner = OWNER;
        uploadOwner = OWNER;
        LocalDate returned = DAY.plusDays(2);
        assertTrue(UsageConsent.setCollectionOwner(preferences, OWNER, returned));
        assertTrue(consent.enabled());
        assertEquals(APPS, consent.apps());
        assertEquals(returned, pending().nextDay());
        assertEquals(SYNCED, run(returned));
        assertTrue(uploaded.isEmpty());
    }

    @Test public void switchingAccountsWhileCollectingDiscardsThePreviousOwnersWork() throws IOException {
        enableFrom(DAY);
        uploadOwner = null;
        assertEquals(SYNCED, run());
        UsageSync.PendingDays first = pending();
        assertNotNull(first.rows(DAY));
        source.afterRead = () -> {
            collectionOwner = "owner-b";
            uploadOwner = collectionOwner;
            UsageConsent.setCollectionOwner(preferences, collectionOwner, DAY.plusDays(2));
        };

        assertEquals(DISABLED, run(DAY.plusDays(2)));
        assertNull(first.rows(DAY));
        assertNull(first.rows(DAY.plusDays(1)));
        assertTrue(uploaded.isEmpty());
        assertFalse(new UsageConsent(preferences, "owner-b").enabled());
    }

    @Test public void optOutAndPermissionRevocationPurgePreviouslyCollectedDays() throws IOException {
        enableFrom(DAY);
        uploadOwner = null;
        assertEquals(SYNCED, run());
        UsageSync.PendingDays permitted = pending();
        assertNotNull(permitted.rows(DAY));
        source.granted = false;
        uploadOwner = OWNER;

        assertEquals(PERMISSION_REQUIRED, run());
        assertNull(permitted.rows(DAY));
        assertNull(permitted.nextDay());
        assertEquals(DAY.plusDays(1), pending().nextDay());
        assertTrue(uploaded.isEmpty());

        source.granted = true;
        uploadOwner = null;
        assertEquals(SYNCED, run(DAY.plusDays(2)));
        UsageSync.PendingDays optedIn = pending();
        assertNotNull(optedIn.rows(DAY.plusDays(1)));
        consent.setEnabled(false, DAY.plusDays(2));
        assertNull(optedIn.rows(DAY.plusDays(1)));
        assertNull(optedIn.nextDay());
    }

    @Test public void pendingRowsUseTheCurrentAppListAtUpload() {
        enableFrom(DAY);
        uploadOwner = null;
        assertEquals(SYNCED, run());
        consent.setApps(Set.of("example.unused", "example.new"));
        uploadOwner = OWNER;

        assertEquals(SYNCED, run());
        assertEquals(List.of(List.of(
            new UsageHost.Row(UsageHost.Dimension.CATEGORY, "audio", 7),
            new UsageHost.Row(UsageHost.Dimension.CATEGORY, "social", 16),
            new UsageHost.Row(UsageHost.Dimension.APP, "example.new", 0),
            new UsageHost.Row(UsageHost.Dimension.APP, "example.unused", 0))), writes);
        assertEquals(2, source.reads);
    }

    @Test public void cachedDaysRespectTheInclusiveWriterWindowInUtc() throws IOException {
        LocalDate expired = DAY.minusDays(1);
        enableFrom(expired);
        UsageSync.PendingDays pending = pending();
        assertTrue(pending.save(expired, List.of(), "fixture-history"));
        assertTrue(pending.save(DAY, List.of(), "fixture-history"));
        LocalDate today = DAY.plusDays(29);
        ZonedDateTime now = today.atTime(23, 0).atZone(ZONE);
        uploadOwner = null;

        assertEquals(SYNCED, sync(now, pending));
        assertNull(pending.rows(expired));
        assertFalse(persisted.keySet().stream().anyMatch(key -> key.startsWith("history.")
            && key.endsWith("." + expired)));
        assertEquals(List.of(), pending.rows(DAY));
        assertEquals(expired, pending.nextDay());

        uploadOwner = OWNER;
        assertEquals(SYNCED, sync(now, pending));
        assertEquals(List.of(DAY, today.minusDays(3), today.minusDays(2), today.minusDays(1)), uploaded);
        assertEquals(today, pending.nextDay());
    }

    @Test public void refreshCorrectsAnAcknowledgedDayWhenLaterEventsResolveTheHandoff() throws IOException {
        enableFrom(DAY);
        consent.setApps(Set.of("example.listed"));
        ZonedDateTime midnight = DAY.plusDays(1).atStartOfDay(ZONE);
        long end = midnight.toInstant().toEpochMilli();
        long[] observedAt = {end + MINUTE};
        long[] times = {end - 20 * MINUTE, end - 15 * MINUTE, end - 14 * MINUTE,
            end - 13 * MINUTE, end + 10 * MINUTE, end + 11 * MINUTE};
        ForegroundUsage.Event[] kinds = {RESUMED, PAUSED, RESUMED, STOPPED, PAUSED, STOPPED};
        UsageSync.Source lifecycle = new UsageSync.Source() {
            @Override public boolean hasUsageAccess() { return true; }
            @Override public UsageSync.Capture capture(long lookback, long start, long until, Set<String> listed)
                    throws IOException {
                return UsageEventWindow.collect(lookback, start, until, listed, app -> "maps", observedAt[0],
                    (from, through, totals) -> {
                        for (int i = 0; i < times.length; i++) {
                            if (times[i] >= from && times[i] < through) {
                                totals.accept(times[i], kinds[i], "example.listed", "SharedActivity");
                            }
                        }
                    });
            }
        };
        UsageSync sync = new UsageSync(host, lifecycle);
        assertEquals(SYNCED, sync.syncPendingDays(OWNER, midnight.plusMinutes(1), consent.apps(), pending()));
        assertEquals(6, writes.get(0).get(0).minutes());
        assertEquals(DAY.plusDays(1), pending().nextDay());

        restart();
        observedAt[0] = end + 12 * MINUTE;
        assertEquals(SYNCED, sync.syncPendingDays(OWNER, midnight.plusMinutes(12), consent.apps(), pending()));
        assertEquals(List.of(DAY, DAY), uploaded);
        assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "maps", 19),
            new UsageHost.Row(UsageHost.Dimension.APP, "example.listed", 19)), writes.get(1));
        assertEquals(DAY.plusDays(1), pending().nextDay());
        assertNull(pending().rows(DAY));

        assertEquals(SYNCED, sync.syncPendingDays(OWNER, midnight.plusMinutes(13), consent.apps(), pending()));
        assertEquals(2, writes.size());
    }

    @Test public void emptyEventRefreshPreservesPendingAndAcknowledgedDaysBeyondTheEventWindow()
            throws IOException {
        for (boolean alreadyAcknowledged : List.of(false, true)) {
            enableFrom(DAY);
            consent.setApps(Set.of("example.listed"));
            uploaded.clear();
            writes.clear();
            uploadOwner = alreadyAcknowledged ? OWNER : null;
            boolean[] emptyResponse = {false};
            UsageSync.Source platform = new UsageSync.Source() {
                @Override public boolean hasUsageAccess() { return true; }
                @Override public UsageSync.Capture capture(long lookback, long start, long end, Set<String> listed)
                        throws IOException {
                    return UsageEventWindow.collect(lookback, start, end, listed, app -> "maps", end + MINUTE,
                        (from, until, totals) -> {
                            if (!emptyResponse[0]) {
                                totals.accept(start, RESUMED, "example.listed", "Main");
                                totals.accept(start + 42 * MINUTE, STOPPED, "example.listed", "Main");
                            }
                        });
                }
            };
            UsageSync sync = new UsageSync(host, platform);
            assertEquals(SYNCED, sync.syncPendingDays(OWNER, DAY.plusDays(1).atTime(12, 0).atZone(ZONE),
                consent.apps(), pending()));
            restart();
            uploadOwner = null;
            emptyResponse[0] = true;
            assertEquals(RETRY, sync.syncPendingDays(OWNER, DAY.plusDays(2).atTime(12, 0).atZone(ZONE),
                consent.apps(), pending()));
            restart();
            // By recovery, the known day has left the raw-event refresh window.
            uploadOwner = OWNER;
            emptyResponse[0] = false;
            assertEquals(SYNCED, sync.syncPendingDays(OWNER, DAY.plusDays(4).atTime(12, 0).atZone(ZONE),
                consent.apps(), pending()));
            assertEquals(1, uploaded.stream().filter(DAY::equals).count());
            assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "maps", 42),
                new UsageHost.Row(UsageHost.Dimension.APP, "example.listed", 42)), writes.get(uploaded.indexOf(DAY)));
        }
    }

    @Test public void partialEventRefreshPreservesPendingAndAcknowledgedTotals() throws IOException {
        for (boolean alreadyAcknowledged : List.of(false, true)) {
            for (boolean packageRemoved : List.of(false, true)) {
                enableFrom(DAY);
                consent.setApps(Set.of("example.listed"));
                uploaded.clear();
                writes.clear();
                uploadOwner = alreadyAcknowledged ? OWNER : null;
                boolean[] partial = {false};
                UsageSync.Source platform = new UsageSync.Source() {
                    @Override public boolean hasUsageAccess() { return true; }
                    @Override public UsageSync.Capture capture(long lookback, long start, long end,
                            Set<String> listed) throws IOException {
                        return UsageEventWindow.collect(lookback, start, end, listed, app -> "maps", end + MINUTE,
                            (from, until, totals) -> {
                                if (!partial[0]) {
                                    totals.accept(start - 10 * MINUTE, RESUMED, "example.listed", "Main");
                                }
                                // Uninstallation removes the package's events; rolling history can
                                // instead lose only the earlier resume. Screen events remain in both.
                                if (!partial[0] || !packageRemoved) {
                                    totals.accept(start + 42 * MINUTE, STOPPED, "example.listed", "Main");
                                }
                                totals.accept(start + 60 * MINUTE, SCREEN_ON, null, null);
                            });
                    }
                };
                UsageSync sync = new UsageSync(host, platform);
                ZonedDateTime now = DAY.plusDays(1).atTime(12, 0).atZone(ZONE);
                assertEquals(SYNCED, sync.syncPendingDays(OWNER, now, consent.apps(), pending()));
                restart();
                partial[0] = true;
                uploadOwner = null;
                assertEquals(SYNCED, sync.syncPendingDays(OWNER, now, consent.apps(), pending()));
                if (!alreadyAcknowledged) assertEquals(42, pending().rows(DAY).get(0).minutes());
                restart();
                uploadOwner = OWNER;
                assertEquals(SYNCED, sync.syncPendingDays(OWNER, now, consent.apps(), pending()));
                assertEquals(List.of(DAY), uploaded);
                assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "maps", 42),
                    new UsageHost.Row(UsageHost.Dimension.APP, "example.listed", 42)), writes.get(0));
                assertNull(pending().rows(DAY));
            }
        }
    }

    @Test public void categoryMetadataChangesCannotRewriteCompletedDays() throws IOException {
        for (boolean alreadyAcknowledged : List.of(false, true)) {
            enableFrom(DAY);
            consent.setApps(Set.of("example.listed"));
            uploaded.clear();
            writes.clear();
            uploadOwner = alreadyAcknowledged ? OWNER : null;
            String[] category = {"game"};
            UsageSync.Source platform = new UsageSync.Source() {
                @Override public boolean hasUsageAccess() { return true; }
                @Override public UsageSync.Capture capture(long lookback, long start, long end, Set<String> listed)
                        throws IOException {
                    return UsageEventWindow.collect(lookback, start, end, listed, app -> category[0], end + MINUTE,
                        (from, until, totals) -> {
                            totals.accept(start, RESUMED, "example.listed", "Main");
                            totals.accept(start + 42 * MINUTE, PAUSED, "example.listed", "Main");
                        });
                }
            };
            UsageSync sync = new UsageSync(host, platform);
            ZonedDateTime now = DAY.plusDays(1).atTime(12, 0).atZone(ZONE);
            assertEquals(SYNCED, sync.syncPendingDays(OWNER, now, consent.apps(), pending()));
            restart();
            uploadOwner = null;
            // Package removal or an updated manifest can change this lookup while the events remain.
            category[0] = "other";
            assertEquals(SYNCED, sync.syncPendingDays(OWNER, now, consent.apps(), pending()));
            if (!alreadyAcknowledged) assertEquals("game", pending().rows(DAY).get(0).key());
            restart();
            uploadOwner = OWNER;
            assertEquals(SYNCED, sync.syncPendingDays(OWNER, now, consent.apps(), pending()));
            assertEquals(List.of(DAY), uploaded);
            assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "game", 42),
                new UsageHost.Row(UsageHost.Dimension.APP, "example.listed", 42)), writes.get(0));

            // A newly completed day can use the new metadata without changing the earlier day.
            assertEquals(SYNCED, sync.syncPendingDays(OWNER, now.plusDays(1), consent.apps(), pending()));
            assertEquals(List.of(DAY, now.toLocalDate()), uploaded);
            assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "other", 42),
                new UsageHost.Row(UsageHost.Dimension.APP, "example.listed", 42)), writes.get(1));
        }
    }

    @Test public void timeZoneChangesCannotRewritePendingOrAcknowledgedDays() throws IOException {
        for (boolean alreadyAcknowledged : List.of(false, true)) {
            enableFrom(DAY);
            consent.setApps(Set.of("example.listed"));
            uploaded.clear();
            writes.clear();
            uploadOwner = alreadyAcknowledged ? OWNER : null;
            ZonedDateTime midnight = DAY.plusDays(1).atStartOfDay(ZoneId.of("UTC"));
            long originalEnd = midnight.toInstant().toEpochMilli();
            long[] observedAt = {originalEnd + 5 * MINUTE};
            UsageSync.Source platform = new UsageSync.Source() {
                @Override public boolean hasUsageAccess() { return true; }
                @Override public UsageSync.Capture capture(long lookback, long start, long end, Set<String> listed)
                        throws IOException {
                    return UsageEventWindow.collect(lookback, start, end, listed, app -> "maps", observedAt[0],
                        (from, until, totals) -> {
                            long resumed = originalEnd - 30 * MINUTE;
                            long stopped = originalEnd + 90 * MINUTE;
                            if (resumed >= from && resumed < until) {
                                totals.accept(resumed, RESUMED, "example.listed", "Main");
                            }
                            if (stopped >= from && stopped < until) {
                                totals.accept(stopped, STOPPED, "example.listed", "Main");
                            }
                        });
                }
            };
            UsageSync sync = new UsageSync(host, platform);
            assertEquals(SYNCED, sync.syncPendingDays(OWNER, midnight.plusMinutes(5), consent.apps(), pending()));
            restart();
            uploadOwner = null;
            ZonedDateTime refreshed = midnight.plusHours(2).withZoneSameInstant(ZoneId.of("Atlantic/Cape_Verde"));
            observedAt[0] = refreshed.toInstant().toEpochMilli();
            // Moving the counted day by an hour leaves the same pre-end events but changes 30 to 90 minutes.
            assertEquals(SYNCED, sync.syncPendingDays(OWNER, refreshed, consent.apps(), pending()));
            if (!alreadyAcknowledged) assertEquals(30, pending().rows(DAY).get(0).minutes());
            restart();
            uploadOwner = OWNER;
            assertEquals(SYNCED, sync.syncPendingDays(OWNER, refreshed, consent.apps(), pending()));
            assertEquals(List.of(DAY), uploaded);
            assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "maps", 30),
                new UsageHost.Row(UsageHost.Dimension.APP, "example.listed", 30)), writes.get(0));
            assertEquals(DAY.plusDays(1), pending().nextDay());
        }
    }

    @Test public void uncertainCorrectionMustRetryEvenWhenTotalsReturnToTheLastAcknowledgedValue()
            throws IOException {
        enableFrom(DAY);
        assertEquals(SYNCED, run());
        List<UsageHost.Row> original = writes.get(0);

        consent.setApps(Set.of("example.unused"));
        afterWrite = () -> uploadOwner = null;
        assertEquals(SYNCED, run());
        assertEquals(List.of(new UsageHost.Row(UsageHost.Dimension.CATEGORY, "audio", 7),
            new UsageHost.Row(UsageHost.Dimension.CATEGORY, "social", 16),
            new UsageHost.Row(UsageHost.Dimension.APP, "example.unused", 0)), writes.get(1));
        assertEquals(writes.get(1), pending().rows(DAY));

        restart();
        consent.setApps(APPS);
        uploadOwner = OWNER;
        afterWrite = () -> {};
        assertEquals(SYNCED, run());
        assertEquals(List.of(DAY, DAY, DAY), uploaded);
        assertEquals(original, writes.get(2));
        assertNull(pending().rows(DAY));
        assertEquals(SYNCED, run());
        assertEquals(3, writes.size());
    }

    @Test public void unavailableCaptureCannotEraseCoreDayAfterConsentIsReenabled() throws IOException {
        enableFrom(DAY);
        consent.setApps(Set.of("example.listed"));
        boolean[] unavailable = {false};
        UsageSync.Source platform = new UsageSync.Source() {
            @Override public boolean hasUsageAccess() { return true; }
            @Override public UsageSync.Capture capture(long lookback, long start, long end, Set<String> listed)
                    throws IOException {
                return UsageEventWindow.collect(lookback, start, end, listed, app -> "maps", end + MINUTE,
                    (from, until, totals) -> {
                        if (!unavailable[0]) {
                            totals.accept(start, RESUMED, "example.listed", "Main");
                            totals.accept(start + 42 * MINUTE, STOPPED, "example.listed", "Main");
                        }
                    });
            }
        };
        UsageSync sync = new UsageSync(host, platform);
        ZonedDateTime now = DAY.plusDays(1).atTime(12, 0).atZone(ZONE);
        assertEquals(SYNCED, sync.syncPendingDays(OWNER, now, consent.apps(), pending()));
        assertEquals(42, writes.get(0).get(0).minutes());
        consent.setEnabled(false, now.toLocalDate());
        consent.setEnabled(true, now.toLocalDate());
        unavailable[0] = true;
        UsageSync.Result result = sync.syncPendingDays(OWNER, now, consent.apps(), pending());
        assertEquals(List.of(DAY), uploaded);
        assertEquals(SYNCED, result);
        assertNull(pending().rows(DAY));
        assertEquals(now.toLocalDate(), pending().nextDay());
    }

    @Test public void newConsentCannotReplaceEarlierDaysFromPartialHistory() throws IOException {
        for (boolean localReset : List.of(false, true)) {
            enableFrom(DAY);
            consent.setApps(Set.of("example.listed"));
            uploaded.clear();
            writes.clear();
            boolean[] partial = {false};
            List<LocalDate> captured = new ArrayList<>();
            UsageSync.Source platform = new UsageSync.Source() {
                @Override public boolean hasUsageAccess() { return true; }
                @Override public UsageSync.Capture capture(long lookback, long start, long end, Set<String> listed)
                        throws IOException {
                    LocalDate day = java.time.Instant.ofEpochMilli(start).atZone(ZONE).toLocalDate();
                    captured.add(day);
                    return UsageEventWindow.collect(lookback, start, end, listed, app -> "maps", end + MINUTE,
                        (from, until, totals) -> {
                            if (!partial[0] || !day.equals(DAY)) {
                                totals.accept(start, RESUMED, "example.listed", "Main");
                                totals.accept(start + 42 * MINUTE, STOPPED, "example.listed", "Main");
                            }
                            totals.accept(start + 60 * MINUTE, SCREEN_OFF, null, null);
                        });
                }
            };
            UsageSync sync = new UsageSync(host, platform);
            ZonedDateTime now = DAY.plusDays(1).atTime(12, 0).atZone(ZONE);
            assertEquals(SYNCED, sync.syncPendingDays(OWNER, now, consent.apps(), pending()));
            if (localReset) persisted.clear();
            else consent.setEnabled(false, now.toLocalDate());
            assertFalse(persisted.keySet().stream().anyMatch(key -> key.startsWith("pending.")
                || key.startsWith("acknowledged.") || key.startsWith("history.")));
            restart();
            UsageConsent.setCollectionOwner(preferences, OWNER, now.toLocalDate());
            consent.setEnabled(true, now.toLocalDate());
            consent.setApps(Set.of("example.listed"));
            partial[0] = true;
            captured.clear();
            assertEquals(SYNCED, sync.syncPendingDays(OWNER, now, consent.apps(), pending()));
            assertEquals(List.of(DAY), uploaded);
            assertTrue(captured.isEmpty());
            assertEquals(now.toLocalDate(), pending().firstDay());
            assertEquals(42, writes.get(0).get(0).minutes());

            // The new consent period still uploads its first day once that local day is complete.
            assertEquals(SYNCED, sync.syncPendingDays(OWNER, now.plusDays(1), consent.apps(), pending()));
            assertEquals(List.of(DAY, now.toLocalDate()), uploaded);
            assertEquals(List.of(now.toLocalDate()), captured);
            assertEquals(42, writes.get(1).get(0).minutes());
        }
    }

    @Test public void acknowledgedSnapshotsArePurgedWithConsentAndAccountChanges() {
        for (String action : List.of("opt-out", "sign-out", "revoke")) {
            enableFrom(DAY);
            source.granted = true;
            assertEquals(SYNCED, run());
            assertTrue(persisted.keySet().stream().anyMatch(key -> key.startsWith("acknowledged.")));
            assertTrue(persisted.entrySet().stream().anyMatch(entry -> entry.getKey().startsWith("history.")
                && entry.getValue().toString().matches("[0-9a-f]{64}")));
            UsageSync.PendingDays prior = pending();
            List<UsageHost.Row> saved = writes.get(writes.size() - 1);

            if (action.equals("opt-out")) consent.setEnabled(false, DAY.plusDays(1));
            else if (action.equals("sign-out")) UsageConsent.setCollectionOwner(preferences, null, DAY.plusDays(1));
            else {
                source.granted = false;
                assertEquals(PERMISSION_REQUIRED, run());
            }
            assertFalse(persisted.keySet().stream().anyMatch(key -> key.startsWith("acknowledged.")));
            assertFalse(persisted.keySet().stream().anyMatch(key -> key.startsWith("history.")));
            assertFalse(prior.save(DAY, saved, "fixture-history"));
            assertFalse(prior.acknowledge(DAY.plusDays(1), DAY, saved));
        }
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

    private void enableFrom(LocalDate firstDay) {
        consent.setEnabled(true, firstDay);
        UsageConsent.setCollectionOwner(preferences, OWNER, firstDay);
        consent.setApps(APPS);
    }

    private UsageSync.PendingDays pending() {
        return consent.pendingDays(consent.epoch(), consent.apps());
    }

    private void restart() {
        preferences = UsageConsentTest.preferences(persisted);
        consent = new UsageConsent(preferences, OWNER);
    }

    private UsageSync.Result run() {
        return run(DAY.plusDays(1));
    }

    private UsageSync.Result run(LocalDate today) {
        return sync(today.atTime(12, 0).atZone(ZONE), pending());
    }

    private UsageSync.Result sync(ZonedDateTime now, UsageSync.PendingDays pending) {
        return new UsageSync(host, source).syncPendingDays(OWNER, now, consent.apps(), pending);
    }

    private static final class Fixture implements UsageSync.Source {
        boolean granted = true;
        boolean unavailable;
        boolean empty;
        long oldestEventStart = Long.MIN_VALUE;
        Runnable afterRead = () -> {};
        int permissionChecks;
        int reads;
        long start;
        long end;

        @Override public boolean hasUsageAccess() {
            permissionChecks++;
            return granted;
        }

        @Override public UsageSync.Capture capture(long lookback, long start, long end, Set<String> apps)
            throws IOException {
            reads++;
            assertTrue("Outside the event history", start >= oldestEventStart);
            if (unavailable) throw new IOException();
            if (empty) return new UsageSync.Capture(List.of(), "fixture-empty-history");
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
            String history = totals.historyFingerprint();
            return new UsageSync.Capture(totals.finish(), history);
        }
    }
}
