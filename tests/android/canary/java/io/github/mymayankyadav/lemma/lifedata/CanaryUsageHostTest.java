package io.github.mymayankyadav.lemma.lifedata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.mymayankyadav.lemma.SessionStore;
import io.github.mymayankyadav.lemma.usage.UsageHost.Dimension;
import io.github.mymayankyadav.lemma.usage.UsageHost.Row;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

public final class CanaryUsageHostTest {
    private static final String CORE = "https://yemqnhnztlbyxmjxidis.supabase.co";
    private static final String OWNER = "fixture-owner";
    private static final String KEY = "fixture-publishable-key";
    private static final long NOW = Instant.parse("2026-12-06T12:00:00Z").toEpochMilli();
    private static final LocalDate DAY = LocalDate.of(2026, 12, 5);
    private static final Row CATEGORY = new Row(Dimension.CATEGORY, "social", 1500);
    private static final Row APP = new Row(Dimension.APP, "fixture.app", 0);

    private record Request(URI url, String key, String token, JSONObject body) {}

    private final List<Request> requests = new ArrayList<>();
    private SessionStore.Session active = session(OWNER, false);
    private LifeDataSessionClient.Reply reply = receipt(DAY, 2);
    private final CanaryUsageHost host = new CanaryUsageHost(new LifeDataSessionClient(
        () -> active, () -> NOW, (url, key, token, body) -> {
            try {
                requests.add(new Request(url, key, token, new JSONObject(new String(body, StandardCharsets.UTF_8))));
            } catch (JSONException malformed) {
                throw new IOException("Invalid JSON in captured request", malformed);
            }
            return reply;
        }));

    @Test public void serializesBothDimensionsInOneAuthenticatedReplaceRequest() throws IOException, JSONException {
        assertEquals(OWNER, host.usageOwnerId());
        assertEquals(OWNER, host.usageCollectionOwnerId());

        host.upsertUsageDay(OWNER, DAY, List.of(CATEGORY, APP));

        assertEquals(1, requests.size());
        Request request = requests.get(0);
        assertEquals(URI.create(CORE + "/rest/v1/rpc/life_upsert_usage_day"), request.url());
        assertEquals(KEY, request.key());
        assertEquals(active.accessToken, request.token());
        assertEquals(2, request.body().length());
        assertEquals(DAY.toString(), request.body().getString("p_day"));
        JSONArray rows = request.body().getJSONArray("p_rows");
        assertEquals(2, rows.length());
        assertRow(rows.getJSONObject(0), "category", "social", 1500);
        assertRow(rows.getJSONObject(1), "app", "fixture.app", 0);
    }

    @Test public void emptyRowsAreAnAcknowledgedDayReplacement() throws IOException, JSONException {
        reply = receipt(DAY, 0);
        host.upsertUsageDay(OWNER, DAY, List.of());

        assertEquals(1, requests.size());
        assertEquals(0, requests.get(0).body().getJSONArray("p_rows").length());
    }

    @Test public void refusesInvalidAndDuplicateRowsBeforeCallingCore() {
        assertThrows(IOException.class, () -> host.upsertUsageDay(OWNER, DAY, List.of(APP, APP)));
        assertThrows(IOException.class, () -> host.upsertUsageDay(OWNER, DAY, List.of(
            new Row(Dimension.CATEGORY, "social", 1501))));
        assertThrows(IOException.class, () -> host.upsertUsageDay(OWNER, DAY, List.of(
            new Row(Dimension.APP, " ", 1))));
        assertThrows(IOException.class, () -> host.upsertUsageDay(OWNER, DAY, Collections.nCopies(201, APP)));
        assertTrue(requests.isEmpty());
    }

    @Test public void refusesChangedOwnerAndOAuthClientTokensBeforeCallingCore() {
        active = session("another-owner", false);
        assertThrows(IOException.class, () -> host.upsertUsageDay(OWNER, DAY, List.of(APP)));
        active = session(OWNER, true);
        assertNull(host.usageOwnerId());
        assertNull(host.usageCollectionOwnerId());
        assertThrows(IOException.class, () -> host.upsertUsageDay(OWNER, DAY, List.of(APP)));
        assertTrue(requests.isEmpty());
    }

    @Test public void failedCoreRequestDoesNotAcknowledgeTheDay() {
        reply = new LifeDataSessionClient.Reply(500, "{}");

        assertThrows(IOException.class, () -> host.upsertUsageDay(OWNER, DAY, List.of(APP)));
        assertEquals(1, requests.size());
    }

    @Test public void successfulHttpResponseMustAcknowledgeTheMatchingDateAndRowCount() {
        for (LifeDataSessionClient.Reply mismatch : List.of(receipt(DAY.minusDays(1), 1), receipt(DAY, 2),
                new LifeDataSessionClient.Reply(200, "{}"))) {
            reply = mismatch;
            assertThrows(IOException.class, () -> host.upsertUsageDay(OWNER, DAY, List.of(APP)));
        }
        assertEquals(3, requests.size());
    }

    private static LifeDataSessionClient.Reply receipt(LocalDate day, int count) {
        return new LifeDataSessionClient.Reply(200, "{\"day\":\"" + day + "\",\"row_count\":" + count + "}");
    }

    private static void assertRow(JSONObject row, String dimension, String key, int minutes) throws JSONException {
        assertEquals(3, row.length());
        assertEquals(dimension, row.getString("dimension"));
        assertEquals(key, row.getString("key"));
        assertEquals(minutes, row.getInt("minutes"));
    }

    private static SessionStore.Session session(String owner, boolean oauthClient) {
        long expiry = NOW + 3_600_000;
        try {
            JSONObject claims = new JSONObject().put("sub", owner).put("role", "authenticated")
                .put("aud", "authenticated").put("iss", CORE + "/auth/v1").put("is_anonymous", false)
                .put("session_id", "fixture-session").put("exp", expiry / 1000);
            if (oauthClient) claims.put("client_id", "fixture-client");
            String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8));
            return new SessionStore.Session(CORE, KEY, "header." + payload + ".signature", expiry, owner, "");
        } catch (JSONException malformed) {
            throw new AssertionError("Could not build fixture session", malformed);
        }
    }
}
