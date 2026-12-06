package io.github.mymayankyadav.lemma.lifedata;

import static org.junit.Assert.*;

import io.github.mymayankyadav.lemma.SessionStore;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import org.junit.Test;

public final class CanaryMailHostTest {
    private static final String OWNER = "f74116dd-adb1-44ba-9581-738d54cf0481";
    private static final String OTHER = "8d56d9e7-3ef4-4af7-ac37-a3aee565f2ba";
    private static final String ORIGIN = "https://yemqnhnztlbyxmjxidis.supabase.co";
    private static final long NOW = 1_800_000_000_000L;

    @Test public void sendsIndexCommandWithTheNativeOwnersSessionAndReturnsTheReceipt() throws Exception {
        SessionStore.Session session = session(OWNER, false);
        AtomicReference<SessionStore.Session> current = new AtomicReference<>(session);
        AtomicInteger posts = new AtomicInteger();
        JSONObject request = new JSONObject("""
            {"p":{"operation":"save","resource":"life_mail_messages","operationId":"8ada80d2-c5d5-4a92-9049-427ba5d84134",
            "patch":{"message_key":"imsc:fixture:77:42","dedupe_key":"imsc:fixture:77:42","subject":"Fixture subject",
            "snippet":"","received_at":"2026-12-05T01:20:00Z","expires_at":"2027-03-05T01:20:00Z"}}}
            """);
        LifeDataSessionClient client = new LifeDataSessionClient(current::get, () -> NOW, (url, key, token, body) -> {
            assertEquals(URI.create(ORIGIN + "/rest/v1/rpc/life_command"), url);
            assertEquals(session.key, key);
            assertEquals(session.accessToken, token);
            assertEquals(request.toString(), new String(body, StandardCharsets.UTF_8));
            posts.incrementAndGet();
            return new LifeDataSessionClient.Reply(200, """
                {"status":"applied","operationId":"8ada80d2-c5d5-4a92-9049-427ba5d84134",
                "id":"5c91206e-2dc9-4340-8b2c-50187d640ac4"}
                """);
        });
        CanaryMailHost host = new CanaryMailHost(client);
        assertEquals(OWNER, host.mailOwnerId());
        assertEquals("applied", host.writeMailIndex(OWNER, request).getString("status"));

        current.set(session(OTHER, false));
        assertThrows(IOException.class, () -> host.writeMailIndex(OWNER, request));
        current.set(session(OWNER, true));
        assertNull(host.mailOwnerId());
        assertThrows(IOException.class, () -> host.writeMailIndex(OWNER, request));
        current.set(null);
        assertThrows(IOException.class, () -> host.writeMailIndex(OWNER, request));
        assertEquals(1, posts.get());
    }

    @Test public void bridgeRequestCanOnlyOpenTheConfiguredStartTlsEndpoint() throws Exception {
        CanaryMailHost host = new CanaryMailHost(new LifeDataSessionClient(() -> null, () -> NOW,
            (url, key, token, body) -> { throw new AssertionError("Unexpected network request"); }));
        assertEquals("banyan.imsc.res.in", host.imscServer().hostname());
        assertEquals(143, host.imscServer().port());
        assertTrue(host.imscServer().startTls());
        JSONObject args = new JSONObject().put("host", "banyan.imsc.res.in").put("port", 143)
            .put("user", "fixture-user");
        assertTrue(CanaryMailModule.matchesEndpoint(args));
        assertFalse(CanaryMailModule.matchesEndpoint(args.put("host", "mail.example.invalid")));
        assertFalse(CanaryMailModule.matchesEndpoint(args.put("host", "banyan.imsc.res.in").put("port", 993)));
        assertFalse(CanaryMailModule.matchesEndpoint(args.put("port", "143")));
        assertFalse(CanaryMailModule.matchesEndpoint(args.put("port", 143).put("password", "synthetic")));
    }

    private static SessionStore.Session session(String owner, boolean oauth) throws Exception {
        long expiry = NOW + 3_600_000L;
        JSONObject claims = new JSONObject().put("iss", ORIGIN + "/auth/v1")
            .put("aud", "authenticated").put("role", "authenticated").put("is_anonymous", false).put("sub", owner)
            .put("session_id", "dd6fe3ff-54af-4d35-97e1-1f5712f6f9bd").put("exp", expiry / 1000);
        if (oauth) claims.put("client_id", "fixture-oauth-client");
        String token = "fixture." + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8)) + ".fixture";
        return new SessionStore.Session(ORIGIN, "fixture-publishable-key", token, expiry, owner, "fixture-device");
    }
}
