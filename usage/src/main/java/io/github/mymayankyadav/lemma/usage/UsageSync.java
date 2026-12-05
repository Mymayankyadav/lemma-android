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

    enum Result { SYNCED, DISABLED, PERMISSION_REQUIRED, RETRY }

    private final UsageHost host;
    private final Source source;
    private final BooleanSupplier enabled;

    UsageSync(UsageHost host, Source source, BooleanSupplier enabled) {
        this.host = host;
        this.source = source;
        this.enabled = enabled;
    }

    Result syncYesterday(String owner, LocalDate today, ZoneId zone, Set<String> listed) {
        if (!isCurrent(owner)) return Result.DISABLED;
        LocalDate day = today.minusDays(1);
        try {
            if (!source.hasUsageAccess()) return Result.PERMISSION_REQUIRED;
            if (!isCurrent(owner)) return Result.DISABLED;
            List<UsageHost.Row> rows = source.rows(midnight(day.minusDays(2), zone), midnight(day, zone),
                midnight(today, zone), listed);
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
