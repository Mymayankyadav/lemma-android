package io.github.mymayankyadav.lemma.usage;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** Reads bounded lifecycle context around a day while counting only the requested day. */
final class UsageEventWindow {
    @FunctionalInterface
    interface Query {
        void read(long from, long until, ForegroundUsage totals) throws IOException;
    }

    static UsageSync.Capture collect(long lookback, long start, long end, Set<String> listed,
            Function<String, String> categoryOf, long now, Query query) throws IOException {
        // A same-class handoff near midnight may be resolved by the next activity's later pause.
        // Never query future events or more than one additional day, and never persist this context.
        long contextEnd = Math.min(now, end + TimeUnit.DAYS.toMillis(1));
        ForegroundUsage totals = new ForegroundUsage(start, end, listed, categoryOf);
        query.read(lookback, contextEnd, totals);
        // The input and category mapping before the day's end must remain unchanged. Later events can resolve
        // a provisional handoff, while expired or uninstalled-package history cannot erase totals.
        String history = totals.historyFingerprint();
        return new UsageSync.Capture(totals.finish(), history);
    }

    private UsageEventWindow() {}
}
