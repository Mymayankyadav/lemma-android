package io.github.mymayankyadav.lemma.browser.mini;

import java.util.Set;
import org.json.JSONObject;

/** Validate every field before any part of a frame can enter a queue or a saved reference. */
public final class LineFrame {
    private static final Set<String> PLACES = Set.of("today", "tutor", "life", "web");
    private static final Set<String> FLAGS = Set.of("hasBar", "open", "bubble", "web", "sheet", "tablet");
    private static final Set<String> BOXES = Set.of("bar", "answer", "slot", "webField", "openPage");

    private LineFrame() {}

    public static boolean valid(JSONObject value) {
        if (value == null || !value.has("hasBar") || !value.has("open") || !value.has("bubble")
                || !number(value.opt("keyboard"), 0)) return false;
        JSONObject places = value.optJSONObject("places");
        if (places == null || places.length() != PLACES.size()) return false;
        for (String name : PLACES) if (!box(places.opt(name))) return false;
        for (var names = value.keys(); names.hasNext();) {
            String name = names.next();
            if ("places".equals(name) || "keyboard".equals(name)) continue;
            if (FLAGS.contains(name)) {
                if (!(value.opt(name) instanceof Boolean)) return false;
            } else if (!BOXES.contains(name) || !box(value.opt(name))) return false;
        }
        return true;
    }

    private static boolean box(Object item) {
        if (item == JSONObject.NULL) return true;
        return item instanceof JSONObject box && box.length() == 4
                && number(box.opt("x"), -8192) && number(box.opt("y"), -8192)
                && number(box.opt("w"), 1) && number(box.opt("h"), 1);
    }

    private static boolean number(Object item, double lower) {
        if (!(item instanceof Number n)) return false;
        double value = n.doubleValue();
        return Double.isFinite(value) && value >= lower && value <= 8192;
    }
}
