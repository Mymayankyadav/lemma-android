package io.github.mymayankyadav.lemma.lifedata;

import io.github.mymayankyadav.lemma.usage.AppTotals;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.function.Consumer;
import org.json.JSONException;
import org.json.JSONObject;

/** One native owner surface and one scoped grant. Calls and completions run on the UI thread. */
public final class DeviceMeasures implements AutoCloseable {
    public static final String APP = "device.app_seconds";
    public static final String LOCATION = "device.location_match";
    static final long FRESH_MS = 60_000;
    public record Identity(String owner, String sessionId) {
        @Override public String toString() { return "Device owner"; }
    }

    public record Scope(String measureId, String unit, String alias, LocalDate start, LocalDate end,
            ZoneId zone, String window, String purpose, String placement, String binding) {
        public static Scope parse(JSONObject data) throws JSONException {
            if (data.length() != 10) throw new IllegalArgumentException("Unexpected scope");
            return new Scope((String) data.get("measure_id"), (String) data.get("unit"),
                (String) data.get("alias"), LocalDate.parse((String) data.get("start_on")),
                LocalDate.parse((String) data.get("end_on")), ZoneId.of((String) data.get("zone")),
                (String) data.get("window"), (String) data.get("purpose"), (String) data.get("placement"),
                (String) data.get("binding"));
        }

        boolean valid(long now) {
            if (!alias.matches("[A-Za-z][A-Za-z0-9_]{0,47}") || !binding.matches("[0-9a-f]{64}") ||
                    zone.getId().length() > 64 || !(("goal".equals(purpose) && "goal".equals(placement)) ||
                        ("workflow".equals(purpose) && "run".equals(placement)))) return false;
            long days = ChronoUnit.DAYS.between(start, end);
            LocalDate today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
            if (LOCATION.equals(measureId)) return "boolean".equals(unit) && "once".equals(window) &&
                days == 1 && start.equals(today);
            return APP.equals(measureId) && "seconds".equals(unit) && !end.isAfter(today) &&
                switch (window) {
                    case "rolling" -> days > 0 && days <= 31;
                    case "week" -> days == 7;
                    case "day" -> days == 1;
                    default -> false;
                };
        }

        @Override public String toString() { return "Device scope"; }
    }

    /**
     * The accuracy the owner chose in the one system sheet that offers both. An approximate grant is used as it is
     * and never asked up to precise. Approximate keeps an uncertainty of at least 1 km.
     */
    enum Accuracy {
        APPROXIMATE(1_000), PRECISE(1);
        final int floorMeters;
        Accuracy(int floorMeters) { this.floorMeters = floorMeters; }

        /** Null when neither was granted. A refusal or an approximate grant leads to no second system request. */
        static Accuracy granted(boolean precise, boolean approximate) {
            return precise ? PRECISE : approximate ? APPROXIMATE : null;
        }
    }

    /** A native alias is bound to an approved area. Coordinates never cross this interface. */
    record Match(Boolean inside, long sampledAt, int accuracyMeters) {
        static Match derive(double distance, double radius, long sampledAt, double reportedAccuracy) {
            return derive(distance, radius, sampledAt, reportedAccuracy, Accuracy.APPROXIMATE);
        }

        static Match derive(double distance, double radius, long sampledAt, double reportedAccuracy,
                Accuracy granted) {
            if (granted == null || !Double.isFinite(distance) || distance < 0 || !Double.isFinite(radius) ||
                    radius < 2_000 || radius > 100_000 || !Double.isFinite(reportedAccuracy) ||
                    reportedAccuracy <= 0 || reportedAccuracy > 100_000) return null;
            int uncertainty = (int) Math.ceil(Math.max(granted.floorMeters, reportedAccuracy));
            Boolean inside = null;
            if (distance + uncertainty <= radius) inside = true;
            else if (distance - uncertainty > radius) inside = false;
            return new Match(inside, sampledAt, uncertainty);
        }
    }

    interface Port {
        long wall();
        long elapsed();
        boolean available(String id);
        boolean current(Identity user, Scope scope);
        boolean foreground();
        boolean permission(Scope scope);
        void confirm(Scope scope, long timeout, Consumer<Boolean> callback);
        void observe(long timeout, Consumer<Match> callback);
        AppTotals app(Scope scope);
        void cancel();
        default void release() {}
    }

    private final Port port;
    private Identity owner;
    private Scope scope;
    private long until, deadline;
    private String grant;
    private Consumer<String> pending;
    private Consumer<JSONObject> reading;
    private boolean closed, consumed;
    private int generation;

    DeviceMeasures(Port port) { this.port = port; }

    public boolean available(String id) {
        try { return !closed && (LOCATION.equals(id) || APP.equals(id)) && port.available(id); }
        catch (RuntimeException unavailable) { return false; }
    }

    private String blocked(boolean checkPermission) {
        try {
            if (closed || owner == null || !port.current(owner, scope)) return "denied";
            if (!available(scope.measureId()) || !port.foreground()) return "unavailable";
            if (port.wall() >= until || port.elapsed() >= deadline || !scope.valid(port.wall())) return "stale";
            return checkPermission && !port.permission(scope) ? "denied" : null;
        } catch (RuntimeException unavailable) { return "unavailable"; }
    }

    private long remaining() { return Math.max(0, Math.min(until - port.wall(), deadline - port.elapsed())); }

    public void approve(Identity user, Scope request, long expiresAt, Consumer<String> callback) {
        long now = port.wall();
        if (closed || pending != null || reading != null || grant != null || user == null ||
                user.owner() == null || user.owner().isEmpty() || user.sessionId() == null ||
                user.sessionId().isEmpty() || request == null || expiresAt <= now ||
                expiresAt > now + 31L * 86_400_000) { callback.accept(null); return; }
        owner = user;
        scope = request;
        until = Math.min(expiresAt, now + (LOCATION.equals(scope.measureId()) ? FRESH_MS : 31L * 86_400_000));
        deadline = port.elapsed() + (until - now);
        int ticket = ++generation;
        pending = callback;
        if (blocked(false) != null) { approved(ticket, false); return; }
        if (LOCATION.equals(scope.measureId())) {
            until = Math.min(until, scope.end().atStartOfDay(scope.zone()).toInstant().toEpochMilli());
            deadline = Math.min(deadline, port.elapsed() + remaining());
        }
        try { port.confirm(scope, Math.min(FRESH_MS, remaining()), answer -> approved(ticket, Boolean.TRUE.equals(answer))); }
        catch (RuntimeException unavailable) { approved(ticket, false); }
    }

    private void approved(int ticket, boolean answer) {
        if (ticket != generation || pending == null) return;
        var done = pending;
        pending = null;
        if (answer && blocked(true) == null) grant = UUID.randomUUID().toString();
        else clear();
        done.accept(grant);
    }

    private boolean matches(Identity user, Scope request, String token) {
        return grant != null && grant.equals(token) && owner.equals(user) && scope.equals(request);
    }

    public void read(Identity user, Scope request, String token, Consumer<JSONObject> callback) {
        if (!matches(user, request, token) || consumed || reading != null) {
            callback.accept(missing("denied")); return;
        }
        int ticket = ++generation;
        reading = callback;
        consumed = LOCATION.equals(scope.measureId());
        String reason = blocked(true);
        if (reason != null) { finish(ticket, missing(reason)); return; }
        try {
            if (consumed) port.observe(Math.min(15_000, remaining()), sample -> observed(ticket, sample));
            else {
                AppTotals total = port.app(scope);
                finish(ticket, total == null ? missing("partial") :
                    complete(total.seconds(), total.version(), 0, 0));
            }
        } catch (RuntimeException unavailable) { finish(ticket, missing("unavailable")); }
    }

    private void observed(int ticket, Match sample) {
        if (ticket != generation || reading == null) return;
        if (sample == null) { finish(ticket, missing("unavailable")); return; }
        long age = port.elapsed() - sample.sampledAt();
        if (sample.sampledAt() < 0 || age < 0 || age >= FRESH_MS ||
                port.wall() - age < scope.start().atStartOfDay(scope.zone()).toInstant().toEpochMilli()) {
            finish(ticket, missing("stale")); return;
        }
        finish(ticket, complete(sample.inside(), UUID.randomUUID().toString(), age, sample.accuracyMeters()));
    }

    private JSONObject complete(Object value, String version, long age, int accuracy) {
        try {
            long now = port.wall();
            JSONObject result = new JSONObject().put("coverage", value == null ? "partial" : "complete")
                .put("available", true).put("measure_id", scope.measureId()).put("age_ms", age)
                .put("expires_at", now + Math.min(FRESH_MS - age, Math.min(until - now, deadline - port.elapsed())));
            if (accuracy > 0) result.put("accuracy_m", accuracy);
            if (value != null) result.put("unit", scope.unit()).put("value", value)
                .put("version", version).put("as_of", now - age);
            return result;
        } catch (JSONException malformed) { return missing("unavailable"); }
    }

    private static JSONObject missing(String reason) {
        try { return new JSONObject().put("coverage", reason).put("available", false); }
        catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    private void finish(int ticket, JSONObject value) {
        if (ticket != generation || reading == null) return;
        String reason = blocked(true);
        var done = reading;
        reading = null;
        if (reason != null || consumed) clear();
        done.accept(reason == null ? value : missing(reason));
    }

    public boolean remove(Identity user, Scope request, String token, boolean erase) {
        if (!matches(user, request, token)) return false;
        clear();
        return true; // No derived cache. The independent screen-time ledger owns its own opt-out.
    }

    private void clear() {
        generation++;
        var approval = pending;
        var read = reading;
        pending = null;
        reading = null;
        grant = null;
        owner = null;
        scope = null;
        consumed = false;
        port.cancel();
        if (approval != null) approval.accept(null);
        if (read != null) read.accept(missing("denied"));
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        clear();
        port.release();
    }
}
