package io.github.mymayankyadav.lemma.browser.mini;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import org.json.JSONObject;
import org.junit.Test;

public final class LineFrameTest {
    private static JSONObject box() throws Exception {
        return new JSONObject().put("x", -1.25).put("y", 4).put("w", 91).put("h", 48);
    }

    private static JSONObject frame() throws Exception {
        return new JSONObject().put("hasBar", true).put("open", false).put("bubble", false)
                .put("keyboard", 0).put("bar", box()).put("answer", JSONObject.NULL)
                .put("slot", JSONObject.NULL).put("places", new JSONObject().put("today", box())
                        .put("tutor", box()).put("life", box()).put("web", JSONObject.NULL));
    }

    @Test public void acceptsGeometryFromBothWorkspaceVersions() throws Exception {
        assertTrue(LineFrame.valid(frame()));
        assertTrue(LineFrame.valid(frame().put("web", true).put("tablet", false).put("sheet", false)
                .put("keyboard", 302.5).put("webField", box()).put("openPage", box())));
    }

    @Test public void rejectsTextAndUnknownFieldsAtEveryLevel() throws Exception {
        for (String field : List.of("address", "title", "text", "url", "secret", "other")) {
            assertFalse(LineFrame.valid(frame().put(field, "fixture")));
            assertFalse(LineFrame.valid(frame().put("bar", box().put(field, true))));
            var nested = frame();
            nested.getJSONObject("places").put(field, box());
            assertFalse(LineFrame.valid(nested));
            var replaced = frame();
            replaced.getJSONObject("places").getJSONObject("today").put(field, "fixture");
            assertFalse(LineFrame.valid(replaced));
        }
        var missing = frame();
        missing.getJSONObject("places").remove("web");
        assertFalse(LineFrame.valid(missing));
    }

    @Test public void rejectsCoercionOverflowAndPartialBoxes() throws Exception {
        for (Object bad : List.of("10", true, new JSONObject(), new BigDecimal("1e9999"), -1, 9000)) {
            assertFalse(LineFrame.valid(frame().put("keyboard", bad)));
            assertFalse(LineFrame.valid(frame().put("openPage", box().put("h", bad))));
        }
        assertFalse(LineFrame.valid(frame().put("bubble", "false")));
        assertFalse(LineFrame.valid(frame().put("slot", "Title")));
        assertFalse(LineFrame.valid(frame().put("answer", new JSONObject().put("x", 2))));
        assertFalse(LineFrame.valid(frame().put("webField", box().put("w", 0))));
    }
}
