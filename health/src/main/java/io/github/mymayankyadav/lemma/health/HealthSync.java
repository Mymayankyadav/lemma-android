package io.github.mymayankyadav.lemma.health;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.function.BooleanSupplier;

/** Permission and consent checks surround the aggregate read and upload. */
final class HealthSync {
    private static final Object SYNC_LOCK = new Object();
    record Access(boolean available, boolean basic, boolean background) {}
    record Totals(Long steps, Duration sleep, Duration exercise) {}

    interface Source {
        Access access() throws IOException, InterruptedException;
        Totals aggregate(Instant start, Instant end) throws IOException, InterruptedException;
    }

    enum Result {
        SYNCED, DISABLED, UNAVAILABLE, PERMISSION_REQUIRED, UNFINISHED_DAY, SKIPPED_DATE, RETRY
    }

    private final HealthHost host;
    private final Source source;
    private final BooleanSupplier enabled;

    HealthSync(HealthHost host, Source source, BooleanSupplier enabled) {
        this.host = host;
        this.source = source;
        this.enabled = enabled;
    }

    Result syncManual(String owner, LocalDate day, HealthConsent consent, String epoch, Clock clock) {
        if (!isCurrent(owner)) return Result.DISABLED;
        Clock attempt = Clock.fixed(clock.instant(), clock.getZone());
        ZoneId zone = consent.dayZone(epoch, day, attempt);
        if (zone == null) return isCurrent(owner) ? Result.RETRY : Result.DISABLED;
        return sync(owner, day, LocalDate.now(attempt.withZone(zone)), zone, false);
    }

    Result sync(String owner, LocalDate day, LocalDate today, ZoneId zone, boolean background) {
        // The manual activity and daily jobs have different workers. Keep each aggregate read
        // and acknowledged upsert in order so an older snapshot cannot overwrite a newer one.
        synchronized (SYNC_LOCK) {
            return syncCurrent(owner, day, today, zone, background);
        }
    }

    private Result syncCurrent(String owner, LocalDate day, LocalDate today, ZoneId zone, boolean background) {
        if (!isCurrent(owner)) return Result.DISABLED;
        if (!day.isBefore(today)) return Result.UNFINISHED_DAY;
        Instant start = day.atStartOfDay(zone).toInstant();
        Instant end = day.plusDays(1).atStartOfDay(zone).toInstant();
        if (!start.isBefore(end)) return Result.SKIPPED_DATE;
        try {
            Result blocked = blocked(source.access(), background);
            if (blocked != null) return blocked;
            if (!isCurrent(owner)) return Result.DISABLED;
            Totals totals = source.aggregate(start, end);
            if (!isCurrent(owner)) return Result.DISABLED;
            blocked = blocked(source.access(), background);
            if (blocked != null) return blocked;
            if (!isCurrent(owner)) return Result.DISABLED;

            host.upsertHealthDay(owner, new HealthHost.Day(day, totals.steps(),
                minutes(totals.sleep()), minutes(totals.exercise())));
            return Result.SYNCED;
        } catch (SecurityException denied) {
            return Result.PERMISSION_REQUIRED;
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return Result.RETRY;
        } catch (IOException unavailable) {
            return Result.RETRY;
        }
    }

    boolean isCurrent(String owner) {
        return owner != null && !owner.isEmpty() && enabled.getAsBoolean()
            && owner.equals(host.healthOwnerId()) && !Thread.currentThread().isInterrupted();
    }

    private static Result blocked(Access access, boolean background) {
        if (!access.available()) return Result.UNAVAILABLE;
        if (!access.basic() || (background && !access.background())) {
            return Result.PERMISSION_REQUIRED;
        }
        return null;
    }

    private static Integer minutes(Duration duration) throws IOException {
        if (duration == null) return null;
        long minutes = duration.toMinutes();
        if (duration.isNegative() || minutes > Integer.MAX_VALUE) throw new IOException("Invalid Health duration");
        return (int) minutes;
    }
}
