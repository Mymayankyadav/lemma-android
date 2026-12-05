package io.github.mymayankyadav.lemma.usage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** Reduces lifecycle events in timestamp order. Each active app and category count an interval once. */
final class ForegroundUsage {
    enum Event { RESUMED, PAUSED, STOPPED, SCREEN_ON, SCREEN_OFF, UNLOCKED, LOCKED, RESET }

    private final long start;
    private final long end;
    private final Function<String, String> categoryOf;
    private final Map<String, String> categoryCache = new HashMap<>();
    private final Map<String, Set<String>> active = new HashMap<>();
    private final Map<String, Long> categoryMillis = new TreeMap<>();
    private final Map<String, Long> listedMillis = new TreeMap<>();
    private long cursor;
    private boolean interactive = true;
    private boolean unlocked = true;

    ForegroundUsage(long start, long end, Set<String> listed, Function<String, String> categoryOf) {
        this.start = start;
        this.end = end;
        this.cursor = start;
        this.categoryOf = categoryOf;
        for (String app : listed) listedMillis.put(app, 0L);
    }

    void accept(long time, Event event, String app, String activity) {
        if (time >= end) return;
        advance(Math.max(start, time));
        switch (event) {
            case RESUMED -> {
                if (app != null) active.computeIfAbsent(app, key -> new HashSet<>()).add(activity);
            }
            case PAUSED, STOPPED -> {
                if (app != null) active.computeIfPresent(app, (key, activities) -> {
                    activities.remove(activity);
                    return activities.isEmpty() ? null : activities;
                });
            }
            case SCREEN_ON -> interactive = true;
            case SCREEN_OFF -> interactive = false;
            case UNLOCKED -> unlocked = true;
            case LOCKED -> unlocked = false;
            case RESET -> active.clear();
        }
    }

    List<UsageHost.Row> finish() {
        advance(end);
        List<UsageHost.Row> rows = new ArrayList<>();
        addRows(rows, UsageHost.Dimension.CATEGORY, categoryMillis);
        addRows(rows, UsageHost.Dimension.APP, listedMillis);
        return Collections.unmodifiableList(rows);
    }

    private void advance(long to) {
        if (to <= cursor) return;
        long millis = to - cursor;
        cursor = to;
        if (!interactive || !unlocked || active.isEmpty()) return;
        Set<String> categories = new HashSet<>();
        for (String app : active.keySet()) {
            categories.add(categoryCache.computeIfAbsent(app, categoryOf));
            listedMillis.computeIfPresent(app, (key, existing) -> existing + millis);
        }
        for (String category : categories) categoryMillis.merge(category, millis, Long::sum);
    }

    private static void addRows(List<UsageHost.Row> rows, UsageHost.Dimension dimension, Map<String, Long> totals) {
        totals.forEach((key, millis) -> rows.add(new UsageHost.Row(dimension, key,
            Math.toIntExact(TimeUnit.MILLISECONDS.toMinutes(millis)))));
    }
}
