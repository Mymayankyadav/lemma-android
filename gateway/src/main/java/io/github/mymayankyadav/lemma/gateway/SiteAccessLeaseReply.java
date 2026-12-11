package io.github.mymayankyadav.lemma.gateway;

import static io.github.mymayankyadav.lemma.gateway.WireValues.*;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** The OS-L60 RPC returns one transaction's policy, groups and active grant rows. */
final class SiteAccessLeaseReply {
    static SiteAccessLease.Snapshot fetch(CoreAccess core, CoreAccess.Credentials credentials, UUID phone,
            String defaultsRevision, long started) throws IOException {
        UUID owner = credentials.owner();
        var fields = put(put(new JSONObject(), "p_expected_owner", owner.toString()), "p_phone", phone.toString());
        String body = core.request(credentials, "/rest/v1/rpc/life_site_access_lease", fields);
        try {
            var obj = new JSONObject(body);
            long epoch = integer(obj, "epoch");
            String revision = text(obj, "revision");
            var policy = obj.getJSONObject("policy");
            time(obj, "issued_at");
            if (!uuid(obj, "owner").equals(owner) || !uuid(obj, "phone").equals(phone) || epoch < 1
                    || !revision.matches("[a-f0-9]{64}") || !revision.equals(text(policy, "revision"))
                    || !defaultsRevision.equals(text(policy, "defaultsRevision"))) {
                throw new IOException("Site-access lease does not match the enrolled phone");
            }
            policy.getJSONArray("targets");
            var groups = obj.getJSONArray("groups");
            for (int i = 0; i < groups.length(); i++) {
                var row = groups.getJSONObject(i);
                uuid(row, "id");
                row.getJSONArray("sites");
            }
            var grants = obj.getJSONArray("grants");
            for (int i = 0; i < grants.length(); i++) {
                var row = grants.getJSONObject(i);
                if (!owner.equals(uuid(row, "user_id")) || !phone.equals(uuid(row, "phone_id"))
                        || row.get("revoked_at") != JSONObject.NULL) throw new IOException("Invalid lease grant");
            }
            var raw = fields(body);
            return new SiteAccessLease.Snapshot(owner, phone, epoch, revision, started,
                    raw.get("policy"), raw.get("groups"), raw.get("grants"));
        } catch (JSONException | RuntimeException malformed) {
            throw new IOException("Invalid site-access lease", malformed);
        }
    }

    // JSONObject.toString() rewrites escaping, member order and whitespace. Keep the exact slices
    // of the already parsed Core object so a consumer always sees exactly the original JSON values.
    private static Map<String, String> fields(String body) throws JSONException {
        var fields = new HashMap<String, String>();
        int pos = space(body, 0);
        if (body.charAt(pos++) != '{') throw new JSONException("Expected lease object");
        while (true) {
            int keyStart = space(body, pos);
            int keyEnd = stringEnd(body, keyStart);
            String key = new JSONArray("[" + body.substring(keyStart, keyEnd) + "]").getString(0);
            pos = space(body, keyEnd);
            if (body.charAt(pos++) != ':') throw new JSONException("Expected lease field");
            int start = space(body, pos);
            int depth = 0;
            pos = start;
            while (pos < body.length()) {
                char ch = body.charAt(pos);
                if (ch == '"') { pos = stringEnd(body, pos); continue; }
                if (depth == 0 && (ch == ',' || ch == '}')) break;
                if (ch == '[' || ch == '{') depth++;
                if (ch == ']' || ch == '}') depth--;
                pos++;
            }
            if (fields.put(key, body.substring(start, pos).trim()) != null) {
                throw new JSONException("Repeated lease field");
            }
            if (body.charAt(pos++) == '}') break;
        }
        if (space(body, pos) != body.length()) throw new JSONException("Trailing lease data");
        return fields;
    }

    private static int stringEnd(String text, int start) throws JSONException {
        if (text.charAt(start) != '"') throw new JSONException("Expected JSON string");
        for (int i = start + 1; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '"') return i + 1;
            if (ch == '\\') i++;
        }
        throw new JSONException("Unclosed JSON string");
    }

    private static int space(String text, int start) {
        while (start < text.length() && Character.isWhitespace(text.charAt(start))) start++;
        return start;
    }

    private SiteAccessLeaseReply() {}
}
