package io.github.mymayankyadav.lemma.browser.securefill;

import org.json.JSONObject;

/** Safe public target metadata emitted by B23; it never reads or publishes a field's contents. */
public final class MaskedFillTarget {
    private MaskedFillTarget() {}

    public static String kind(JSONObject entry) {
        if (!"••••".equals(entry.opt("value"))) return null;
        Object role = entry.opt("role");
        if (!"textbox".equals(role) && !"spinbutton".equals(role)
                && !"combobox".equals(role) && !"searchbox".equals(role)) return null;
        Object name = entry.opt("name");
        if ("One-time code".equals(name)) return "code";
        return "Password field".equals(name) ? "password" : null;
    }

    public static boolean allowsCommand(String fillKind, String command, String requestedKind) {
        if (fillKind == null) return !"secure_fill".equals(command);
        return "secure_fill".equals(command) && fillKind.equals(requestedKind);
    }
}
