package io.github.mymayankyadav.lemma.lifedata;

import io.github.mymayankyadav.lemma.usage.UsageHost;
import java.io.IOException;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Uploads a completed local day using the active first-party session. */
public final class CanaryUsageHost implements UsageHost {
    private record RowKey(Dimension dimension, String key) {}

    private final LifeDataSessionClient session;

    public CanaryUsageHost(LifeDataSessionClient session) {
        this.session = session;
    }

    @Override
    public String usageOwnerId() {
        return session.ownerId();
    }

    @Override
    public String usageCollectionOwnerId() {
        return session.storedOwnerId();
    }

    @Override
    public void upsertUsageDay(String owner, LocalDate day, List<Row> rows) throws IOException {
        if (day == null || rows == null || rows.size() > MAX_ROWS_PER_DAY) {
            throw new IOException("Invalid screen-time day");
        }
        JSONArray payload = new JSONArray();
        Set<RowKey> keys = new HashSet<>();
        try {
            for (Row row : rows) {
                if (!valid(row) || !keys.add(new RowKey(row.dimension(), row.key()))) {
                    throw new IOException("Invalid screen-time row");
                }
                payload.put(new JSONObject()
                    .put("dimension", row.dimension().name().toLowerCase(Locale.ROOT))
                    .put("key", row.key())
                    .put("minutes", row.minutes()));
            }
            JSONObject receipt = session.write(owner, "life_upsert_usage_day",
                new JSONObject().put("p_day", day.toString()).put("p_rows", payload));
            if (!day.toString().equals(receipt.opt("day"))
                    || !(receipt.opt("row_count") instanceof Number count) || count.doubleValue() != rows.size()) {
                throw new IOException("Screen-time day was not acknowledged");
            }
        } catch (JSONException invalid) {
            throw new IOException("Invalid screen-time day", invalid);
        }
    }

    private static boolean valid(Row row) {
        if (row == null || row.dimension() == null || row.key() == null) return false;
        String key = row.key();
        return !key.isEmpty() && key.equals(key.trim()) && key.codePointCount(0, key.length()) <= MAX_KEY_LENGTH
            && row.minutes() >= 0 && row.minutes() <= MAX_MINUTES_PER_ROW;
    }
}
