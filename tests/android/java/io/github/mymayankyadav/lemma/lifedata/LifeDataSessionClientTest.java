package io.github.mymayankyadav.lemma.lifedata;

import static org.junit.Assert.*;

import io.github.mymayankyadav.lemma.SessionStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import org.junit.Test;

public final class LifeDataSessionClientTest {
    private static final long NOW = 1_800_000_000_000L;
    private static final String OWNER = "11111111-1111-4111-8111-111111111111";
    private static final String OTHER = "22222222-2222-4222-8222-222222222222";

    private static JSONObject claims(String owner, String session) throws Exception {
        return new JSONObject().put("sub", owner).put("session_id", session).put("role", "authenticated")
            .put("aud", "authenticated").put("iss", "https://core.example.invalid/auth/v1").put("is_anonymous", false)
            .put("exp", NOW / 1000 + 3600);
    }

    private static SessionStore.Session session(JSONObject claims, String owner, String url, long expiry) {
        String token = "fixture." + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8)) + ".signature";
        return new SessionStore.Session(url, "publishable-fixture", token, expiry, owner, "fixture-device");
    }

    private static SessionStore.Session session(String owner, String authSession) throws Exception {
        return session(claims(owner, authSession), owner, "https://core.example.invalid", NOW + 3_600_000);
    }

    @Test public void sendsOnlyTheRpcBodyAndUsesTheNativeSessionForAuthentication() throws Exception {
        SessionStore.Session session = session(OWNER, "session-one");
        AtomicInteger calls = new AtomicInteger();
        LifeDataSessionClient client = new LifeDataSessionClient(() -> session, () -> NOW, (uri, key, token, body) -> {
            calls.incrementAndGet();
            assertEquals("https://core.example.invalid/rest/v1/rpc/life_upsert_health_day", uri.toString());
            assertEquals(session.key, key);
            assertEquals(session.accessToken, token);
            assertEquals("{\"p_steps\":42}", new String(body, StandardCharsets.UTF_8));
            return new LifeDataSessionClient.Reply(200, "{\"day\":\"2026-12-05\"}");
        });
        assertEquals(OWNER, client.ownerId());
        assertEquals("2026-12-05", client.write(OWNER, "life_upsert_health_day", new JSONObject().put("p_steps", 42))
            .getString("day"));
        assertEquals(1, calls.get());
    }

    @Test public void rejectsSignedOutExpiredMismatchedAndOauthSessionsBeforeTransport() throws Exception {
        SessionStore.Session valid = session(OWNER, "session-one");
        JSONObject oauth = claims(OWNER, "session-one").put("client_id", "oauth-client");
        JSONObject nullClient = claims(OWNER, "session-one").put("client_id", JSONObject.NULL);
        JSONObject wrongIssuer = claims(OWNER, "session-one").put("iss", "https://other.example.invalid/auth/v1");
        JSONObject wrongAudience = claims(OWNER, "session-one").put("aud", "other");
        JSONObject missingAnonymous = claims(OWNER, "session-one");
        missingAnonymous.remove("is_anonymous");
        JSONObject expired = claims(OWNER, "session-one").put("exp", NOW / 1000 + 30);
        JSONObject anonymous = claims(OWNER, "session-one").put("is_anonymous", true);
        JSONObject noSession = claims(OWNER, "session-one").put("session_id", "");
        JSONObject wrongRole = claims(OWNER, "session-one").put("role", "service_role");
        SessionStore.Session[] refused = {null,
            session(claims(OWNER, "session-one"), OWNER, valid.url, NOW + 30_000),
            session(claims(OTHER, "session-one"), OWNER, valid.url, valid.expiresAt),
            session(oauth, OWNER, valid.url, valid.expiresAt),
            session(nullClient, OWNER, valid.url, valid.expiresAt),
            session(wrongIssuer, OWNER, valid.url, valid.expiresAt),
            session(wrongAudience, OWNER, valid.url, valid.expiresAt),
            session(missingAnonymous, OWNER, valid.url, valid.expiresAt),
            session(expired, OWNER, valid.url, valid.expiresAt),
            session(anonymous, OWNER, valid.url, valid.expiresAt),
            session(noSession, OWNER, valid.url, valid.expiresAt),
            session(wrongRole, OWNER, valid.url, valid.expiresAt),
            new SessionStore.Session(valid.url, valid.key, "not-a-jwt", valid.expiresAt, OWNER, "device")};
        for (SessionStore.Session value : refused) {
            LifeDataSessionClient client = new LifeDataSessionClient(() -> value, () -> NOW, (uri, key, token, body) -> {
                throw new AssertionError("A refused session reached the network");
            });
            assertNull(client.currentSession());
            assertThrows(IOException.class, () -> client.write(OWNER, "life_upsert_health_day", new JSONObject()));
        }
    }

    @Test public void acceptsOnlyAnHttpsOriginWithoutEmbeddedCredentialsOrPaths() throws Exception {
        for (String url : new String[] {"http://core.example.invalid", "https://name@core.example.invalid",
                "https://core.example.invalid/path", "https://core.example.invalid?key=x",
                "https://core.example.invalid#fragment", "https:relative", "not a URL"}) {
            SessionStore.Session value = session(claims(OWNER, "s"), OWNER, url, NOW + 3_600_000);
            assertFalse(LifeDataSessionClient.usable(value, NOW));
        }
        assertTrue(LifeDataSessionClient.usable(session(claims(OWNER, "s"), OWNER,
            "https://core.example.invalid/", NOW + 3_600_000), NOW));
    }

    @Test public void refusesAnOwnerMismatchAndAnUnlistedRpcWithoutSending() throws Exception {
        SessionStore.Session session = session(OWNER, "s");
        LifeDataSessionClient client = new LifeDataSessionClient(() -> session, () -> NOW, (uri, key, token, body) -> {
            throw new AssertionError("An unbound write reached the network");
        });
        assertThrows(IOException.class, () -> client.write(OTHER, "life_upsert_usage_day", new JSONObject()));
        assertThrows(IOException.class, () -> client.write(OWNER, "arbitrary_rpc", new JSONObject()));
        assertThrows(IOException.class, () -> client.write(OWNER, "life_command", null));
    }

    @Test public void refusesAChangedOwnerOrAuthSessionBeforeSending() throws Exception {
        SessionStore.Session original = session(OWNER, "first");
        for (SessionStore.Session changed : new SessionStore.Session[] {session(OTHER, "other"), session(OWNER, "second")}) {
            AtomicInteger reads = new AtomicInteger();
            LifeDataSessionClient client = new LifeDataSessionClient(() -> reads.incrementAndGet() == 1 ? original : changed,
                () -> NOW, (uri, key, token, body) -> { throw new AssertionError("Changed session was sent"); });
            assertThrows(IOException.class, () -> client.write(OWNER, "life_upsert_health_day", new JSONObject()));
        }
    }

    @Test public void doesNotAcknowledgeAWriteAfterSignOut() throws Exception {
        AtomicReference<SessionStore.Session> active = new AtomicReference<>(session(OWNER, "first"));
        LifeDataSessionClient client = new LifeDataSessionClient(active::get, () -> NOW, (uri, key, token, body) -> {
            active.set(null);
            return new LifeDataSessionClient.Reply(200, "{}");
        });
        assertThrows(IOException.class, () -> client.write(OWNER, "life_upsert_usage_day", new JSONObject()));
    }

    @Test public void tokenRefreshWithinTheSameOwnerSessionCanAcknowledge() throws Exception {
        AtomicReference<SessionStore.Session> active = new AtomicReference<>(session(OWNER, "first"));
        SessionStore.Session refreshed = session(claims(OWNER, "first").put("exp", NOW / 1000 + 7200),
            OWNER, "https://core.example.invalid", NOW + 7_200_000);
        LifeDataSessionClient client = new LifeDataSessionClient(active::get, () -> NOW, (uri, key, token, body) -> {
            active.set(refreshed);
            return new LifeDataSessionClient.Reply(200, "{\"written\":true}");
        });
        assertTrue(client.write(OWNER, "life_upsert_health_day", new JSONObject()).getBoolean("written"));
    }

    @Test public void redirectsServerErrorsAndMalformedRepliesAreNotAcknowledgements() throws Exception {
        SessionStore.Session session = session(OWNER, "s");
        for (LifeDataSessionClient.Reply response : new LifeDataSessionClient.Reply[] {
                new LifeDataSessionClient.Reply(302, "{}"), new LifeDataSessionClient.Reply(401, "{}"),
                new LifeDataSessionClient.Reply(503, "{}"), new LifeDataSessionClient.Reply(200, "null"),
                new LifeDataSessionClient.Reply(200, "[]"), new LifeDataSessionClient.Reply(200, "not json"),
                new LifeDataSessionClient.Reply(200, "x".repeat(65_537))}) {
            LifeDataSessionClient client = new LifeDataSessionClient(() -> session, () -> NOW,
                (uri, key, token, body) -> response);
            assertThrows(IOException.class, () -> client.write(OWNER, "life_upsert_health_day", new JSONObject()));
        }
    }
}
