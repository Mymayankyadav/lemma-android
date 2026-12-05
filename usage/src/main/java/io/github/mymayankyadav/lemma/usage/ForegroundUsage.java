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
    private final Map<Activity, Integer> active = new HashMap<>();
    private final Map<Activity, Integer> paused = new HashMap<>();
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
                if (app != null) {
                    Activity key = new Activity(app, activity);
                    // Pair a resume with an observed pause for the same public activity key.
                    decrement(paused, key);
                    active.merge(key, 1, Integer::sum);
                }
            }
            case PAUSED -> {
                if (app != null) {
                    Activity key = new Activity(app, activity);
                    if (decrement(active, key)) paused.merge(key, 1, Integer::sum);
                }
            }
            case STOPPED -> {
                if (app != null) {
                    Activity key = new Activity(app, activity);
                    // Public events omit instance identity. First pair a stop with an observed pause.
                    if (!decrement(paused, key)) decrement(active, key);
                }
            }
            case SCREEN_ON -> interactive = true;
            case SCREEN_OFF -> interactive = false;
            case UNLOCKED -> unlocked = true;
            case LOCKED -> unlocked = false;
            case RESET -> {
                active.clear();
                paused.clear();
            }
        }
    }

    List<UsageHost.Row> finish() {
        advance(end);
        List<UsageHost.Row> rows = new ArrayList<>();
        addRows(rows, UsageHost.Dimension.CATEGORY, categoryMillis);
        addRows(rows, UsageHost.Dimension.APP, listedMillis);
        return Collections.unmodifiableList(rows);
    }

    private record Activity(String app, String name) {}

    private static boolean decrement(Map<Activity, Integer> counts, Activity activity) {
        Integer count = counts.get(activity);
        if (count == null) return false;
        if (count == 1) counts.remove(activity);
        else counts.put(activity, count - 1);
        return true;
    }

    private void advance(long to) {
        if (to <= cursor) return;
        long millis = to - cursor;
        cursor = to;
        if (!interactive || !unlocked || active.isEmpty()) return;
        Set<String> categories = new HashSet<>();
        Set<String> apps = new HashSet<>();
        for (Activity activity : active.keySet()) {
            String app = activity.app();
            if (!apps.add(app)) continue;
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
