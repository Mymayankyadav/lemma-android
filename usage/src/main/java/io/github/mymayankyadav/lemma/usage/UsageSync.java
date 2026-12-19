package io.github.mymayankyadav.lemma.usage;

import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

final class UsageSync {
    private static final int EVENT_HISTORY_DAYS = 3;
    private static final int WRITER_HISTORY_DAYS = 30;

    record Capture(List<UsageHost.Row> rows, String historyFingerprint) {
        boolean hasHistory() { return historyFingerprint != null; }
    }

    interface Source {
        boolean hasUsageAccess();
        Capture capture(long lookback, long start, long end, Set<String> listed) throws IOException;
    }

    interface PendingDays {
        LocalDate nextDay();
        LocalDate firstDay();
        List<UsageHost.Row> rows(LocalDate day) throws IOException;
        boolean save(LocalDate day, List<UsageHost.Row> rows, String historyFingerprint);
        default boolean save(LocalDate day, List<UsageHost.Row> rows, String historyFingerprint, ZoneId zone) {
            return save(day, rows, historyFingerprint);
        }
        boolean acknowledge(LocalDate expected, LocalDate day, List<UsageHost.Row> written);
        boolean pruneBefore(LocalDate oldest);
        boolean discard(LocalDate today);
    }

    enum Result { SYNCED, DISABLED, PERMISSION_REQUIRED, RETRY }

    private final UsageHost host;
    private final Source source;

    UsageSync(UsageHost host, Source source) {
        this.host = host;
        this.source = source;
    }

    Result syncPendingDays(String owner, ZonedDateTime now, Set<String> listed, PendingDays pending) {
        LocalDate today = now.toLocalDate();
        LocalDate oldest = now.withZoneSameInstant(ZoneOffset.UTC).toLocalDate().minusDays(WRITER_HISTORY_DAYS);
        LocalDate next = pending.nextDay();
        if (next == null) return Result.DISABLED;
        try {
            Result blocked = blocked(owner, today, pending);
            if (blocked != null) return blocked;
            if (!pending.pruneBefore(oldest)) return Result.RETRY;

            LocalDate first = pending.firstDay();
            if (first == null) return Result.DISABLED;
            LocalDate uploadStart = laterOf(first, oldest);
            LocalDate collectStart = laterOf(uploadStart, today.minusDays(EVENT_HISTORY_DAYS));
            boolean historyUnavailable = false;
            // Collect before attempting any writes, so a failed upload cannot delay capturing newer days.
            // Recent days remain refreshable: later lifecycle events can resolve a midnight handoff.
            for (LocalDate day = collectStart; day.isBefore(today); day = day.plusDays(1)) {
                long start = midnight(day, now.getZone());
                long end = midnight(day.plusDays(1), now.getZone());
                if (start >= end) continue;
                blocked = blocked(owner, today, pending);
                if (blocked != null) return blocked;
                Capture captured = source.capture(midnight(day.minusDays(2), now.getZone()), start, end, listed);
                blocked = blocked(owner, today, pending);
                if (blocked != null) return blocked;
                if (!captured.hasHistory()) {
                    historyUnavailable = true;
                    continue;
                }
                if (!pending.save(day, captured.rows(), captured.historyFingerprint(), now.getZone())) return Result.RETRY;
            }
            Result uploaded = upload(owner, now, listed, pending, next, uploadStart);
            return uploaded == Result.SYNCED && historyUnavailable ? Result.RETRY : uploaded;
        } catch (SecurityException denied) {
            return discard(owner, today, pending);
        } catch (IOException failure) {
            return Result.RETRY;
        }
    }

    private Result upload(String owner, ZonedDateTime now, Set<String> listed, PendingDays pending,
            LocalDate next, LocalDate start) throws IOException {
        LocalDate today = now.toLocalDate();
        if (!owner.equals(host.usageOwnerId())) return Result.SYNCED;
        for (LocalDate day = start; day.isBefore(today); day = day.plusDays(1)) {
            List<UsageHost.Row> rows = pending.rows(day);
            // Dates missed after Android discarded their events have no totals to upload.
            if (rows == null && midnight(day, now.getZone()) < midnight(day.plusDays(1), now.getZone())) continue;
            if (rows != null) {
                rows = rows.stream()
                    .filter(row -> row.dimension() == UsageHost.Dimension.CATEGORY || listed.contains(row.key()))
                    .collect(Collectors.toList());
            }
            Result blocked = blocked(owner, today, pending);
            if (blocked != null) return blocked;
            if (!owner.equals(host.usageOwnerId())) return Result.SYNCED;
            if (rows != null) {
                host.upsertUsageDay(owner, day, rows);
                blocked = blocked(owner, today, pending);
                if (blocked != null) return blocked;
                if (!owner.equals(host.usageOwnerId())) return Result.SYNCED;
            }
            if (!pending.acknowledge(next, day, rows)) return Result.RETRY;
            next = laterOf(next, day.plusDays(1));
        }
        return Result.SYNCED;
    }

    private Result blocked(String owner, LocalDate today, PendingDays pending) {
        if (!isCurrent(owner, pending)) return Result.DISABLED;
        return source.hasUsageAccess() ? null : discard(owner, today, pending);
    }

    private Result discard(String owner, LocalDate today, PendingDays pending) {
        if (!isCurrent(owner, pending)) return Result.DISABLED;
        return pending.discard(today) ? Result.PERMISSION_REQUIRED : Result.RETRY;
    }

    private boolean isCurrent(String owner, PendingDays pending) {
        return owner != null && !Thread.currentThread().isInterrupted()
            && pending.nextDay() != null && owner.equals(host.usageCollectionOwnerId());
    }

    private static LocalDate laterOf(LocalDate first, LocalDate second) {
        return first.isAfter(second) ? first : second;
    }

    private static long midnight(LocalDate day, ZoneId zone) {
        return day.atStartOfDay(zone).toInstant().toEpochMilli();
    }
}
