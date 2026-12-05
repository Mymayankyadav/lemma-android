package io.github.mymayankyadav.lemma.health;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.function.BooleanSupplier;

/** Permission and consent checks surround the aggregate read and upload. */
final class HealthSync {
    record Access(boolean available, boolean basic, boolean background, boolean history) {}
    record Totals(Long steps, Duration sleep, Duration exercise) {}

    interface Source {
        Access access() throws IOException, InterruptedException;
        Totals aggregate(Instant start, Instant end) throws IOException, InterruptedException;
    }

    enum Result {
        SYNCED, DISABLED, UNAVAILABLE, PERMISSION_REQUIRED, UNFINISHED_DAY, RETRY
    }

    private final HealthHost host;
    private final Source source;
    private final BooleanSupplier enabled;

    HealthSync(HealthHost host, Source source, BooleanSupplier enabled) {
        this.host = host;
        this.source = source;
        this.enabled = enabled;
    }

    Result sync(String owner, LocalDate day, LocalDate today, ZoneId zone, boolean background) {
        if (!isCurrent(owner)) return Result.DISABLED;
        if (!day.isBefore(today)) return Result.UNFINISHED_DAY;
        boolean history = day.isBefore(today.minusDays(30));
        try {
            Result blocked = blocked(source.access(), background, history);
            if (blocked != null) return blocked;
            if (!isCurrent(owner)) return Result.DISABLED;
            Totals totals = source.aggregate(day.atStartOfDay(zone).toInstant(),
                day.plusDays(1).atStartOfDay(zone).toInstant());
            if (!isCurrent(owner)) return Result.DISABLED;
            blocked = blocked(source.access(), background, history);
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

    private boolean isCurrent(String owner) {
        return owner != null && !owner.isEmpty() && enabled.getAsBoolean()
            && owner.equals(host.healthOwnerId()) && !Thread.currentThread().isInterrupted();
    }

    private static Result blocked(Access access, boolean background, boolean history) {
        if (!access.available()) return Result.UNAVAILABLE;
        if (!access.basic() || (background && !access.background()) || (history && !access.history())) {
            return Result.PERMISSION_REQUIRED;
        }
        return null;
    }

    private static Integer minutes(Duration duration) {
        return duration == null ? null : Math.toIntExact(duration.toMinutes());
    }
}
