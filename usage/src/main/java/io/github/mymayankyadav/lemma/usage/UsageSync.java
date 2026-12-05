package io.github.mymayankyadav.lemma.usage;

import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

final class UsageSync {
    interface Source {
        boolean hasUsageAccess();
        List<UsageHost.Row> rows(long lookback, long start, long end, Set<String> listed) throws IOException;
    }

    interface Cursor {
        LocalDate nextDay();
        boolean acknowledge(LocalDate expected, LocalDate next);
    }

    enum Result { SYNCED, DISABLED, PERMISSION_REQUIRED, RETRY }

    private final UsageHost host;
    private final Source source;
    private final BooleanSupplier enabled;

    UsageSync(UsageHost host, Source source, BooleanSupplier enabled) {
        this.host = host;
        this.source = source;
        this.enabled = enabled;
    }

    Result syncPendingDays(String owner, LocalDate today, ZoneId zone, Set<String> listed, Cursor cursor) {
        if (!isCurrent(owner)) return Result.DISABLED;
        LocalDate next = cursor.nextDay();
        if (next == null) return Result.DISABLED;

        // UsageStats retains a short rolling event history. Avoid replaying old dates as zeroes.
        LocalDate oldest = today.minusDays(3);
        LocalDate day = next.isBefore(oldest) ? oldest : next;
        while (day.isBefore(today)) {
            Result result = syncDay(owner, day, zone, listed);
            if (result != Result.SYNCED) return result;
            if (!isCurrent(owner)) return Result.DISABLED;
            LocalDate following = day.plusDays(1);
            if (!cursor.acknowledge(next, following)) return Result.RETRY;
            next = following;
            day = following;
        }
        return Result.SYNCED;
    }

    private Result syncDay(String owner, LocalDate day, ZoneId zone, Set<String> listed) {
        if (!isCurrent(owner)) return Result.DISABLED;
        long start = midnight(day, zone);
        long end = midnight(day.plusDays(1), zone);
        if (start >= end) return Result.SYNCED;
        try {
            if (!source.hasUsageAccess()) return Result.PERMISSION_REQUIRED;
            if (!isCurrent(owner)) return Result.DISABLED;
            List<UsageHost.Row> rows = source.rows(midnight(day.minusDays(2), zone), start, end, listed);
            if (!isCurrent(owner)) return Result.DISABLED;
            if (!source.hasUsageAccess()) return Result.PERMISSION_REQUIRED;
            if (!isCurrent(owner)) return Result.DISABLED;
            if (!rows.isEmpty()) host.upsertUsageDay(owner, day, rows);
            return Result.SYNCED;
        } catch (SecurityException denied) {
            return Result.PERMISSION_REQUIRED;
        } catch (IOException failure) {
            return Result.RETRY;
        }
    }

    private boolean isCurrent(String owner) {
        return owner != null && !owner.isEmpty() && enabled.getAsBoolean()
            && owner.equals(host.usageOwnerId()) && !Thread.currentThread().isInterrupted();
    }

    private static long midnight(LocalDate day, ZoneId zone) {
        return day.atStartOfDay(zone).toInstant().toEpochMilli();
    }
}
