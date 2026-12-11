package io.github.mymayankyadav.lemma.gateway;

import java.math.BigDecimal;
import org.json.JSONArray;
import org.json.JSONObject;

public final class BrowserViewStepsTest {
    private static JSONObject step(String kind) throws Exception { return new JSONObject().put("kind", kind); }
    private static JSONObject args(JSONArray steps) throws Exception { return new JSONObject().put("steps", steps); }

    private static void expect(boolean accepted, JSONObject step) throws Exception {
        if (BrowserViewSteps.validArgs(args(new JSONArray().put(step))) != accepted) {
            throw new AssertionError("Unexpected view admission for " + step.opt("kind") + ": " + accepted);
        }
    }

    public static void main(String[] args) throws Exception {
        var say = step("say").put("text", "😀".repeat(4000));
        expect(true, say);
        expect(false, step("say").put("text", "😀".repeat(4001)));
        expect(false, step("say").put("text", ""));
        expect(false, step("say").put("text", JSONObject.NULL));
        expect(false, step("say").put("text", "x").put("refs", JSONObject.NULL));
        var ref = new JSONObject().put("n", 1).put("element_id", "pm:a");
        var refs = new JSONArray().put(ref);
        say.put("refs", refs);
        expect(true, say);
        ref.put("quote", "😀".repeat(200));
        expect(true, say);
        ref.put("quote", "x".repeat(201));
        expect(false, say);
        ref.remove("quote");
        for (Object invalid : new Object[]{"1", 0, 1.2, 2147483648L, new BigDecimal("1.000000000000000000001")}) {
            ref.put("n", invalid);
            expect(false, say);
        }
        ref.put("n", new BigDecimal("2147483647.0"));
        expect(true, say);
        ref.put("extra", "x");
        expect(false, say);

        for (String kind : new String[]{"dim", "hide", "highlight"}) {
            var ids = new JSONArray();
            var overlay = step(kind).put("element_ids", ids).put("reason", "");
            expect(true, overlay);
            for (int i = 0; i < 50; i++) ids.put("pm:1.a_:-");
            overlay.put("reason", "😀".repeat(80));
            expect(true, overlay);
            ids.put("pm:a");
            expect(false, overlay);
            overlay.put("element_ids", new JSONArray()).put("reason", "a".repeat(81));
            expect(false, overlay);
        }
        expect(true, step("scroll_to").put("element_id", "pm:" + "a".repeat(128)));
        for (String badId : new String[]{"pm:" + "a".repeat(129), "pm:", "pm:_a", "pm:a\n", "css:.link", "PM:a"}) {
            expect(false, step("scroll_to").put("element_id", badId));
        }
        expect(true, step("clear_marks"));
        expect(false, step("clear_marks").put("text", "extra"));

        var rect = new JSONObject().put("x", 0).put("y", 2147483647).put("w", 4).put("h", 1);
        var capture = new JSONObject().put("capture_id", "11bb22cc-00ab-0001-9999-0123456789ab").put("rect", rect);
        var target = new JSONObject().put("element_id", "pm:row");
        var mark = new JSONObject().put("type", "box").put("target", capture);
        var marks = new JSONArray().put(mark);
        var annotate = step("annotate").put("marks", marks);
        expect(true, annotate);
        rect.put("x", -1);
        expect(false, annotate);
        rect.put("x", 0).put("z", 0);
        expect(false, annotate);
        rect.remove("z");
        capture.put("element_id", "pm:row");
        expect(false, annotate);
        capture.remove("element_id");
        capture.put("capture_id", "11BB22CC-00AB-0001-9999-0123456789AB");
        expect(false, annotate);
        mark.put("target", target);
        for (String type : new String[]{"box", "underline", "arrow"}) {
            mark.put("type", type);
            expect(true, annotate);
        }
        mark.put("type", "pin");
        expect(false, annotate);
        mark.put("n", 1);
        expect(true, annotate);
        mark.put("type", "label");
        expect(false, annotate);
        for (String badLabel : new String[]{"", "a".repeat(81), "\u2068plan", "open https://host", "HtTp:host",
                "visit\u00a0//host", "a.example", "127.0.0.1", "<tag>", "[open](x)", "&amp;", "**bold**",
                "_title_", "# title", "javascript:x", "mark\u0001", "\u202eplan", "~~old~~"}) {
            mark.put("label", badLabel);
            expect(false, annotate);
        }
        mark.put("label", "😀".repeat(80));
        expect(true, annotate);
        mark.put("extra", true);
        expect(false, annotate);
        mark.remove("extra");
        for (int i = 1; i < 12; i++) marks.put(mark);
        expect(true, annotate);
        marks.put(mark);
        expect(false, annotate);
        expect(false, step("annotate").put("marks", new JSONArray()));

        var batch = new JSONArray();
        if (BrowserViewSteps.validArgs(args(batch))) throw new AssertionError("empty view batch");
        for (int count = 0; count < 5; count++) batch.put(step("clear_marks"));
        if (!BrowserViewSteps.validArgs(args(batch))) throw new AssertionError("five view steps");
        if (BrowserViewSteps.validArgs(args(batch).put("snapshot_ref", "drive"))) throw new AssertionError("extra arg");
        batch.put(step("clear_marks"));
        if (BrowserViewSteps.validArgs(args(batch))) throw new AssertionError("six view steps");
        if (BrowserViewSteps.validArgs(args(new JSONArray().put(1)))) throw new AssertionError("non-object step");
        System.out.println("A27_VIEW_SCHEMA_PASS");
    }
}
