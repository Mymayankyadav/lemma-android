package io.github.mymayankyadav.lemma.lifedata;

import static org.junit.Assert.*;

import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class LocalMeasureRequestTest {
    private static final String OWNER = "30357cbc-1a43-4f65-a086-23abf6d41833";
    private static final String SESSION = "d610b370-b062-4cdc-924e-ccaab47865e5";
    private static final long NOW = 1_800_000_000_000L;

    private JSONObject scope() throws Exception {
        return new JSONObject().put("measure_id", "site.visits").put("unit", "count").put("alias", "site_7")
                .put("start_on", "2026-10-30").put("end_on", "2026-10-31").put("zone", "America/New_York")
                .put("window", "day").put("purpose", "goal").put("placement", "goal").put("binding", "a".repeat(64));
    }

    private JSONObject request(String action) throws Exception {
        var value = new JSONObject().put("protocol_version", 1).put("owner", OWNER).put("sessionId", SESSION)
                .put("action", action);
        if (!"availability".equals(action)) value.put("scope", scope());
        if ("approve".equals(action)) value.put("expiresAt", NOW + 120_000L);
        if ("read".equals(action) || "remove".equals(action)) value.put("grant", "opaque_token");
        if ("remove".equals(action)) value.put("erase", false);
        return value;
    }

    private LocalMeasureRequest parse(JSONObject data) { return LocalMeasureRequest.parse(data, NOW); }

    @Test public void exactWireAndOpaqueGrantsOnly() throws Exception {
        for (String action : new String[]{"availability", "approve", "read", "remove"}) {
            assertNotNull(parse(request(action)));
            assertNull(parse(request(action).put("protocol_version", "1")));
            assertNull(parse(request(action).put("sessionId", "wrong")));
            assertNull(parse(request(action).put("latitude", 3)));
        }
        assertNull(parse(request("read").put("scope", scope().put("package", "injected"))));
        assertNull(parse(request("read").put("scope", scope().put("measure_id", "money.expense"))));
        assertNull(parse(request("approve").put("expiresAt", NOW)));
        assertNull(parse(request("approve").put("expiresAt", NOW + 32L * 86_400_000)));
        assertNull(parse(request("read").put("grant", "unbounded.private")));
        assertNull(parse(request("remove").put("erase", 1)));
        assertNull(parse(request("read").put("scope", scope().put("start_on", "2026-10-29"))));
    }

    @Test public void ownerSessionAndProjectionDoNotLeakSourceFieldsOrImplicitZeros() throws Exception {
        var read = parse(request("read"));
        var details = new JSONObject().put("coverage", "complete").put("value", 0L).put("unit", "count")
                .put("version", "s_7").put("as_of", NOW).put("accuracy_m", 1000).put("age_ms", 13)
                .put("alias", "site_7").put("other", "sensitive");
        var result = read.result(details, NOW);
        assertEquals(Set.of("protocol_version","owner","sessionId","ok","reading"), JsonKeys.of(result));
        assertEquals(OWNER, result.get("owner"));
        assertEquals(SESSION, result.get("sessionId"));
        assertEquals(1, result.get("protocol_version"));
        assertTrue(result.getBoolean("ok"));
        var projection = result.getJSONObject("reading");
        assertEquals(Set.of("coverage","unit","value","version","as_of"), JsonKeys.of(projection));
        assertEquals(0L, projection.getLong("value"));
        assertEquals("stale", read.result(details, NOW + 60_000).getJSONObject("reading").get("coverage"));
        assertFalse(read.result(details.put("value", 0.1), NOW).getBoolean("ok"));
        for (String reason : new String[]{"partial", "denied", "stale", "hidden", "unavailable"}) {
            JSONObject blocked = read.result(details.put("coverage", reason), NOW).getJSONObject("reading");
            assertEquals(Set.of("coverage"), JsonKeys.of(blocked));
            assertEquals(reason, blocked.get("coverage"));
        }
    }

    @Test public void discoverApproveAndRemoveHaveSeparateRepliesAndRevokeSurvivesFlagLoss() throws Exception {
        var discovery = parse(request("availability"));
        assertFalse(discovery.allowed(false, true, true));
        assertEquals(Set.of("protocol_version","owner","sessionId","ok","measures"),
                JsonKeys.of(discovery.result(new JSONArray().put("site.visits"), NOW)));
        assertFalse(parse(request("approve")).result(null, NOW).getBoolean("ok"));
        assertEquals("issued", parse(request("approve")).result("issued", NOW).get("grant"));
        var remove = parse(request("remove").put("erase", true));
        assertTrue(remove.allowed(false, false, false));
        assertTrue(remove.erase());
        assertTrue(remove.result(true, NOW).getBoolean("removed"));
        assertFalse(parse(request("read")).allowed(false, true, true));
    }

    @Test public void workflowAndSharedPlacementsNeedTheirOwnAdmissionAndCannotBecomeNotifications() throws Exception {
        var run = parse(request("read").put("scope", scope().put("purpose", "workflow").put("placement", "run")));
        assertFalse(run.allowed(true, false, true));
        assertTrue(run.allowed(true, true, false));
        for (String placement : new String[]{"tutor", "today"}) {
            var shared = parse(request("approve").put("scope", scope().put("purpose", "widget").put("placement", placement)));
            assertTrue(shared.sharing());
            assertFalse(shared.allowed(true, true, false));
            assertFalse(shared.allowed(false, true, true));
            assertTrue(shared.allowed(true, false, true));
        }
        assertNull(parse(request("read").put("scope", scope().put("purpose", "widget").put("placement", "notification"))));
        assertNull(parse(request("read").put("scope", scope().put("placement", "tutor"))));
    }

    @Test public void coarseLocationIsBooleanOnlyAndNeverAWidget() throws Exception {
        var local = scope().put("measure_id", "device.location_match").put("unit", "boolean")
                .put("window", "once").put("alias","home");
        var call = parse(request("read").put("scope", local));
        assertFalse(call.site());
        var reading = new JSONObject().put("coverage", "complete").put("unit", "boolean").put("value", true)
                .put("as_of", NOW).put("version", "once").put("expires_at", NOW + 10).put("accuracy_m", 2000);
        assertFalse(call.result(reading, NOW).toString().contains("accuracy_m"));
        assertEquals("stale", call.result(reading, NOW + 10).getJSONObject("reading").get("coverage"));
        assertFalse(call.result(reading.put("value", 1), NOW).getBoolean("ok"));
        assertNull(parse(request("read").put("scope", local.put("purpose", "widget").put("placement","today"))));
    }

    @Test public void opaqueGoalAliasRequiresLocalSelectionAndDoesNotReturnTheMapping() throws Exception {
        var requested = scope().put("alias", "checkin_9f206a7a82a24200bd130502abcdef01");
        var range = DeviceMeasures.Scope.parse(requested);
        var consent = parse(request("approve").put("scope", requested));
        var read = parse(request("read").put("scope", requested));
        var remove = parse(request("remove").put("scope", requested));
        var links = new SiteGrantBindings();
        assertNull(links.resolve(read, range, 1, NOW));
        assertFalse(links.put(consent, range, "a.private.host", read.grant(), 1, NOW));
        assertTrue(links.put(consent, range, "site_84", read.grant(), 1, NOW));
        for (int i = 0; i < 4; i++) {
            var mapped = links.resolve(read, range, 1, NOW);
            assertEquals("site_84", mapped.get("alias"));
            assertEquals(requested.get("binding"), mapped.get("binding"));
            assertEquals(requested.get("alias"), read.scope().get("alias"));
            assertFalse(consent.result(read.grant(), NOW).toString().contains("site_84"));
        }
        assertNull(links.resolve(read, DeviceMeasures.Scope.parse(scope()), 1, NOW));
        assertNull(links.resolve(read, range, 2, NOW));
        assertNotNull(links.resolve(remove, range, 2, NOW));
        assertNull(links.resolve(read, range, 1, NOW));
        assertNull(links.resolve(remove, range, 2, NOW));
    }

    @Test public void sharedSiteConsentIsSingleUseAndSessionRetirementErasesBindings() throws Exception {
        var requested = scope().put("alias", "widget_alias").put("purpose", "widget").put("placement", "tutor");
        var range = DeviceMeasures.Scope.parse(requested);
        var consent = parse(request("approve").put("scope", requested));
        var read = parse(request("read").put("scope", requested));
        var links = new SiteGrantBindings();
        assertTrue(links.put(consent, range, "site_84", read.grant(), 5, NOW));
        var different = parse(request("read").put("scope", requested).put("sessionId", OWNER));
        assertNull(links.resolve(different, range, 5, NOW));
        assertNotNull(links.resolve(read, range, 5, NOW));
        assertNull(links.resolve(read, range, 5, NOW));
        assertTrue(links.put(consent, range, "site_8", read.grant(), 5, NOW));
        links.clear();
        assertNull(links.resolve(read, range, 5, NOW));
    }
}
