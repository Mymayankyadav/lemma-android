package io.github.mymayankyadav.lemma.browser;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/**
 * A40: which steps of BrowserEntryInstrumentation one shard runs. Plain Java with no Android types, so
 * app/browser/test/check.sh tests it on the JVM.
 *
 * <p>The suite is an ordered list of named steps. A shard keeps the step at suite position {@code i} when
 * {@code (i + offset) % count == index}, in suite order, so the steps that one shard runs keep their order from the
 * unsharded run (MiniKitInstrumentation still runs after every step that resets the fixture tabs).
 */
public final class BrowserEntryShards {
    /** Logcat tag of the shard lines that browser-device's merge job reads. */
    public static final String TAG = "LemmaShard";
    /** More shards than this is a typing mistake, not a plan. */
    public static final int MAX_SHARDS = 16;

    private BrowserEntryShards() {}

    /** One shard of the suite, as the instrumentation arguments ask for it. */
    public static final class Plan {
        public final int count;
        public final int index;
        public final int offset;

        Plan(int count, int index, int offset) {
            this.count = count;
            this.index = index;
            this.offset = offset;
        }
    }

    /**
     * Reads the instrumentation arguments {@code numShards}, {@code shardIndex} and {@code shardOffset}. Returns
     * {@code null} when none is given (the unsharded run, exactly as before A40). Anything else that is not a valid
     * shard is refused with a message that names the problem.
     */
    public static Plan parse(String numShards, String shardIndex, String shardOffset) {
        if (numShards == null && shardIndex == null && shardOffset == null) return null;
        if (numShards == null || shardIndex == null) {
            throw new IllegalArgumentException("numShards and shardIndex must be given together");
        }
        int count = integer("numShards", numShards);
        int index = integer("shardIndex", shardIndex);
        int offset = shardOffset == null ? 0 : integer("shardOffset", shardOffset);
        check(count, index, offset);
        return new Plan(count, index, offset);
    }

    /** The steps of {@code suite} that shard {@code index} of {@code count} runs, in suite order. */
    public static List<String> select(List<String> suite, int count, int index, int offset) {
        check(count, index, offset);
        if (new HashSet<>(suite).size() != suite.size()) throw new IllegalArgumentException("Step names repeat");
        for (String name : suite) {
            // The plan line separates names with commas and fields with spaces.
            if (!name.matches("[A-Za-z0-9_]+")) throw new IllegalArgumentException("Bad step name: " + name);
        }
        if (!suite.isEmpty() && count > suite.size()) {
            throw new IllegalArgumentException("numShards " + count + " is more than the " + suite.size() + " steps");
        }
        List<String> selected = new ArrayList<>();
        for (int position = 0; position < suite.size(); position++) {
            if ((position + offset) % count == index) selected.add(suite.get(position));
        }
        return selected;
    }

    /** Most names one {@code tests} argument may list; browser-device's input is capped at 500 characters anyway. */
    public static final int MAX_TESTS = 40;

    /**
     * Reads the instrumentation argument {@code tests}: a comma-separated list of steps to run, for browser-device's
     * {@code tests} input. Returns {@code null} when it is absent (every other run, exactly as before). Each entry is a
     * step name ({@code BrowserStateInstrumentation}, {@code filtersResolveToTheBrowser}), optionally with its package
     * ({@code io.github.mymayankyadav.lemma.browser.A26MediaInstrumentation}) or as a method of the entry point
     * ({@code BrowserEntryInstrumentation#filtersResolveToTheBrowser}), the way a JUnit class filter is written.
     * Whitespace around an entry is ignored. An empty list, a repeated step or a malformed entry is refused.
     */
    public static List<String> parseTests(String tests) {
        if (tests == null) return null;
        List<String> names = new ArrayList<>();
        for (String raw : tests.split(",", -1)) {
            String entry = raw.trim();
            if (entry.isEmpty()) continue;
            if (!entry.matches("[A-Za-z0-9_.$#]+")) throw new IllegalArgumentException("Bad test name: " + entry);
            String name = entry;
            int hash = entry.indexOf('#');
            if (hash >= 0) {
                String owner = entry.substring(0, hash);
                String simple = owner.substring(owner.lastIndexOf('.') + 1);
                if (!simple.equals("BrowserEntryInstrumentation") || entry.indexOf('#', hash + 1) >= 0) {
                    throw new IllegalArgumentException(
                            "Only BrowserEntryInstrumentation#<step> is a method name: " + entry);
                }
                name = entry.substring(hash + 1);
            } else {
                name = entry.substring(entry.lastIndexOf('.') + 1);
            }
            if (!name.matches("[A-Za-z0-9_]+")) throw new IllegalArgumentException("Bad test name: " + entry);
            if (names.contains(name)) throw new IllegalArgumentException("Test named twice: " + name);
            names.add(name);
        }
        if (names.isEmpty()) throw new IllegalArgumentException("tests is given but names no step");
        if (names.size() > MAX_TESTS) {
            throw new IllegalArgumentException("tests names " + names.size() + " steps, more than " + MAX_TESTS);
        }
        return names;
    }

    /**
     * The steps of {@code suite} that {@code tests} names, in suite order (not the order of the list), so a step that
     * relies on an earlier one still runs after it. A name that is not a step of this suite is refused with the suite's
     * step names, so a typing mistake never runs nothing or the whole suite.
     */
    public static List<String> focus(List<String> suite, List<String> tests) {
        if (new HashSet<>(suite).size() != suite.size()) throw new IllegalArgumentException("Step names repeat");
        List<String> unknown = new ArrayList<>();
        for (String name : tests) {
            if (!suite.contains(name)) unknown.add(name);
        }
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("Not a step of this suite: " + String.join(",", unknown) + " (steps: "
                    + String.join(",", suite) + ")");
        }
        List<String> selected = new ArrayList<>();
        for (String name : suite) {
            if (tests.contains(name)) selected.add(name);
        }
        return selected;
    }

    /** The one line a run with {@code tests} writes before its first step (its pass and fail lines use index 0). */
    public static String focusLine(List<String> suite, List<String> selected) {
        return "focus selected=" + selected.size() + " total=" + suite.size() + " digest=" + digest(suite) + " steps="
                + String.join(",", selected);
    }

    /** SHA-256, in lower-case hex, of the step names joined by newlines. */
    public static String digest(List<String> suite) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(String.join("\n", suite).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte value : hash) hex.append(String.format("%02x", value & 0xff));
            return hex.toString();
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException(missing);
        }
    }

    /** The one plan line each shard writes before its first step. */
    public static String planLine(Plan plan, List<String> suite, List<String> selected) {
        return "plan index=" + plan.index + " of=" + plan.count + " offset=" + plan.offset + " selected="
                + selected.size() + " total=" + suite.size() + " digest=" + digest(suite) + " steps="
                + String.join(",", selected) + " suite=" + String.join(",", suite);
    }

      /** A step that failed, with its stack trace. */
    public record Failure(String step, String stack) {}

    /** Longest reason that a {@code why} line carries; the full stack is in the result stream. */
    public static final int MAX_REASON = 300;

    /**
     * The error-level line written after a step's {@code fail} line: {@code why index=<i> step=<name> <reason>}, where
     * the reason is the exception's class and message on one line. browser-device's merge job prints it with the
     * failure. Older merge jobs match only {@code fail} lines and skip it.
     */
    public static String reasonLine(int index, String step, Throwable failure) {
        String message = failure.getMessage();
        String reason = failure.getClass().getName() + (message == null ? "" : ": " + message);
        reason = reason.replaceAll("\\s+", " ").trim();
        if (reason.length() > MAX_REASON) reason = reason.substring(0, MAX_REASON - 3) + "...";
        return "why index=" + index + " step=" + step + " " + reason;
    }

    /**
     * The result stream of a run with failed steps. One failure keeps the line from before keep-going,
     * {@code A7_FAIL step=<name> <stack>}. More than one starts with {@code A7_FAIL <k> steps failed: <names>}, then
     * one {@code step=<name> <stack>} block per failure, in the order the steps ran.
     */
    public static String failureReport(List<Failure> failures) {
        if (failures.isEmpty()) throw new IllegalArgumentException("No failures to report");
        if (failures.size() == 1) return "A7_FAIL step=" + failures.get(0).step() + " " + failures.get(0).stack();
        List<String> names = new ArrayList<>();
        for (Failure failure : failures) names.add(failure.step());
        StringBuilder report = new StringBuilder("A7_FAIL " + failures.size() + " steps failed: " + String.join(", ", names));
        for (Failure failure : failures) report.append("\n\nstep=").append(failure.step()).append(' ').append(failure.stack());
        return report.toString();
    }

  private static void check(int count, int index, int offset) {
        if (count < 1 || count > MAX_SHARDS) {
            throw new IllegalArgumentException("numShards must be 1 to " + MAX_SHARDS + ", not " + count);
        }
        if (index < 0 || index >= count) {
            throw new IllegalArgumentException("shardIndex must be 0 to " + (count - 1) + ", not " + index);
        }
        if (offset < 0) throw new IllegalArgumentException("shardOffset must not be negative, not " + offset);
    }

    private static int integer(String name, String value) {
        if (!value.matches("[0-9]{1,4}")) throw new IllegalArgumentException(name + " is not a whole number: " + value);
        return Integer.parseInt(value);
    }
}
