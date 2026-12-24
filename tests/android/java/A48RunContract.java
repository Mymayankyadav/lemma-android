package io.github.mymayankyadav.lemma.bridge;

import org.json.JSONObject;

/** Host-side OS-L91 contract. Only the two public identifiers may be accepted from core. */
public final class A48RunContract {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("Unexpected OS-L91 handoff");
    }

    public static void main(String[] args) throws Exception {
        JSONObject fixture = new JSONObject(args[0]);
        check(SearchRunAdapter.valid(fixture));
        check(!SearchRunAdapter.available());
        check(!SearchRunAdapter.open("current", fixture));
        String expectedTask = fixture.getString("task");
        String expectedRun = fixture.getString("run");
        int[] calls = {0};
        SearchRunAdapter.install(new SearchRunAdapter.Host() {
            @Override public boolean available() { return true; }
            @Override public boolean open(String owner, String task, String run) {
                calls[0]++;
                return owner.equals("current") && task.equals(expectedTask) && run.equals(expectedRun);
            }
        });
        check(!SearchRunAdapter.open("", fixture));
        for (String unexpected : new String[] {"owner", "tab", "revision", "script", "url", "return", "approval", "input"}) {
            check(!SearchRunAdapter.open("current", new JSONObject(fixture.toString()).put(unexpected, "extra")));
        }
        for (String bad : new String[] {"short", "a".repeat(97), "with a space", "task.test", "query&run=x"}) {
            check(!SearchRunAdapter.open("current", new JSONObject(fixture.toString()).put("task", bad)));
        }
        for (String bad : new String[] {"", "1-1-1-1-1", "unsafe", fixture.getString("run").toUpperCase(java.util.Locale.ROOT)}) {
            check(!SearchRunAdapter.open("current", new JSONObject(fixture.toString()).put("run", bad)));
        }
        check(!SearchRunAdapter.open("current", new JSONObject().put("run", fixture.getString("run"))));
        check(!SearchRunAdapter.open("current", new JSONObject(fixture.toString()).put("task", 12345678)));
        check(calls[0] == 0);
        check(SearchRunAdapter.open("current", fixture));
        check(calls[0] == 1);
        System.out.println("OS-L91 fixture accepted, invalid or over-specified routes rejected");
    }
}
