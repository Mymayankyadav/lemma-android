package io.github.mymayankyadav.lemma.lifedata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.mymayankyadav.lemma.SessionStore;
import io.github.mymayankyadav.lemma.health.HealthHost;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import org.junit.Test;

public final class CanaryHealthHostContractTest {
    private static final String ORIGIN = "https://yemqnhnztlbyxmjxidis.supabase.co";
    private static final String KEY = "test-publishable-key";
    private static final String OWNER = "10000000-0000-4000-a000-000000000001";
    private static final String OTHER = "10000000-0000-4000-a000-000000000002";
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 6);
    private static final LocalDate DAY = TODAY.minusDays(1);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-06T12:00:00Z"), ZoneOffset.UTC);

    private record Call(URI endpoint, String key, String token, String body) {}

    private final List<Call> calls = new ArrayList<>();
    private final AtomicReference<SessionStore.Session> session = new AtomicReference<>(session(OWNER));
    private LifeDataSessionClient.Reply reply = new LifeDataSessionClient.Reply(200, "{\"ok\":true}");
    private Runnable afterPost = () -> {};
    private final CanaryHealthHost host = new CanaryHealthHost(new LifeDataSessionClient(session::get, CLOCK::millis,
        (endpoint, key, token, body) -> {
            calls.add(new Call(endpoint, key, token, new String(body, StandardCharsets.UTF_8)));
            afterPost.run();
            return reply;
        }), CLOCK);

    @Test public void sendsOneOwnerAuthenticatedDayAndKeepsMissingMetricsExplicitlyNull() throws Exception {
        assertEquals(OWNER, host.healthOwnerId());
        host.upsertHealthDay(OWNER, new HealthHost.Day(DAY, 8432L, null, 1500));

        assertEquals(1, calls.size());
        Call call = calls.get(0);
        assertEquals(URI.create(ORIGIN + "/rest/v1/rpc/life_upsert_health_day"), call.endpoint());
        assertEquals(KEY, call.key());
        assertEquals(session.get().accessToken, call.token());
        JSONObject parameters = new JSONObject(call.body());
        assertEquals(Set.of("p_day", "p_steps", "p_sleep_minutes", "p_exercise_minutes"), parameters.keySet());
        assertEquals(DAY.toString(), parameters.getString("p_day"));
        assertEquals(8432, parameters.getInt("p_steps"));
        assertSame(JSONObject.NULL, parameters.get("p_sleep_minutes"));
        assertEquals(1500, parameters.getInt("p_exercise_minutes"));
    }

    @Test public void refusesSignedOutAndPreviousOwnerWithoutSendingHealthData() {
        HealthHost.Day row = new HealthHost.Day(DAY, null, 411, 36);
        session.set(null);
        assertNull(host.healthOwnerId());
        assertThrows(IOException.class, () -> host.upsertHealthDay(OWNER, row));
        session.set(session(OTHER));
        assertEquals(OTHER, host.healthOwnerId());
        assertThrows(IOException.class, () -> host.upsertHealthDay(OWNER, row));
        assertTrue(calls.isEmpty());
    }

    @Test public void propagatesFailedAcknowledgementAndDoesNotReassignAnInFlightRow() {
        HealthHost.Day row = new HealthHost.Day(DAY, null, 411, 36);
        reply = new LifeDataSessionClient.Reply(503, "{}");
        assertThrows(IOException.class, () -> host.upsertHealthDay(OWNER, row));
        reply = new LifeDataSessionClient.Reply(200, "{\"ok\":true}");
        afterPost = () -> session.set(session(OTHER));
        assertThrows(IOException.class, () -> host.upsertHealthDay(OWNER, row));
        assertEquals(2, calls.size());
        assertEquals(calls.get(0).token(), calls.get(1).token());
        assertEquals(calls.get(0).body(), calls.get(1).body());
    }

    @Test public void rejectsDatesAndMetricsOutsideTheWriterContractBeforeTransport() throws Exception {
        assertThrows(IOException.class, () -> host.upsertHealthDay(OWNER, null));
        for (HealthHost.Day row : List.of(
                new HealthHost.Day(null, null, null, null),
                new HealthHost.Day(TODAY.minusDays(31), 1L, null, null),
                new HealthHost.Day(TODAY.plusDays(2), 1L, null, null),
                new HealthHost.Day(DAY, -1L, null, null),
                new HealthHost.Day(DAY, 1_000_001L, null, null),
                new HealthHost.Day(DAY, null, -1, null),
                new HealthHost.Day(DAY, null, null, 1501))) {
            assertThrows(IOException.class, () -> host.upsertHealthDay(OWNER, row));
        }
        assertTrue(calls.isEmpty());
        host.upsertHealthDay(OWNER, new HealthHost.Day(TODAY.minusDays(30), 0L, 1500, null));
        JSONObject parameters = new JSONObject(calls.get(0).body());
        assertEquals(0, parameters.getInt("p_steps"));
        assertSame(JSONObject.NULL, parameters.get("p_exercise_minutes"));
    }

    private static SessionStore.Session session(String owner) {
        long expiresAt = CLOCK.millis() + 180_000L;
        String claims = String.format(Locale.ROOT, "{\"sub\":\"%s\",\"session_id\":\"session-%s\","
            + "\"role\":\"authenticated\",\"aud\":\"authenticated\",\"is_anonymous\":false,"
            + "\"iss\":\"%s/auth/v1\",\"exp\":%d}", owner, owner, ORIGIN, expiresAt / 1000L);
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(claims.getBytes(StandardCharsets.UTF_8));
        return new SessionStore.Session(ORIGIN, KEY, "header." + encoded + ".signature", expiresAt, owner, "test-device");
    }
}
