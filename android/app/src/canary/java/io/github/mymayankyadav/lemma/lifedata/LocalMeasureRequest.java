package io.github.mymayankyadav.lemma.lifedata;

import io.github.mymayankyadav.lemma.browser.journey.JourneyAccess;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Only the four local OS-L75 measures cross the trusted workspace boundary. */
record LocalMeasureRequest(DeviceMeasures.Identity identity, String action, JSONObject scope,
        String id, String grant, long expiresAt, boolean erase) {
    static final String VISITS = "site.visits", ACTIVE = "site.active_seconds";
    private static final String STOP = "stop_workflow";
    private static final long MAX_DURATION = 31L * 86_400_000;

    @Override public String toString() { return "Local measure request"; }

    static LocalMeasureRequest parse(JSONObject input, long now) {
        try {
            if (input == null || integral(input.opt("protocol_version")) != 1) return null;
            var user = new DeviceMeasures.Identity(uuid(input.opt("owner")), uuid(input.opt("sessionId")));
            String action = (String) input.opt("action");
            if ("availability".equals(action) || STOP.equals(action)) {
                return input.length() == 4 ? new LocalMeasureRequest(user, action, null, "", null, 0, false) : null;
            }
            if (input.length() != ("remove".equals(action) ? 7 : 6)) return null;
            JSONObject raw = input.optJSONObject("scope");
            if (raw == null || raw.length() != 10) return null;
            JSONObject scope = new JSONObject();
            for (String key : new String[]{"measure_id","unit","alias","start_on","end_on","zone",
                    "window","purpose","placement","binding"}) {
                if (!(raw.opt(key) instanceof String text) || text.isEmpty() || text.length() > 64) return null;
                scope.put(key, text);
            }
            DeviceMeasures.Scope range = DeviceMeasures.Scope.parse(scope);
            String id = range.measureId();
            if (!valid(range)) return null;
            if ("approve".equals(action)) {
                long expires = integral(input.opt("expiresAt"));
                return expires > now && expires - now <= MAX_DURATION
                        ? new LocalMeasureRequest(user, action, scope, id, null, expires, false) : null;
            }
            if (!(input.opt("grant") instanceof String token) || !token.matches("[A-Za-z0-9_-]{1,128}")) return null;
            if ("read".equals(action)) return new LocalMeasureRequest(user, action, scope, id, token, 0, false);
            if ("remove".equals(action) && input.opt("erase") instanceof Boolean erase)
                return new LocalMeasureRequest(user, action, scope, id, token, 0, erase);
        } catch (Exception invalid) { return null; }
        return null;
    }

    private static boolean valid(DeviceMeasures.Scope scope) {
        if (!scope.alias().matches("[A-Za-z][A-Za-z0-9_]{0,47}") ||
                !scope.binding().matches("[0-9a-f]{64}") ||
                !ZoneId.getAvailableZoneIds().contains(scope.zone().getId()) ||
                scope.start().getYear() < 1 || scope.end().getYear() > 9999) return false;
        if (!("goal".equals(scope.purpose()) && "goal".equals(scope.placement()) ||
                "workflow".equals(scope.purpose()) && "run".equals(scope.placement()) ||
                "widget".equals(scope.purpose()) && (VISITS.equals(scope.measureId()) || ACTIVE.equals(scope.measureId())) &&
                    ("today".equals(scope.placement()) || "tutor".equals(scope.placement())))) return false;
        long days = ChronoUnit.DAYS.between(scope.start(), scope.end());
        if (DeviceMeasures.LOCATION.equals(scope.measureId()))
            return "boolean".equals(scope.unit()) && "once".equals(scope.window()) && days == 1;
        if (!switch (scope.window()) {
            case "day" -> days == 1;
            case "week" -> days == 7;
            case "rolling" -> days >= 1 && days <= 31;
            default -> false;
        }) return false;
        if (DeviceMeasures.APP.equals(scope.measureId())) return "seconds".equals(scope.unit());
        return (VISITS.equals(scope.measureId()) && "count".equals(scope.unit()) ||
                 ACTIVE.equals(scope.measureId()) && "seconds".equals(scope.unit()));
    }

    private static long integral(Object value) {
        if (value instanceof Integer || value instanceof Long) return ((Number) value).longValue();
        throw new IllegalArgumentException();
    }

    private static String uuid(Object value) {
        if (!(value instanceof String id) || id.length() != 36 || !UUID.fromString(id).toString().equals(id))
            throw new IllegalArgumentException();
        return id;
    }

    boolean site() { return VISITS.equals(id) || ACTIVE.equals(id); }

    boolean stopping() { return STOP.equals(action); }

    /** Acknowledge only the local read fence. The run cancellation RPC has a separate receipt. */
    JSONObject stopWorkflow(Predicate<DeviceMeasures.Identity> authenticated) {
        if (!stopping() || !authenticated.test(identity)) return failure(false);
        JourneyAccess.stopWorkflow(identity.owner());
        if (!authenticated.test(identity)) return failure(false);
        try { return envelope(true).put("stopped", true); }
        catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    boolean workflow() { return scope != null && "workflow".equals(scope.opt("purpose")); }

    JourneyAccess.WorkflowReads reads(long elapsed) {
        return workflow() && !"remove".equals(action)
            ? JourneyAccess.workflowReads(identity.owner(), identity.sessionId(), elapsed) : null;
    }

    boolean current(JourneyAccess.WorkflowReads reads) {
        return !workflow() || "remove".equals(action) || reads != null && reads.current();
    }

    boolean sharing() { return site() && "widget".equals(scope.opt("purpose")); }

    boolean allowed(boolean habits, boolean workflows, boolean sharingEnabled) {
        if ("remove".equals(action)) return true;
        if (!habits || sharing() && !sharingEnabled) return false;
        return scope == null || !"workflow".equals(scope.opt("purpose")) || workflows;
    }

    private JSONObject envelope(boolean ok) throws JSONException {
        return new JSONObject().put("protocol_version", 1).put("owner", identity.owner())
            .put("sessionId", identity.sessionId()).put("ok", ok);
    }

    JSONObject failure(boolean denied) {
        try { return envelope(false).put("reason", denied ? "denied" : "unavailable"); }
        catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    JSONObject result(Object value, long now) {
        try {
            if (value == null) return failure(true);
            return switch (action) {
                case "availability" -> envelope(true).put("measures", (JSONArray) value);
                case "approve" -> value instanceof String token && token.matches("[A-Za-z0-9_-]{1,128}") ?
                        envelope(true).put("grant", token) : failure(true);
                case "read" -> envelope(true).put("reading", project((JSONObject) value, now));
                case "remove" -> envelope(true).put("removed", (Boolean) value);
                default -> failure(false);
            };
        } catch (Exception invalid) { return failure(false); }
    }

    /** Never relay the source response, including its accuracy, age, expiry, label or raw coordinates. */
    private JSONObject project(JSONObject reading, long now) throws JSONException {
        String coverage = (String) reading.opt("coverage");
        JSONObject result = new JSONObject();
        switch (coverage) {
            case "hidden", "partial", "unavailable", "stale", "denied": return result.put("coverage", coverage);
            case "complete": break;
            default: throw new IllegalArgumentException();
        }
        long at = integral(reading.opt("as_of"));
        if (at < 0 || at > now || now - at >= 60_000 || reading.has("expires_at") &&
                integral(reading.opt("expires_at")) <= now) return result.put("coverage", "stale");
        String unit = (String) scope.opt("unit");
        if (!unit.equals(reading.opt("unit")) || !(reading.opt("version") instanceof String version)
                || !version.matches("[A-Za-z0-9_-]{1,64}")) throw new IllegalArgumentException();
        Object value = reading.opt("value");
        if ("boolean".equals(unit) ? !(value instanceof Boolean) :
                integral(value) < 0 || integral(value) > 9_007_199_254_740_991L) throw new IllegalArgumentException();
        return result.put("coverage", "complete").put("unit", unit).put("value", value)
            .put("version", version).put("as_of", at);
    }
}
