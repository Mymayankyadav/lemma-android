package io.github.mymayankyadav.lemma.health;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public final class DailyHealthJobTest {
    private static final String OWNER = "owner";
    private final HealthConsent consent = new HealthConsent(HealthConsentTest.preferences(), OWNER);
    private final List<LocalDate> writes = new ArrayList<>();
    private boolean backgroundGranted = true;
    private boolean writerAvailable = true;
    private int reads;
    private final HealthHost host = new HealthHost() {
        @Override public String healthOwnerId() { return OWNER; }

        @Override public void upsertHealthDay(String ownerId, Day row) throws IOException {
            assertEquals(OWNER, ownerId);
            if (!writerAvailable) throw new IOException("Writer unavailable");
            writes.add(row.day());
        }
    };
    private final HealthSync.Source source = new HealthSync.Source() {
        @Override public HealthSync.Access access() {
            return new HealthSync.Access(true, true, backgroundGranted);
        }

        @Override public HealthSync.Totals aggregate(Instant start, Instant end) {
            reads++;
            return new HealthSync.Totals(42L, null, null);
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

    private String enableBackground() {
        consent.setEnabled(true);
        consent.setBackground(true);
        return consent.backgroundEpoch();
    }

    private boolean run(String epoch, LocalDate today) {
        Clock clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC);
        HealthSync sync = new HealthSync(host, source, () -> epoch.equals(consent.backgroundEpoch()));
        return DailyHealthJob.syncPendingDays(OWNER, epoch, consent, sync, clock);
    }
}
