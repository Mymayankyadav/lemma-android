package io.github.mymayankyadav.lemma.lifedata;

import static org.junit.Assert.*;
import static io.github.mymayankyadav.lemma.lifedata.DeviceMeasures.*;

import io.github.mymayankyadav.lemma.usage.AppTotals;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.json.JSONObject;
import org.junit.Test;

public final class DeviceMeasuresTest {
    private final Identity owner = new Identity("test-owner", "session");
    private final LocalDate day = LocalDate.of(2026, 12, 18);
    private final Scope location = scope(true);
    private final Scope app = scope(false);
    private final Fixture host = new Fixture();
    private final DeviceMeasures source = new DeviceMeasures(host);
    private final List<JSONObject> replies = new ArrayList<>();
    private final List<String> approvals = new ArrayList<>();

    private Scope scope(boolean place) {
        return new Scope(place ? LOCATION : APP, place ? "boolean" : "seconds", "local_alias",
            place ? day : day.minusDays(1), place ? day.plusDays(1) : day, ZoneId.of("UTC"), place ? "once" : "day",
            place ? "workflow" : "goal", place ? "run" : "goal",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
    }

    @Test public void deniedBeforeSamplingAndAfterSystemDenial() {
        source.read(owner, location, "invented", replies::add);
        assertEquals("denied", replies.get(0).optString("coverage"));
        host.allow = false;
        source.approve(owner, location, host.wall + 60_000, approvals::add);
        assertNull(approvals.get(0));
        host.allow = true;
        host.permission = false;
        source.approve(owner, location, host.wall + 60_000, approvals::add);
        assertNull(approvals.get(1));
        assertEquals(0, host.samples);
    }

    private String approve(Scope request) {
        source.approve(owner, request, host.wall + 120_000, approvals::add);
        return approvals.get(approvals.size() - 1);
    }

    private void sample() {
        String grant = approve(location);
        assertNotNull(grant);
        source.read(owner, location, grant, replies::add);
        assertEquals(1, host.samples);
    }

    @Test public void approximateOneShotDiscardsDistanceAndLocation() {
        String grant = approve(location);
        source.read(owner, location, grant, replies::add);
        source.read(owner, location, grant, replies::add);
        assertEquals("denied", replies.get(0).optString("coverage"));
        host.complete.accept(Match.derive(123.45, 5000, host.elapsed - 9000, 1640.21));
        JSONObject result = replies.get(1);
        assertEquals("complete", result.optString("coverage"));
        assertEquals(true, result.opt("value"));
        assertEquals("boolean", result.opt("unit"));
        assertEquals(1641, result.optInt("accuracy_m"));
        assertEquals(9000, result.optLong("age_ms"));
        assertEquals(host.wall - 9000, result.optLong("as_of"));
        assertEquals(host.wall + 51_000, result.optLong("expires_at"));
        var fields = List.of("coverage", "available", "measure_id", "age_ms", "expires_at",
            "accuracy_m", "unit", "value", "version", "as_of");
        assertEquals(fields.size(), result.length());
        for (String field : fields) assertTrue(field, result.has(field));
        assertEquals(LOCATION, result.opt("measure_id"));
        assertTrue(result.optBoolean("available"));
        assertTrue(result.optString("version").matches("[a-zA-Z0-9_-]{1,64}"));
        assertFalse(result.toString().contains("123.45"));
        assertFalse(result.toString().contains(owner.sessionId()));
        source.read(owner, location, grant, replies::add);
        assertEquals("denied", replies.get(2).optString("coverage"));
        assertEquals(1, host.samples);
        assertNotNull(approve(location));
        assertEquals(2, host.prompts);
    }

    @Test public void uncertaintyStraddlingBoundaryIsUnknownAndAccuracyNeverPrecise() {
        sample();
        host.complete.accept(Match.derive(4700, 5000, host.elapsed, 30.0));
        JSONObject reply = replies.get(0);
        assertEquals("partial", reply.optString("coverage"));
        assertFalse(reply.has("value"));
        assertEquals(1000, reply.optInt("accuracy_m"));
        assertEquals(false, Match.derive(7000, 5000, 0, 1500).inside());
        assertNull(Match.derive(Double.NaN, 5000, 0, 1000));
        assertNull(Match.derive(1, 5000, 0, 0));
        assertNull(Match.derive(1, 10, 0, 1400));
    }

    private void assertNoPosition(JSONObject result, double... values) {
        for (double value : values) assertFalse(result.toString().contains(Double.toString(value)));
        for (java.util.Iterator<String> keys = result.keys(); keys.hasNext();) {
            String key = keys.next();
            assertFalse(key, key.matches("(?i).*(lat|lon|lng|coord|distance|position).*"));
        }
    }

    @Test public void preciseGrantIsUsedAtItsOwnAccuracy() {
        assertEquals(Accuracy.PRECISE, Accuracy.granted(true, true));
        assertEquals(Accuracy.PRECISE, Accuracy.granted(true, false));
        sample();
        host.complete.accept(Match.derive(4321.5, 5000, host.elapsed - 3000, 24.2, Accuracy.PRECISE));
        JSONObject result = replies.get(0);
        assertEquals("complete", result.optString("coverage"));
        assertEquals(true, result.opt("value"));
        assertEquals(25, result.optInt("accuracy_m"));
        assertEquals(3000, result.optLong("age_ms"));
        assertEquals(10, result.length());
        assertNoPosition(result, 4321.5);
        assertEquals(1, host.prompts);
        assertEquals(1, host.samples);
    }

    @Test public void approximateOnlyGrantIsUsedAsItIsWithoutAskingForPrecise() {
        assertEquals(Accuracy.APPROXIMATE, Accuracy.granted(false, true));
        sample();
        // The same fix that a precise grant would place inside stays Unknown at approximate accuracy.
        host.complete.accept(Match.derive(4321.5, 5000, host.elapsed - 3000, 24.2, Accuracy.APPROXIMATE));
        JSONObject result = replies.get(0);
        assertEquals("partial", result.optString("coverage"));
        assertTrue(result.optBoolean("available"));
        assertFalse(result.has("value"));
        assertEquals(1000, result.optInt("accuracy_m"));
        assertNoPosition(result, 4321.5);
        assertEquals(Match.derive(9000, 5000, 7, 30), Match.derive(9000, 5000, 7, 30, Accuracy.APPROXIMATE));
        assertEquals(1, host.prompts);
        assertEquals(1, host.samples);
    }

    @Test public void deniedLocationGivesNoAccuracyNoGrantAndNoSample() {
        assertNull(Accuracy.granted(false, false));
        assertNull(Match.derive(1, 5000, 0, 30, null));
        host.permission = false;
        assertNull(approve(location));
        source.read(owner, location, "invented", replies::add);
        assertEquals("denied", replies.get(0).optString("coverage"));
        assertFalse(replies.get(0).has("accuracy_m"));
        assertEquals(0, host.samples);
        // A grant withdrawn during sampling delivers no value at either accuracy.
        host.permission = true;
        sample();
        host.permission = false;
        host.complete.accept(Match.derive(1, 5000, host.elapsed, 5, Accuracy.PRECISE));
        assertEquals("denied", replies.get(1).optString("coverage"));
        assertFalse(replies.get(1).has("value"));
    }

    @Test public void missingProviderOrFlagDoesNotAskOrSubstituteAppTime() {
        host.capable = false;
        assertFalse(source.available(LOCATION));
        assertNull(approve(location));
        host.capable = true;
        host.current = false;
        assertNull(approve(location));
        assertFalse(source.available("site.visits"));
        assertEquals(0, host.prompts);
        assertEquals(0, host.apps);
        assertEquals(0, host.samples);
    }

    @Test public void noFixIsUnavailable() {
        sample();
        host.complete.accept(null);
        assertEquals("unavailable", replies.get(0).optString("coverage"));
        assertFalse(replies.get(0).optBoolean("available"));
    }

    @Test public void staleAndFutureSamplesNeverDeliverAValue() {
        for (long age : new long[] {60_000, 61_000, -1}) {
            source.read(owner, location, approve(location), replies::add);
            host.complete.accept(Match.derive(1, 5000, host.elapsed - age, 1500));
            var reply = replies.get(replies.size() - 1);
            assertEquals("stale", reply.opt("coverage"));
            assertFalse(reply.has("value"));
        }
    }

    @Test public void shorterGrantCapsTheSystemPromptAndSamplingAndRejectsALateReply() {
        source.approve(owner, location, host.wall + 2_000, approvals::add);
        assertEquals(2_000, host.approvalTimeout);
        host.elapsed += 1_500;
        source.read(owner, location, approvals.get(0), replies::add);
        assertEquals(500, host.observationTimeout);
        host.elapsed += 501;
        host.complete.accept(Match.derive(1, 5000, host.elapsed, 1500));
        assertEquals("stale", replies.get(0).opt("coverage"));
    }

    @Test public void previousDayFixCannotFillTodaysCheckEvenWhenFresh() {
        host.wall = day.atStartOfDay(ZoneId.of("UTC")).toInstant().toEpochMilli() + 1000;
        sample();
        host.complete.accept(Match.derive(1, 5000, host.elapsed - 2000, 1500));
        assertEquals("stale", replies.get(0).opt("coverage"));
    }

    @Test public void elapsedTimeBoundsSurviveWallClockRollback() {
        sample();
        host.wall -= 10;
        host.elapsed += 60_000;
        host.complete.accept(Match.derive(1, 5000, host.elapsed, 1500));
        assertEquals("stale", replies.get(0).opt("coverage"));
    }

    @Test public void screenOffWhileWaitingForResultSuspendsReading() {
        sample();
        host.visible = false;
        host.complete.accept(Match.derive(1, 5000, host.elapsed, 1500));
        host.visible = true;
        host.complete.accept(Match.derive(1, 5000, host.elapsed, 1500));
        assertEquals(1, replies.size());
        assertEquals("unavailable", replies.get(0).opt("coverage"));
        assertFalse(replies.get(0).has("value"));
    }

    @Test public void changeOfOwnerStepOrPermissionAfterDispatchDenies() {
        for (boolean permission : new boolean[] {true, false}) {
            source.read(owner, location, approve(location), replies::add);
            host.permission = permission;
            host.current = !permission;
            host.complete.accept(Match.derive(1, 5000, host.elapsed, 1500));
            assertEquals("denied", replies.get(replies.size() - 1).opt("coverage"));
            host.permission = host.current = true;
        }
    }

    @Test public void revokeAndLateCompletionCannotCrossIntoNewStep() {
        String token = approve(location);
        source.read(owner, location, token, replies::add);
        var first = host.complete;
        assertFalse(source.remove(new Identity("other", "session"), location, token, true));
        assertTrue(source.remove(owner, location, token, true));
        assertEquals("denied", replies.get(0).opt("coverage"));
        source.read(owner, location, approve(location), replies::add);
        first.accept(Match.derive(1, 5000, host.elapsed, 1500));
        assertEquals(1, replies.size());
        source.close();
        assertEquals(2, replies.size());
        assertEquals("denied", replies.get(1).opt("coverage"));
        assertFalse(source.available(LOCATION));
    }

    @Test public void exactScopeAndSessionRequiredAndMissingTotalsStayUnknown() {
        String token = approve(app);
        source.read(new Identity(owner.owner(), "changed"), app, token, replies::add);
        source.read(owner, location, token, replies::add);
        assertEquals(0, host.apps);
        source.read(owner, app, token, replies::add);
        assertEquals("partial", replies.get(2).opt("coverage"));
        assertFalse(replies.get(2).has("value"));
        assertEquals(0, host.samples);
        host.total = new AppTotals(720, "same-version");
        for (int i = 0; i < 2; i++) {
            source.read(owner, app, token, replies::add);
            assertEquals(720, replies.get(i + 3).optLong("value"));
            assertEquals("seconds", replies.get(i + 3).opt("unit"));
            assertFalse(replies.get(i + 3).has("accuracy_m"));
        }
        host.permission = false;
        source.read(owner, app, token, replies::add);
        assertEquals("denied", replies.get(5).opt("coverage"));
        assertEquals(3, host.apps);
    }

    @Test public void windowAndPurposeAndAliasCannotBeWidened() throws Exception {
        var wire = new JSONObject().put("measure_id", LOCATION).put("unit", "boolean")
            .put("alias", "area").put("start_on", day.toString()).put("end_on", day.plusDays(1).toString())
            .put("zone", "UTC").put("window", "once").put("purpose", "workflow").put("placement", "run")
            .put("binding", location.binding());
        assertTrue(Scope.parse(wire).valid(host.wall));
        for (String key : List.of("measure_id", "unit", "alias", "window", "binding", "placement", "purpose")) {
            var changed = new JSONObject(wire.toString()).put(key, "invalid.value");
            assertNull(approve(Scope.parse(changed)));
        }
        assertThrows(IllegalArgumentException.class, () -> Scope.parse(wire.put("latitude", 0)));
        assertEquals(0, host.prompts);
    }

    @Test public void appTotalsAreIdempotentAndCorrectionsReplaceOneDay() {
        var start = day.minusDays(2);
        var rows = new java.util.HashMap<LocalDate,String>();
        rows.put(start, "APP\tlisted\t9\nAPP\tlisted\t9\nCATEGORY\taudio\t15\nAPP\tother\t500");
        var missing = AppTotals.read("grant", "listed", start, day, rows::get);
        assertNull(missing);
        rows.put(start.plusDays(1), "APP\tlisted\t0");
        var original = AppTotals.read("grant", "listed", start, day, rows::get);
        assertEquals(540, original.seconds());
        assertEquals(original, AppTotals.read("grant", "listed", start, day, rows::get));
        rows.put(start, "APP\tlisted\t11");
        var replacement = AppTotals.read("grant", "listed", start, day, rows::get);
        assertEquals(660, replacement.seconds());
        assertNotEquals(original.version(), replacement.version());
        assertNotEquals(replacement.version(), AppTotals.read("new", "listed", start, day, rows::get).version());
        for (var invalid : List.of("APP\tlisted\t1\nAPP\tlisted\t2", "APP\tlisted\t-3", "CATEGORY\tlisted\t1")) {
            rows.put(start, invalid);
            assertNull(AppTotals.read("grant", "listed", start, day, rows::get));
        }
    }

    private final class Fixture implements Port {
        long wall = day.atTime(13, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli();
        long elapsed = 200_000;
        boolean allow = true, permission = true, current = true, visible = true, capable = true;
        int samples, prompts, apps;
        long approvalTimeout, observationTimeout;
        Consumer<Match> complete;
        AppTotals total;
        public long wall() { return wall; }
        public long elapsed() { return elapsed; }
        public boolean available(String id) { return capable; }
        public boolean current(Identity user, Scope scope) { return current && user.equals(owner); }
        public boolean foreground() { return visible; }
        public boolean permission(Scope scope) { return permission; }
        public void confirm(Scope scope, long timeout, Consumer<Boolean> callback) {
            approvalTimeout = timeout;
            prompts++;
            callback.accept(allow);
        }
        public void observe(long timeout, Consumer<Match> callback) {
            observationTimeout = timeout;
            samples++;
            complete = callback;
        }
        public AppTotals app(Scope scope) { apps++; return total; }
        public void cancel() {}
    }
}
