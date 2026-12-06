package io.github.mymayankyadav.lemma.usage;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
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
    enum Event { RESUMED, PAUSED, STOPPED, SCREEN_ON, SCREEN_OFF, UNLOCKED, LOCKED, RESET, STARTUP }

    private final long start;
    private final long end;
    private final Function<String, String> categoryOf;
    private final List<Transition> transitions = new ArrayList<>();
    private final Map<String, String> categoryCache = new HashMap<>();
    private final Map<Activity, Integer> active = new HashMap<>();
    private final Map<Activity, Integer> pendingPauses = new HashMap<>();
    private final Map<Activity, ArrayDeque<Integer>> resumes = new HashMap<>();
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
        // Events after the counted day supply lifecycle context; apply() still caps elapsed time.
        transitions.add(new Transition(time, event, app == null ? null : new Activity(app, activity)));
    }

    String historyFingerprint() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            // A time-zone change can move the counted interval without crossing any event.
            digest.update(ByteBuffer.allocate(Long.BYTES * 2).putLong(start).putLong(end).array());
            boolean present = false;
            for (Transition transition : transitions) {
                if (transition.time() >= end) continue;
                present = true;
                digest.update(ByteBuffer.allocate(Long.BYTES).putLong(transition.time()).array());
                // Startup used the RESET representation before its distinct reduction semantics.
                // Keep that fingerprint encoding so a saved erroneous day can still be corrected.
                digest.update((byte) (transition.event() == Event.STARTUP ? Event.RESET : transition.event()).ordinal());
                Activity activity = transition.activity();
                hashField(digest, activity == null ? null : activity.app());
                hashField(digest, activity == null ? null : activity.name());
                // Package metadata can change independently of its persisted events. Bind the
                // refresh to the same category mapping that finish() uses for these aggregates.
                hashField(digest, activity == null ? null
                    : categoryCache.computeIfAbsent(activity.app(), categoryOf));
            }
            if (!present) return null;
            StringBuilder hex = new StringBuilder(64);
            for (byte value : digest.digest()) {
                hex.append(Character.forDigit((value >>> 4) & 15, 16));
                hex.append(Character.forDigit(value & 15, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    private static void hashField(MessageDigest digest, String value) {
        byte[] bytes = value == null ? null : value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes == null ? -1 : bytes.length).array());
        if (bytes != null) digest.update(bytes);
    }

    List<UsageHost.Row> finish() {
        LifecycleContext context = lifecycleContext();
        boolean[] validResumes = new boolean[transitions.size()];
        boolean[] closesResume = new boolean[transitions.size()];
        for (int i = 0; i < transitions.size(); i++) {
            match(transitions.get(i), i, context.requiredLiveAfter()[i], context.requiredResumedAfter()[i],
                context.resumeBeforePause()[i], validResumes, closesResume);
        }
        retainOpenResumes(validResumes);
        clearLifecycle();
        for (int i = 0; i < transitions.size(); i++) {
            apply(transitions.get(i), validResumes[i], closesResume[i]);
        }
        transitions.clear();
        advance(end);
        List<UsageHost.Row> rows = new ArrayList<>();
        addRows(rows, UsageHost.Dimension.CATEGORY, categoryMillis);
        addRows(rows, UsageHost.Dimension.APP, listedMillis);
        return Collections.unmodifiableList(rows);
    }

    private void match(Transition transition, int index, int requiredLiveAfter, int requiredResumedAfter,
            boolean resumeBeforePause, boolean[] validResumes, boolean[] closesResume) {
        Activity activity = transition.activity();
        switch (transition.event()) {
            case RESUMED -> {
                if (activity != null) {
                    int resumed = active.getOrDefault(activity, 0);
                    int paused = pendingPauses.getOrDefault(activity, 0);
                    // A later pause deficit forces additional paused-first instances. Those
                    // supply live instances without retaining a redundant paused sibling now.
                    int forcedPausedStarts = Math.max(0, requiredResumedAfter - (resumed + 1));
                    if (resumed + paused + forcedPausedStarts >= requiredLiveAfter) decrement(pendingPauses, activity);
                    active.put(activity, resumed + 1);
                    resumes.computeIfAbsent(activity, ignored -> new ArrayDeque<>()).addLast(index);
                }
            }
            case PAUSED -> {
                if (activity != null) {
                    // Later stops can require a new paused-first instance alongside a resumed one.
                    int resumed = active.getOrDefault(activity, 0);
                    int live = resumed + pendingPauses.getOrDefault(activity, 0);
                    int forcedPausedStarts = Math.max(0, requiredResumedAfter - Math.max(0, resumed - 1));
                    if (live + forcedPausedStarts >= requiredLiveAfter) {
                        matchClose(activity, index, validResumes, closesResume);
                    }
                    pendingPauses.merge(activity, 1, Integer::sum);
                }
            }
            case STOPPED -> {
                if (activity != null) {
                    // Preserve a paused instance only if the later resume can reuse it. When the
                    // later events require a new instance, this stop belongs to the paused one.
                    // A resumed sibling required by later pauses must also remain foreground.
                    int live = active.getOrDefault(activity, 0) + pendingPauses.getOrDefault(activity, 0);
                    if (resumeBeforePause && live > requiredLiveAfter + 1
                            && active.getOrDefault(activity, 0) > requiredResumedAfter) {
                        matchClose(activity, index, validResumes, closesResume);
                    } else if (!decrement(pendingPauses, activity)) matchClose(activity, index, validResumes, closesResume);
                }
            }
            case RESET -> {
                retainOpenResumes(validResumes);
                clearLifecycle();
            }
            case STARTUP -> clearLifecycle();
            default -> { }
        }
    }

    private void matchClose(Activity activity, int index, boolean[] validResumes, boolean[] closesResume) {
        if (!decrement(active, activity)) return;
        ArrayDeque<Integer> starts = resumes.get(activity);
        // Public events omit instance IDs. The latest unmatched resume is the conservative match
        // when an abrupt startup later invalidates another still-open same-class instance.
        validResumes[starts.removeLast()] = true;
        closesResume[index] = true;
        if (starts.isEmpty()) resumes.remove(activity);
    }

    private void retainOpenResumes(boolean[] validResumes) {
        for (ArrayDeque<Integer> starts : resumes.values()) {
            for (int index : starts) validResumes[index] = true;
        }
    }

    private void clearLifecycle() {
        active.clear();
        pendingPauses.clear();
        resumes.clear();
    }

    private void apply(Transition transition, boolean validResume, boolean closesResume) {
        advance(Math.min(end, Math.max(start, transition.time())));
        Activity activity = transition.activity();
        switch (transition.event()) {
            case RESUMED -> { if (validResume) active.merge(activity, 1, Integer::sum); }
            case PAUSED, STOPPED -> { if (closesResume) decrement(active, activity); }
            case SCREEN_ON -> interactive = true;
            case SCREEN_OFF -> interactive = false;
            case UNLOCKED -> unlocked = true;
            case LOCKED -> unlocked = false;
            case RESET -> active.clear();
            case STARTUP -> {
                active.clear();
                interactive = true;
                unlocked = true;
            }
        }
    }

    private LifecycleContext lifecycleContext() {
        // Public usage events identify the class. Reuse a paused instance on RESUMED unless later
        // events for that class need an additional instance to account for a pause or stop.
        int[] requiredLiveAfter = new int[transitions.size()];
        int[] requiredResumedAfter = new int[transitions.size()];
        boolean[] resumeBeforePause = new boolean[transitions.size()];
        Map<Activity, ActivityRequirements> requirements = new HashMap<>();
        Map<Activity, Event> nextStateChange = new HashMap<>();
        for (int i = transitions.size() - 1; i >= 0; i--) {
            Transition transition = transitions.get(i);
            if (transition.event() == Event.RESET || transition.event() == Event.STARTUP) {
                requirements.clear();
                nextStateChange.clear();
            }
            Activity activity = transition.activity();
            if (activity == null) continue;
            ActivityRequirements after = requirements.getOrDefault(activity, ActivityRequirements.NONE);
            requiredLiveAfter[i] = after.live();
            requiredResumedAfter[i] = after.resumed();
            resumeBeforePause[i] = nextStateChange.get(activity) == Event.RESUMED;
            ActivityRequirements before = switch (transition.event()) {
                case RESUMED -> {
                    yield new ActivityRequirements(Math.max(0, after.resumed() - 1), Math.max(0, after.live() - 1));
                }
                case PAUSED -> new ActivityRequirements(after.resumed() + 1, Math.max(after.live(), after.resumed() + 1));
                case STOPPED -> new ActivityRequirements(after.resumed(), after.live() + 1);
                default -> after;
            };
            requirements.put(activity, before);
            if (transition.event() == Event.RESUMED || transition.event() == Event.PAUSED) {
                nextStateChange.put(activity, transition.event());
            }
        }
        return new LifecycleContext(requiredLiveAfter, requiredResumedAfter, resumeBeforePause);
    }

    private record Activity(String app, String name) {}

    private record Transition(long time, Event event, Activity activity) {}

    private record LifecycleContext(int[] requiredLiveAfter, int[] requiredResumedAfter, boolean[] resumeBeforePause) {}

    private record ActivityRequirements(int resumed, int live) {
        private static final ActivityRequirements NONE = new ActivityRequirements(0, 0);
    }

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
            (int) Math.min(UsageHost.MAX_MINUTES_PER_ROW, TimeUnit.MILLISECONDS.toMinutes(millis)))));
    }
}
