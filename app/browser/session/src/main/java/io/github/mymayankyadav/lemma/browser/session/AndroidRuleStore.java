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
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** App-private storage for accepted permanent rules and their replay boundary. */
public final class AndroidRuleStore implements RuleStore.PermanentRules {
    private static final Object TRANSACTIONS = new Object();
    private final SharedPreferences prefs;

    public AndroidRuleStore(Context context) {
        this(context.getApplicationContext().getSharedPreferences("lemma.browser.rules", Context.MODE_PRIVATE));
    }

    AndroidRuleStore(SharedPreferences prefs) {
        this.prefs = java.util.Objects.requireNonNull(prefs);
    }

    @Override public Object transactionLock() { return TRANSACTIONS; }

    @Override public Map<RuleStore.Key, RuleStore.Row> load(RuleStore.Enrollment enrollment) {
        synchronized (TRANSACTIONS) {
            return decode(enrollment, prefs.getString(name(enrollment), "{}"));
        }
    }

    static Map<RuleStore.Key, RuleStore.Row> decode(RuleStore.Enrollment enrollment, String contents) {
        Map<RuleStore.Key, RuleStore.Row> result = new HashMap<>();
        try {
            JSONObject saved = new JSONObject(contents);
            boolean samePin = enrollment.keyId().equals(saved.optString("keyId"))
                    && enrollment.defaultsRevision().equals(saved.optString("defaults"));
            JSONArray rows = saved.optJSONArray("rows");
            for (int i = 0; rows != null && i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                var revisions = new TreeSet<String>();
                var receipts = row.optJSONArray("revisions");
                if (row.has("revisions") && receipts == null) throw new IllegalArgumentException("Invalid rule receipts");
                for (int j = 0; receipts != null && j < receipts.length(); j++) {
                    revisions.add(receipts.getString(j));
                }
                if (!row.isNull("revision")) revisions.add(row.getString("revision"));
                if (!revisions.stream().allMatch(RuleStore::validRevision)) {
                    throw new IllegalArgumentException("Invalid saved policy revision");
                }
                var key = new RuleStore.Key(TargetKind.valueOf(row.getString("kind")), row.getString("target"),
                        Action.valueOf(row.getString("action")), null);
                // A changed key or baseline invalidates accepted relaxations and keeps tightenings.
                var decision = revisions.isEmpty() || samePin ? Decision.valueOf(row.getString("decision"))
                        : Decision.BLOCKED;
                result.put(key, new RuleStore.Row(decision, revisions));
            }
            return result;
        } catch (JSONException | RuntimeException corrupt) {
            throw new IllegalStateException("Cannot load trusted browser rule state", corrupt);
        }
    }

    @Override @SuppressLint("ApplySharedPref")
    public void replace(RuleStore.Enrollment enrollment, Map<RuleStore.Key, RuleStore.Row> current) {
        synchronized (TRANSACTIONS) {
            if (!prefs.edit().putString(name(enrollment), encode(enrollment, current)).commit()) {
                throw new IllegalStateException("Cannot commit browser rules");
            }
        }
    }

    static String encode(RuleStore.Enrollment enrollment, Map<RuleStore.Key, RuleStore.Row> current) {
        JSONArray rows = new JSONArray();
        current.forEach((key, row) -> {
            JSONObject value = new JSONObject();
            WireValues.put(value, "kind", key.kind().name());
            WireValues.put(value, "target", key.target());
            WireValues.put(value, "action", key.action().name());
            WireValues.put(value, "decision", row.decision().name());
            var revisions = new TreeSet<>(row.signedRevisions());
            // Older builds compare their one stored revision lexically.
            WireValues.put(value, "revision", revisions.isEmpty() ? null : revisions.last());
            WireValues.put(value, "revisions", new JSONArray(revisions));
            rows.put(value);
        });
        JSONObject saved = new JSONObject();
        WireValues.put(saved, "keyId", enrollment.keyId());
        WireValues.put(saved, "defaults", enrollment.defaultsRevision());
        WireValues.put(saved, "rows", rows);
        return saved.toString();
    }

    private static String name(RuleStore.Enrollment enrollment) {
        return enrollment.ownerId() + "/" + enrollment.phoneId();
    }
}
