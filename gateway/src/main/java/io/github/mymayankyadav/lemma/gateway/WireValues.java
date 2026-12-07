package io.github.mymayankyadav.lemma.gateway;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

/** Strict values shared by the Core wire adapters. */
public final class WireValues {
    private static final Pattern OPAQUE = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}");

    private WireValues() {}

    public static boolean opaque(String value) {
        return value != null && OPAQUE.matcher(value).matches();
    }

    public static JSONObject put(JSONObject json, String key, Object value) {
        try {
            return json.put(key, value == null ? JSONObject.NULL : value);
        } catch (JSONException invalid) {
            throw new IllegalArgumentException("Invalid JSON field", invalid);
        }
    }

    public static String text(JSONObject object, String key) throws JSONException {
        Object value = object.get(key);
        if (value instanceof String text) return text;
        throw new JSONException("Expected text");
    }

    public static UUID uuid(JSONObject object, String key) throws JSONException {
        String value = text(object, key);
        UUID uuid = UUID.fromString(value);
        if (!uuid.toString().equals(value)) throw new JSONException("Invalid UUID");
        return uuid;
    }

    public static UUID optionalUuid(JSONObject object, String key) throws JSONException {
        return object.isNull(key) ? null : uuid(object, key);
    }

    public static long integer(JSONObject object, String key) throws JSONException {
        Object value = object.get(key);
        if (value instanceof Integer || value instanceof Long) return ((Number) value).longValue();
        throw new JSONException("Expected integer");
    }

    public static boolean bool(JSONObject object, String key) throws JSONException {
        Object value = object.get(key);
        if (value instanceof Boolean truth) return truth;
        throw new JSONException("Expected boolean");
    }

    public static Instant time(JSONObject object, String key) throws JSONException {
        // PostgREST timestamps carry an explicit offset. Claims use whole UTC seconds with Z.
        return OffsetDateTime.parse(text(object, key)).toInstant();
    }
}
