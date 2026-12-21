package io.github.mymayankyadav.lemma.bridge;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** OS-L94 contract. Android never puts an attachment in an intent URL or a bridge payload. */
public final class ShareIntakeAdapter {
    public static final String ENDPOINT = "https://localhost/_lemma/selection";
    public static final String HEADER = "X-Lemma-Attachment";
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_-]{1,128}");

    private ShareIntakeAdapter() {}

    public static boolean validRef(String value) {
        return value != null && IDENTIFIER.matcher(value).matches();
    }

    public static boolean allowsRead(String url, String method, String ref, boolean navigation, boolean redirect,
                                     Map<String, String> headers) {
        if (!ENDPOINT.equals(url) || !"GET".equals(method) || navigation || redirect || !validRef(ref)) return false;
        for (var entry : headers.entrySet()) {
            if ("Range".equalsIgnoreCase(entry.getKey())) return false;
            if ("Origin".equalsIgnoreCase(entry.getKey()) && !"https://localhost".equals(entry.getValue())) return false;
            if ("Sec-Fetch-Site".equalsIgnoreCase(entry.getKey()) && !"same-origin".equals(entry.getValue())) return false;
        }
        return true;
    }

    public static boolean enabled(JSONObject options) { return Boolean.TRUE.equals(options.opt("fileIntake")); }
    public static boolean picker(JSONObject options) { return enabled(options) && Boolean.TRUE.equals(options.opt("picker")); }

    public static boolean permitted(JSONObject options, String owner) {
        return !owner.isEmpty() && owner.equals(options.opt("session"));
    }

    public static JSONObject batch(String id, JSONArray items, int droppedCount) throws JSONException {
        JSONObject result = new JSONObject().put("id", id).put("kind", "file").put("references", items);
        if (droppedCount > 0) result.put("droppedCount", droppedCount);
        return result;
    }

    public static JSONObject item(String ref, String name, String mime, long size, String source, String status)
            throws JSONException {
        JSONObject result = new JSONObject().put("transientRef", ref).put("displayName", name)
            .put("declaredType", mime).put("size", size).put("source", source).put("accessState", status);
        if ("denied".equals(status)) {
            String reason = size > ShareFilePolicy.MAX_BYTES ? "too_large"
                : "application/octet-stream".equals(mime) ? "unsupported_type" : "unreadable";
            result.put("reason", reason);
        }
        return result;
    }

    /** Unknown, stale or malformed acknowledgments cannot revoke an entire delivery. */
    public static List<String> acknowledged(JSONObject options) {
        List<String> result = new ArrayList<>();
        JSONArray refs = options.optJSONArray("references");
        if (refs == null || refs.length() > ShareFilePolicy.LIMIT) return result;
        for (int i = 0; i < refs.length(); i++) {
            JSONObject ack = refs.optJSONObject(i);
            if (ack == null || !(ack.opt("transientRef") instanceof String ref) || !validRef(ref)) continue;
            if ("discarded".equals(ack.opt("disposition")) || "consumed".equals(ack.opt("disposition"))) {
                result.add(ref);
            }
        }
        return result;
    }
}
