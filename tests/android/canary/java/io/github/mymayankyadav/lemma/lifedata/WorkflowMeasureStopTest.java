package io.github.mymayankyadav.lemma.lifedata;

import static io.github.mymayankyadav.lemma.lifedata.DeviceMeasures.*;
import static org.junit.Assert.*;

import io.github.mymayankyadav.lemma.browser.journey.JourneyAccess;
import io.github.mymayankyadav.lemma.browser.journey.JourneyAuthority;
import io.github.mymayankyadav.lemma.usage.AppTotals;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import org.json.JSONObject;
import org.junit.Test;

/** Native Stop entry, localMeasure wire, stored references and device source. Only OS samples are synthetic. */
public final class WorkflowMeasureStopTest {
    private static final String OWNER = "10000000-0000-4000-a000-000000000001";
    private static final String SESSION = "20000000-0000-4000-a000-000000000002";
    private static final long NOW = Instant.parse("2026-12-18T12:00:00Z").toEpochMilli();
    private boolean workflows = true;
    private final JourneyAuthority nativeHost = new JourneyAuthority() {
        public boolean approvedKit() { return true; }
        public boolean current(String owner, String session) { return OWNER.equals(owner) && SESSION.equals(session); }
        public boolean workflows() { return workflows; }
        public boolean habitGoals() { return true; }
        public boolean customViews() { return true; }
        public boolean tutorWidgets() { return true; }
        public boolean localFilesAvailable() { return false; }
        public long expiresAtElapsed() { return 60_000; }
    };

    private LocalMeasureRequest call(String action, String measure, String purpose) throws Exception {
        boolean area = LOCATION.equals(measure);
        var scope = new JSONObject().put("measure_id", measure)
            .put("unit", area ? "boolean" : APP.equals(measure) ? "seconds" : "count")
            .put("alias", "local_alias").put("zone", "UTC").put("window", area ? "once" : "day")
            .put("start_on", area ? "2026-12-18" : "2026-12-17")
            .put("end_on", area ? "2026-12-19" : "2026-12-18").put("purpose", purpose)
            .put("placement", switch (purpose) { case "goal" -> "goal"; case "widget" -> "today"; default -> "run"; })
            .put("binding", "a".repeat(64));
        var data = new JSONObject().put("protocol_version", 1).put("owner", OWNER).put("sessionId", SESSION)
            .put("scope", scope).put("action", action);
        if (action.equals("approve")) data.put("expiresAt", NOW + 30_000);
        else data.put("grant", purpose + "_grant");
        var request = LocalMeasureRequest.parse(data, NOW);
        assertNotNull(request);
        return request;
    }

    private JSONObject stopRequest() throws Exception {
        return new JSONObject().put("protocol_version", 1).put("owner", OWNER).put("sessionId", SESSION)
            .put("action", "stop_workflow");
    }

    @Test public void workspaceStopAcceptsOnlyTheExactAuthenticatedProtocolOneCommand() throws Exception {
        var command = LocalMeasureRequest.parse(stopRequest(), NOW);
        assertNotNull(command);
        assertTrue(command.stopping());
        assertNull(command.scope());
        assertNull(command.grant());
        assertNull(LocalMeasureRequest.parse(stopRequest().put("scope", new JSONObject()), NOW));
        assertNull(LocalMeasureRequest.parse(stopRequest().put("grant", "unused"), NOW));
        assertNull(LocalMeasureRequest.parse(stopRequest().put("protocol_version", 2), NOW));
        assertNull(LocalMeasureRequest.parse(stopRequest().put("sessionId", "invalid"), NOW));
        try (var owner = JourneyAccess.bind(nativeHost, OWNER, SESSION)) {
            var reads = JourneyAccess.workflowReads(OWNER, SESSION, 100);
            assertNotNull(reads);
            var denied = command.stopWorkflow(identity -> false);
            assertFalse(denied.getBoolean("ok"));
            assertFalse(denied.has("stopped"));
            assertTrue(reads.current());
            assertFalse(call("read", APP, "workflow").stopWorkflow(identity -> true).getBoolean("ok"));
            assertTrue(reads.current());
        }
    }

    @Test public void workspaceStopCompletesBeforeAcknowledgementEvenAfterFeatureRollback() throws Exception {
        try (var owner = JourneyAccess.bind(nativeHost, OWNER, SESSION)) {
            var read = call("read", LocalMeasureRequest.VISITS, "workflow");
            var consent = call("approve", LocalMeasureRequest.VISITS, "workflow");
            var range = Scope.parse(read.scope());
            var reads = read.reads(100);
            var links = new SiteGrantBindings();
            assertTrue(links.put(consent, range, "site_1", read.grant(), 1, NOW, reads));
            var pending = new CompletableFuture<JSONObject>();
            var replies = new ArrayList<Object>();
            MeasureSources.site(pending, reads, replies::add);
            workflows = false;
            var command = LocalMeasureRequest.parse(stopRequest(), NOW);
            var reply = command.stopWorkflow(user -> nativeHost.current(user.owner(), user.sessionId()));
            assertEquals(java.util.Set.of("protocol_version", "owner", "sessionId", "ok", "stopped"), JsonKeys.of(reply));
            assertEquals(1, reply.get("protocol_version"));
            assertEquals(OWNER, reply.get("owner"));
            assertEquals(SESSION, reply.get("sessionId"));
            assertEquals(Boolean.TRUE, reply.get("ok"));
            assertEquals(Boolean.TRUE, reply.get("stopped"));
            assertTrue(pending.isCancelled());
            assertEquals(1, replies.size());
            assertNull(replies.get(0));
            assertFalse(pending.complete(new JSONObject().put("value", 5)));
            workflows = true;
            assertFalse(read.current(reads));
            assertNull(links.resolve(read, range, 1, NOW));
        }
    }

    @Test public void stopCancelsPendingSiteReadAndFencesStoredGrantAndLateConsent() throws Exception {
        try (var owner = JourneyAccess.bind(nativeHost, OWNER, SESSION)) {
            var links = new SiteGrantBindings();
            var consent = call("approve", LocalMeasureRequest.VISITS, "workflow");
            var read = call("read", LocalMeasureRequest.VISITS, "workflow");
            var range = Scope.parse(read.scope());
            var reads = read.reads(100);
            assertTrue(read.current(reads));
            assertTrue(links.put(consent, range, "site_1", read.grant(), 4, NOW, reads));
            assertNotNull(links.resolve(read, range, 4, NOW));
            var pending = new CompletableFuture<JSONObject>();
            var results = new ArrayList<JSONObject>();
            MeasureSources.site(pending, reads, value -> results.add(read.result(value, NOW)));
            assertTrue(results.isEmpty());

            workflows = false;
            JourneyAccess.stopWorkflow(OWNER);
            assertTrue(pending.isCancelled());
            assertFalse(pending.complete(new JSONObject().put("value", 10)));
            assertEquals(1, results.size());
            assertFalse(results.get(0).getBoolean("ok"));
            assertFalse(results.get(0).has("reading"));
            workflows = true;
            assertFalse(read.current(reads));
            assertFalse(links.put(consent, range, "site_2", "late", 4, NOW, reads));
            assertNull(links.resolve(read, range, 4, NOW));
            assertTrue(links.put(consent, range, "site_2", "fresh", 4, NOW, consent.reads(101)));
            assertNull(links.resolve(read, range, 4, NOW));
        }
    }

    @Test public void onlyMatchingOwnerWorkflowGrantsStop() throws Exception {
        try (var owner = JourneyAccess.bind(nativeHost, OWNER, SESSION)) {
            var links = new SiteGrantBindings();
            for (String purpose : new String[]{"goal", "widget", "workflow"}) {
                var request = call("approve", LocalMeasureRequest.VISITS, purpose);
                var range = Scope.parse(request.scope());
                assertTrue(links.put(request, range, "site_1", purpose + "_grant", 4, NOW, request.reads(100)));
            }
            var read = call("read", LocalMeasureRequest.VISITS, "workflow");
            JourneyAccess.stopWorkflow("unrelated-owner");
            assertNotNull(links.resolve(read, Scope.parse(read.scope()), 4, NOW));
            JourneyAccess.stopWorkflow(OWNER);
            assertNull(links.resolve(read, Scope.parse(read.scope()), 4, NOW));
            for (String purpose : new String[]{"goal", "widget"}) {
                var request = call("read", LocalMeasureRequest.VISITS, purpose);
                assertNotNull(links.resolve(request, Scope.parse(request.scope()), 4, NOW));
            }
        }
    }

    private static final class Phone implements DeviceMeasures.Port {
        Consumer<Match> pending;
        int samples, cancelled, released;
        public long wall() { return NOW; }
        public long elapsed() { return 100; }
        public boolean available(String id) { return true; }
        public boolean current(Identity user, Scope scope) { return true; }
        public boolean foreground() { return true; }
        public boolean permission(Scope scope) { return true; }
        public void confirm(Scope scope, long timeout, Consumer<Boolean> reply) { reply.accept(true); }
        public void observe(long timeout, Consumer<Match> reply) { samples++; pending = reply; }
        public AppTotals app(Scope scope) { samples++; return new AppTotals(30, "r1"); }
        public void cancel() { cancelled++; }
        public void release() { released++; }
    }

    @Test public void stopClosesDeviceAndFencesDelayedObservationAndReusableTotals() throws Exception {
        try (var owner = JourneyAccess.bind(nativeHost, OWNER, SESSION)) {
            for (String measure : new String[]{LOCATION, APP}) {
                var request = call("approve", measure, "workflow");
                var scope = Scope.parse(request.scope());
                var phone = new Phone();
                var source = new DeviceMeasures(phone);
                var approved = new ArrayList<String>();
                source.approve(request.identity(), scope, request.expiresAt(), approved::add);
                String token = approved.get(0);
                assertNotNull(token);
                var sources = new MeasureSources();
                sources.put(token, source, request.reads(100), Runnable::run);
                var results = new ArrayList<JSONObject>();
                sources.get(token).read(request.identity(), scope, token, results::add);
                assertEquals(1, phone.samples);
                if (measure.equals(LOCATION)) assertTrue(results.isEmpty());
                else assertEquals(30, results.remove(0).getLong("value"));

                JourneyAccess.stopWorkflow(OWNER);
                assertNull(sources.get(token));
                assertEquals(1, phone.cancelled);
                assertEquals(1, phone.released);
                if (measure.equals(LOCATION)) {
                    phone.pending.accept(new Match(true, 99, 1000));
                    assertEquals(1, results.size());
                    assertEquals("denied", results.remove(0).getString("coverage"));
                }
                source.read(request.identity(), scope, token, results::add);
                assertEquals("denied", results.get(0).getString("coverage"));
                assertFalse(results.get(0).has("value"));
                assertEquals(1, phone.samples);
            }
        }
    }
}
