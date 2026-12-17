package io.github.mymayankyadav.lemma.browser;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** A40: the shard choice of BrowserEntryInstrumentation, on the JVM (app/browser/test/check.sh). */
public final class BrowserEntryShardsTest {
    public static void main(String[] args) {
        everyStepRunsInExactlyOneShardInSuiteOrder();
        oneShardIsTheWholeSuite();
        unshardedRunsHaveNoPlan();
        argumentsAreRead();
        badArgumentsAreRefused();
        badSuitesAreRefused();
        digestAndPlanLineAreStable();
        testsSelectNamedStepsInSuiteOrder();
        badTestsAreRefused();
        failuresAreReportedTogether();
        System.out.println("BrowserEntryShardsTest passed");
    }

    private static List<String> suite(int size) {
        List<String> names = new ArrayList<>();
        for (int index = 0; index < size; index++) names.add("Step" + index);
        return names;
    }

    private static void everyStepRunsInExactlyOneShardInSuiteOrder() {
        for (int size : new int[] {1, 2, 5, 15, 16, 40}) {
            List<String> names = suite(size);
            for (int count = 1; count <= Math.min(size, 5); count++) {
                for (int offset = 0; offset <= 4; offset++) {
                    Map<String, Integer> seen = new HashMap<>();
                    int smallest = Integer.MAX_VALUE;
                    int largest = 0;
                    for (int index = 0; index < count; index++) {
                        List<String> selected = BrowserEntryShards.select(names, count, index, offset);
                        check(!selected.isEmpty(), "A shard selected nothing");
                        smallest = Math.min(smallest, selected.size());
                        largest = Math.max(largest, selected.size());
                        int previous = -1;
                        for (String name : selected) {
                            check(seen.put(name, index) == null, name + " ran in two shards");
                            int position = names.indexOf(name);
                            check(position > previous, "A shard changed the suite order");
                            previous = position;
                        }
                    }
                    assertEquals(size, seen.size());
                    check(largest - smallest <= 1, "Shard sizes differ by more than one");
                }
            }
        }
        // The offset regroups the steps: the same step lands in another shard.
        List<String> names = suite(15);
        check(!BrowserEntryShards.select(names, 3, 0, 0).equals(BrowserEntryShards.select(names, 3, 0, 1)),
                "shardOffset did not regroup the suite");
        assertEquals(List.of("Step0", "Step3", "Step6", "Step9", "Step12"), BrowserEntryShards.select(names, 3, 0, 0));
        assertEquals(List.of("Step2", "Step5", "Step8", "Step11", "Step14"), BrowserEntryShards.select(names, 3, 0, 1));
    }

    private static void oneShardIsTheWholeSuite() {
        List<String> names = suite(15);
        assertEquals(names, BrowserEntryShards.select(names, 1, 0, 0));
        assertEquals(names, BrowserEntryShards.select(names, 1, 0, 3));
        assertEquals(List.of(), BrowserEntryShards.select(List.of(), 1, 0, 0));
    }

    private static void unshardedRunsHaveNoPlan() {
        check(BrowserEntryShards.parse(null, null, null) == null, "No arguments must mean the unsharded run");
    }

    private static void argumentsAreRead() {
        BrowserEntryShards.Plan plan = BrowserEntryShards.parse("3", "2", null);
        assertEquals(3, plan.count);
        assertEquals(2, plan.index);
        assertEquals(0, plan.offset);
        assertEquals(1, BrowserEntryShards.parse("3", "0", "1").offset);
    }

    private static void badArgumentsAreRefused() {
        String[][] bad = {
            {"3", null, null}, {null, "0", null}, {null, null, "1"}, {null, "0", "1"}, {"3", null, "1"},
            {"0", "0", null}, {"17", "0", null}, {"3", "3", null}, {"3", "-1", null}, {"3", "0", "-1"},
            {"three", "0", null}, {"3", "", null}, {"3", "1 ", null}, {"+3", "0", null}, {"3", "0", "x"},
        };
        for (String[] arguments : bad) {
            refused(() -> BrowserEntryShards.parse(arguments[0], arguments[1], arguments[2]),
                    String.join("/", String.valueOf(arguments[0]), String.valueOf(arguments[1]),
                            String.valueOf(arguments[2])));
        }
        refused(() -> BrowserEntryShards.select(suite(15), 0, 0, 0), "zero shards");
        refused(() -> BrowserEntryShards.select(suite(15), 3, 3, 0), "index past the end");
        refused(() -> BrowserEntryShards.select(suite(15), 3, 0, -1), "negative offset");
        refused(() -> BrowserEntryShards.select(suite(2), 3, 0, 0), "more shards than steps");
    }

    private static void badSuitesAreRefused() {
        refused(() -> BrowserEntryShards.select(List.of("A", "B", "A"), 1, 0, 0), "repeated step");
        refused(() -> BrowserEntryShards.select(List.of("A", "B,C"), 1, 0, 0), "comma in a step name");
        refused(() -> BrowserEntryShards.select(List.of("A", "B C"), 1, 0, 0), "space in a step name");
        refused(() -> BrowserEntryShards.select(List.of("A", ""), 1, 0, 0), "empty step name");
    }

    private static void digestAndPlanLineAreStable() {
        // sha256sum of "A\nB" (no trailing newline).
        assertEquals("23519a43c66b4c342f25b32e09797ec5f3fc0be388cd8243fb3449afbdce4013",
                BrowserEntryShards.digest(List.of("A", "B")));
        check(!BrowserEntryShards.digest(List.of("A", "B")).equals(BrowserEntryShards.digest(List.of("B", "A"))),
                "The digest ignored the suite order");
        List<String> names = List.of("A", "B", "C");
        BrowserEntryShards.Plan plan = BrowserEntryShards.parse("2", "1", "0");
        assertEquals("plan index=1 of=2 offset=0 selected=1 total=3 digest=" + BrowserEntryShards.digest(names)
                        + " steps=B suite=A,B,C",
                BrowserEntryShards.planLine(plan, names, BrowserEntryShards.select(names, 2, 1, 0)));
    }

    private static void refused(Runnable action, String what) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            check(expected.getMessage() != null && !expected.getMessage().isEmpty(), "Refusal without a reason: " + what);
            return;
        }
        throw new AssertionError("Not refused: " + what);
    }

    private static void testsSelectNamedStepsInSuiteOrder() {
        check(BrowserEntryShards.parseTests(null) == null, "No tests argument must mean no focus");
        List<String> names = suite(6);
        // Suite order, not the order of the list; the three ways of writing a step name; spaces ignored.
        List<String> tests = BrowserEntryShards.parseTests(
                " Step4, io.github.mymayankyadav.lemma.browser.Step1 ,BrowserEntryInstrumentation#Step3,");
        assertEquals(List.of("Step4", "Step1", "Step3"), tests);
        assertEquals(List.of("Step1", "Step3", "Step4"), BrowserEntryShards.focus(names, tests));
        assertEquals(List.of("Step0"), BrowserEntryShards.focus(names, BrowserEntryShards.parseTests(
                "io.github.mymayankyadav.lemma.browser.BrowserEntryInstrumentation#Step0")));
        assertEquals(names, BrowserEntryShards.focus(names, names));
        assertEquals("focus selected=2 total=6 digest=" + BrowserEntryShards.digest(names) + " steps=Step1,Step3",
                BrowserEntryShards.focusLine(names, List.of("Step1", "Step3")));
    }

    private static void badTestsAreRefused() {
        refused(() -> BrowserEntryShards.parseTests(""), "empty tests");
        refused(() -> BrowserEntryShards.parseTests(" , ,"), "only commas");
        refused(() -> BrowserEntryShards.parseTests("Step1,BrowserEntryInstrumentation#Step1"), "repeated step");
        refused(() -> BrowserEntryShards.parseTests("Step2#run"), "method of another class");
        refused(() -> BrowserEntryShards.parseTests("BrowserEntryInstrumentation#Step1#x"), "two hashes");
        refused(() -> BrowserEntryShards.parseTests("Step1;rm"), "bad character");
        refused(() -> BrowserEntryShards.parseTests("Step1."), "trailing dot");
        List<String> many = suite(BrowserEntryShards.MAX_TESTS + 1);
        refused(() -> BrowserEntryShards.parseTests(String.join(",", many)), "too many");
        refused(() -> BrowserEntryShards.focus(suite(3), List.of("Step1", "Step9")), "unknown step");
        refused(() -> BrowserEntryShards.focus(List.of("Step0", "Step0"), List.of("Step0")), "repeating suite");
    }

    /** Keep-going: every failed step is reported, and its reason line stays one line the merge job can ignore. */
    private static void failuresAreReportedTogether() {
        String why = BrowserEntryShards.reasonLine(2, "Step4", new AssertionError("first line\nsecond line"));
        assertEquals("why index=2 step=Step4 java.lang.AssertionError: first line second line", why);
        check(!why.matches("fail index=\\d+ step=[A-Za-z0-9_-]+\\s*"), "A reason line looks like a fail line");
        String noMessage = BrowserEntryShards.reasonLine(0, "Step1", new IllegalStateException());
        assertEquals("why index=0 step=Step1 java.lang.IllegalStateException", noMessage);
        String longReason = BrowserEntryShards.reasonLine(0, "Step1", new RuntimeException("x".repeat(1000)));
        check(longReason.length() <= "why index=0 step=Step1 ".length() + BrowserEntryShards.MAX_REASON,
                "A reason line is too long");

        List<BrowserEntryShards.Failure> one = List.of(new BrowserEntryShards.Failure("Step4", "stack4"));
        assertEquals("A7_FAIL step=Step4 stack4", BrowserEntryShards.failureReport(one));
        List<BrowserEntryShards.Failure> two = List.of(new BrowserEntryShards.Failure("Step4", "stack4"),
                new BrowserEntryShards.Failure("Step7", "stack7"));
        assertEquals("A7_FAIL 2 steps failed: Step4, Step7\n\nstep=Step4 stack4\n\nstep=Step7 stack7",
                BrowserEntryShards.failureReport(two));
        try {
            BrowserEntryShards.failureReport(List.of());
            throw new AssertionError("An empty failure report was accepted");
        } catch (IllegalArgumentException expected) {
            // Nothing failed, so there is nothing to report.
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void assertEquals(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError("Expected " + expected + " but was " + actual);
    }
}
