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
    private static final String CORE_HOST = "yemqnhnztlbyxmjxidis.supabase.co";
    private static final String CORE_ORIGIN = "https://" + CORE_HOST;
    private static final String OWNER = "11111111-1111-4111-8111-111111111111";
    private static final String OTHER = "22222222-2222-4222-8222-222222222222";

    private static JSONObject claims(String owner, String session) throws Exception {
        return new JSONObject().put("sub", owner).put("session_id", session).put("role", "authenticated")
            .put("aud", "authenticated").put("iss", CORE_ORIGIN + "/auth/v1").put("is_anonymous", false)
            .put("exp", NOW / 1000 + 3600);
    }

    private static SessionStore.Session session(JSONObject claims, String owner, String url, long expiry) {
        String token = "fixture." + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8)) + ".signature";
        return new SessionStore.Session(url, "publishable-fixture", token, expiry, owner, "fixture-device");
    }

    private static SessionStore.Session session(String owner, String authSession) throws Exception {
        return session(claims(owner, authSession), owner, CORE_ORIGIN, NOW + 3_600_000);
    }

    @Test public void siteIdentityCarriesOnlyOwnerSessionAndEarlierExpiryWithoutSendingARequest() throws Exception {
        AtomicReference<SessionStore.Session> active = new AtomicReference<>(session(OWNER, "one"));
        LifeDataSessionClient client = new LifeDataSessionClient(active::get, () -> NOW, (uri, key, token, body) -> {
            throw new AssertionError("A local site measure attempted to send an RPC");
        });
        assertEquals(new LifeDataSessionClient.SiteIdentity(OWNER, "one", NOW + 3_570_000), client.siteIdentity());
        active.set(session(claims(OWNER, "two").put("exp", NOW / 1000 + 90), OWNER, CORE_ORIGIN, NOW + 3_600_000));
        assertEquals(new LifeDataSessionClient.SiteIdentity(OWNER, "two", NOW + 60_000), client.siteIdentity());
        active.set(session(claims(OTHER, "three"), OTHER, CORE_ORIGIN, NOW + 90_000));
        assertEquals(new LifeDataSessionClient.SiteIdentity(OTHER, "three", NOW + 60_000), client.siteIdentity());
        active.set(session(claims(OTHER, "three"), OTHER, CORE_ORIGIN, NOW));
        assertEquals(new LifeDataSessionClient.SiteIdentity(OTHER, null, 0), client.siteIdentity());
        active.set(session(claims(OTHER, "three").put("client_id", "external"), OTHER, CORE_ORIGIN, NOW + 90_000));
        assertNull(client.siteIdentity());
        active.set(null);
        assertNull(client.siteIdentity());
    }

    @Test public void scopedDeviceReadsRequireTheExactLiveFirstPartySession() throws Exception {
        AtomicReference<SessionStore.Session> active = new AtomicReference<>(session(OWNER, "session-one"));
        LifeDataSessionClient client = new LifeDataSessionClient(active::get, () -> NOW, (uri, key, token, body) -> {
            throw new AssertionError("A current identity check reached the network");
        });
        assertTrue(client.currentIdentity(OWNER, "session-one"));
        assertFalse(client.currentIdentity(OTHER, "session-one"));
        active.set(session(OWNER, "session-two"));
        assertFalse(client.currentIdentity(OWNER, "session-one"));
        active.set(session(claims(OWNER, "session-one").put("client_id", "delegated"), OWNER,
            CORE_ORIGIN, NOW + 3_600_000));
        assertFalse(client.currentIdentity(OWNER, "session-one"));
        active.set(null);
        assertFalse(client.currentIdentity(OWNER, "session-one"));
    }

    @Test public void sendsOnlyTheRpcBodyAndUsesTheNativeSessionForAuthentication() throws Exception {
        SessionStore.Session session = session(OWNER, "session-one");
        AtomicInteger calls = new AtomicInteger();
        LifeDataSessionClient client = new LifeDataSessionClient(() -> session, () -> NOW, (uri, key, token, body) -> {
            calls.incrementAndGet();
            assertEquals(CORE_ORIGIN + "/rest/v1/rpc/life_upsert_health_day", uri.toString());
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

    @Test public void rejectsSignedOutMismatchedAndOauthSessionsForCollectionAndTransport() throws Exception {
        SessionStore.Session valid = session(OWNER, "session-one");
        JSONObject oauth = claims(OWNER, "session-one").put("client_id", "oauth-client");
        JSONObject nullClient = claims(OWNER, "session-one").put("client_id", JSONObject.NULL);
        JSONObject wrongIssuer = claims(OWNER, "session-one").put("iss", "https://other.example.invalid/auth/v1");
        JSONObject wrongAudience = claims(OWNER, "session-one").put("aud", "other");
        JSONObject missingAnonymous = claims(OWNER, "session-one");
        missingAnonymous.remove("is_anonymous");
        JSONObject missingExpiry = claims(OWNER, "session-one");
        missingExpiry.remove("exp");
        JSONObject anonymous = claims(OWNER, "session-one").put("is_anonymous", true);
        JSONObject noSession = claims(OWNER, "session-one").put("session_id", "");
        JSONObject wrongRole = claims(OWNER, "session-one").put("role", "service_role");
        SessionStore.Session[] refused = {null,
            session(claims(OTHER, "session-one"), OWNER, valid.url, valid.expiresAt),
            session(oauth, OWNER, valid.url, valid.expiresAt),
            session(nullClient, OWNER, valid.url, valid.expiresAt),
            session(wrongIssuer, OWNER, valid.url, valid.expiresAt),
            session(wrongAudience, OWNER, valid.url, valid.expiresAt),
            session(missingAnonymous, OWNER, valid.url, valid.expiresAt),
            session(missingExpiry, OWNER, valid.url, valid.expiresAt),
            session(anonymous, OWNER, valid.url, valid.expiresAt),
            session(noSession, OWNER, valid.url, valid.expiresAt),
            session(wrongRole, OWNER, valid.url, valid.expiresAt),
            new SessionStore.Session(valid.url, valid.key, "not-a-jwt", valid.expiresAt, OWNER, "device")};
        for (SessionStore.Session value : refused) {
            LifeDataSessionClient client = new LifeDataSessionClient(() -> value, () -> NOW, (uri, key, token, body) -> {
                throw new AssertionError("A refused session reached the network");
            });
            assertNull(client.currentSession());
            assertNull(client.storedOwnerId());
            assertThrows(IOException.class, () -> client.write(OWNER, "life_upsert_health_day", new JSONObject()));
        }
    }

    @Test public void expiryKeepsTheStoredOwnerAndBlocksEveryPhoneDataWriter() throws Exception {
        JSONObject expired = claims(OWNER, "s").put("exp", NOW / 1000 - 86_400);
        SessionStore.Session[] sessions = {
            session(expired, OWNER, CORE_ORIGIN, NOW + 3_600_000),
            session(claims(OWNER, "s"), OWNER, CORE_ORIGIN, NOW + 30_000),
            session(expired, OWNER, CORE_ORIGIN, NOW - 86_400_000)
        };
        for (SessionStore.Session value : sessions) {
            LifeDataSessionClient client = new LifeDataSessionClient(() -> value, () -> NOW, (uri, key, token, body) -> {
                throw new AssertionError("An expired session reached the network");
            });
            assertEquals(OWNER, client.storedOwnerId());
            assertNull(client.ownerId());
            for (String rpc : new String[] {"life_upsert_usage_day", "life_upsert_health_day", "life_command"}) {
                assertThrows(IOException.class, () -> client.write(OWNER, rpc, new JSONObject()));
            }
        }
    }

    @Test public void acceptsOnlyTheCoreOriginAndItsRootUrl() throws Exception {
        for (String url : new String[] {"http://" + CORE_HOST, "https://name@" + CORE_HOST, CORE_ORIGIN + ":8443",
                CORE_ORIGIN + "/path", CORE_ORIGIN + "?key=x", CORE_ORIGIN + "#fragment",
                "https:relative", "not a URL"}) {
            SessionStore.Session value = session(claims(OWNER, "s"), OWNER, url, NOW + 3_600_000);
            assertFalse(LifeDataSessionClient.usable(value, NOW));
            LifeDataSessionClient client = new LifeDataSessionClient(() -> value, () -> NOW, (uri, key, token, body) -> {
                throw new AssertionError("An untrusted origin reached the network");
            });
            assertNull(client.storedOwnerId());
        }
        assertTrue(LifeDataSessionClient.usable(session(claims(OWNER, "s"), OWNER,
            CORE_ORIGIN + "/", NOW + 3_600_000), NOW));
    }

    @Test public void refusesAReplacementSessionWithAMatchingIssuerOnAnotherOrigin() throws Exception {
        String otherOrigin = "https://other.example.invalid";
        SessionStore.Session original = session(OWNER, "s");
        SessionStore.Session replacement = session(claims(OWNER, "s").put("iss", otherOrigin + "/auth/v1"),
            OWNER, otherOrigin, NOW + 3_600_000);
        AtomicReference<SessionStore.Session> active = new AtomicReference<>(original);
        AtomicInteger requests = new AtomicInteger();
        LifeDataSessionClient client = new LifeDataSessionClient(active::get, () -> NOW, (uri, key, token, body) -> {
            requests.incrementAndGet();
            return new LifeDataSessionClient.Reply(200, "{}");
        });

        assertSame(original, client.currentSession());
        active.set(replacement);
        assertThrows(IOException.class, () -> client.write(OWNER, "life_upsert_usage_day", new JSONObject()));
        assertNull(client.currentSession());
        assertEquals(0, requests.get());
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
            OWNER, CORE_ORIGIN, NOW + 7_200_000);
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
