package io.github.mymayankyadav.lemma.browser.session;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.TargetKind;
import io.github.mymayankyadav.lemma.gateway.WireValues;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Action;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** App-private storage for accepted permanent rules and their replay boundary. */
public final class AndroidRuleStore implements RuleStore.PermanentRules {
    private final SharedPreferences prefs;

    public AndroidRuleStore(Context context) {
        prefs = context.getApplicationContext().getSharedPreferences("lemma.browser.rules", Context.MODE_PRIVATE);
    }

    @Override public Map<RuleStore.Key, RuleStore.Row> load(RuleStore.Enrollment enrollment) {
        Map<RuleStore.Key, RuleStore.Row> result = new HashMap<>();
        try {
            JSONObject saved = new JSONObject(prefs.getString(name(enrollment), "{}"));
            boolean samePin = enrollment.keyId().equals(saved.optString("keyId"))
                    && enrollment.defaultsRevision().equals(saved.optString("defaults"));
            JSONArray rows = saved.optJSONArray("rows");
            for (int i = 0; rows != null && i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                String revision = row.isNull("revision") ? null : row.getString("revision");
                var key = new RuleStore.Key(TargetKind.valueOf(row.getString("kind")), row.getString("target"),
                        Action.valueOf(row.getString("action")), null);
                // A changed key or baseline invalidates accepted relaxations and keeps tightenings.
                var decision = revision == null || samePin ? Decision.valueOf(row.getString("decision"))
                        : Decision.BLOCKED;
                result.put(key, new RuleStore.Row(decision, revision));
            }
            return result;
        } catch (JSONException | RuntimeException corrupt) {
            throw new IllegalStateException("Cannot load trusted browser rule state", corrupt);
        }
    }

    @Override @SuppressLint("ApplySharedPref")
    public void replace(RuleStore.Enrollment enrollment, Map<RuleStore.Key, RuleStore.Row> current) {
        JSONArray rows = new JSONArray();
        current.forEach((key, row) -> {
            JSONObject value = new JSONObject();
            WireValues.put(value, "kind", key.kind().name());
            WireValues.put(value, "target", key.target());
            WireValues.put(value, "action", key.action().name());
            WireValues.put(value, "decision", row.decision().name());
            WireValues.put(value, "revision", row.signedRevision());
            rows.put(value);
        });
        JSONObject saved = new JSONObject();
        WireValues.put(saved, "keyId", enrollment.keyId());
        WireValues.put(saved, "defaults", enrollment.defaultsRevision());
        WireValues.put(saved, "rows", rows);
        if (!prefs.edit().putString(name(enrollment), saved.toString()).commit()) {
            throw new IllegalStateException("Cannot commit browser rules");
        }
    }

    private static String name(RuleStore.Enrollment enrollment) {
        return enrollment.ownerId() + "/" + enrollment.phoneId();
    }
}
