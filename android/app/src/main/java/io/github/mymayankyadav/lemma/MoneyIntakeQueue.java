package io.github.mymayankyadav.lemma;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONArray;
import org.json.JSONObject;

/** Queue policy shared by the encrypted Android store and the JVM fixtures. */
final class MoneyIntakeQueue {
    static final int LIMIT = 500;
    static final int OVERFLOW = 1, STORAGE_ERROR = 2, EXPIRED = 4, SIGN_OUT_LOSS = 8, CONSENT_LOSS = 16;

    interface Store {
        JSONArray read() throws Exception;
        void write(JSONArray rows) throws Exception;
        void mark(int issue, boolean newGap);
    }

    static final class Unavailable extends IllegalStateException {
        Unavailable() { super("Money alert storage is unavailable"); }
    }

    private MoneyIntakeQueue() {}

    static byte[] ownerTag(String owner) {
        return ("money-intake:" + owner).getBytes(StandardCharsets.UTF_8);
    }

    static JSONArray decrypt(SecretKey key, byte[] iv, byte[] data, String owner) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
        cipher.updateAAD(ownerTag(owner));
        return new JSONArray(new String(cipher.doFinal(data), StandardCharsets.UTF_8));
    }

    static JSONArray load(Store store, boolean newGap) {
        try {
            JSONArray rows = store.read();
            for (int index = 0; index < rows.length(); index++) {
                JSONObject row = rows.getJSONObject(index);
                String source = row.getString("source");
                if ((!source.equals("sms") && !source.equals("notification")) || row.getString("id").isEmpty() ||
                    row.getString("bodyHash").isEmpty() || row.getLong("at") <= 0) throw new Unavailable();
            }
            return rows;
        } catch (Exception unreadable) {
            store.mark(STORAGE_ERROR, newGap);
            throw new Unavailable();
        }
    }

    static void save(Store store, JSONArray rows, boolean newGap) {
        try { store.write(rows); }
        catch (Exception unwritable) {
            store.mark(STORAGE_ERROR, newGap);
            throw new Unavailable();
        }
    }

    static boolean append(Store store, JSONObject observation, long cutoff, Predicate<String> enabled) {
        List<JSONObject> kept = new ArrayList<>();
        boolean expired = false;
        JSONArray rows = load(store, true);
        for (int index = 0; index < rows.length(); index++) {
            JSONObject row = rows.optJSONObject(index);
            if (!enabled.test(row.optString("source"))) continue;
            if (row.optLong("at") < cutoff) { expired = true; continue; }
            if (observation.optString("bodyHash").equals(row.optString("bodyHash"))) return false;
            kept.add(row);
        }
        if (expired) store.mark(EXPIRED, true);
        kept.add(observation);
        kept.sort(Comparator.comparingLong(row -> row.optLong("at")));
        int overflow = Math.max(0, kept.size() - LIMIT);
        if (overflow > 0) store.mark(OVERFLOW, true);
        JSONArray ordered = new JSONArray();
        for (int index = overflow; index < kept.size(); index++) ordered.put(kept.get(index));
        save(store, ordered, true);
        return true;
    }

    static JSONArray active(Store store, long cutoff, Predicate<String> enabled, boolean prune) {
        JSONArray rows = load(store, false), kept = new JSONArray();
        boolean expired = false, disabled = false;
        for (int index = 0; index < rows.length(); index++) {
            JSONObject row = rows.optJSONObject(index);
            if (!enabled.test(row.optString("source"))) { disabled = true; continue; }
            if (row.optLong("at") < cutoff) { expired = true; continue; }
            kept.put(row);
        }
        if (disabled) store.mark(CONSENT_LOSS, true);
        if (expired) store.mark(EXPIRED, prune);
        if (prune && rows.length() != kept.length()) save(store, kept, false);
        return kept;
    }

    static void updateConsent(Store store, long cutoff, Predicate<String> enabled, boolean restricted) {
        try {
            save(store, active(store, cutoff, enabled, false), false);
        } catch (Unavailable unavailable) {
            if (!restricted) return;
            // An unreadable or unwritable queue cannot safely retain a mixture of allowed and disabled alerts.
            store.mark(CONSENT_LOSS, true);
            save(store, new JSONArray(), false);
        }
    }
}
