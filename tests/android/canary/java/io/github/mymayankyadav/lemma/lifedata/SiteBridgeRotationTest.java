package io.github.mymayankyadav.lemma.lifedata;

import static org.junit.Assert.*;

import io.github.mymayankyadav.lemma.SessionStore;
import io.github.mymayankyadav.lemma.browser.activity.ledger.SiteOwner;
import io.github.mymayankyadav.lemma.lifedata.SiteLedgerRotationTest.Fixture;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Set;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Canary request and binding contract with the real ledger. No Android activity or UI is installed here. */
public final class SiteBridgeRotationTest {
    @Rule public final TemporaryFolder root = new TemporaryFolder();

    private static final String RULE_ALIAS = "checkin_9f206a7a82a24200bd130502abcdef01";
    private static final long INITIAL = 1, ROTATED = 2;

    private static JSONObject requested(Fixture f) throws Exception {
        return f.scope().put("alias", RULE_ALIAS);
    }

    private static LocalMeasureRequest request(String action, String owner, String session,
            JSONObject scope, String grant) throws Exception {
        JSONObject body = new JSONObject().put("protocol_version", 1).put("owner", owner)
                .put("sessionId", session).put("action", action).put("scope", scope);
        if ("approve".equals(action)) body.put("expiresAt", Fixture.EXPIRES);
        else body.put("grant", grant);
        if ("remove".equals(action)) body.put("erase", true);
        LocalMeasureRequest parsed = LocalMeasureRequest.parse(body, Fixture.NOW);
        assertNotNull(parsed);
        assertTrue(parsed.site());
        assertTrue(parsed.current(null));
        return parsed;
    }

    private static JSONObject resolve(SiteGrantBindings links, LocalMeasureRequest call,
            long generation) throws Exception {
        return links.resolve(call, DeviceMeasures.Scope.parse(call.scope()), generation, Fixture.NOW);
    }

    private static SiteGrantBindings bound(Fixture f) throws Exception {
        LocalMeasureRequest approve = request("approve", Fixture.OWNER, Fixture.OLD, requested(f), null);
        SiteGrantBindings links = new SiteGrantBindings();
        assertTrue(links.put(approve, DeviceMeasures.Scope.parse(approve.scope()), Fixture.ALIAS,
                f.grant, INITIAL, Fixture.NOW));
        return links;
    }

    private static void assertExactSource(Fixture f, LocalMeasureRequest call, JSONObject local) throws Exception {
        assertNotNull("The original grant must identify the exact selected source", local);
        assertEquals(RULE_ALIAS, call.scope().getString("alias"));
        assertEquals(f.grant, call.grant());
        assertEquals(10, local.length());
        assertEquals(DeviceMeasures.Scope.parse(f.scope()), DeviceMeasures.Scope.parse(local));
    }

    private static void assertLiveRead(Fixture f, SiteGrantBindings links) throws Exception {
        LocalMeasureRequest read = request("read", Fixture.OWNER, Fixture.OLD, requested(f), f.grant);
        JSONObject local = resolve(links, read, INITIAL);
        assertExactSource(f, read, local);
        JSONObject reply = read.result(f.read(read.identity().owner(), read.identity().sessionId(),
                local, read.grant()), Fixture.NOW);
        assertTrue(reply.getBoolean("ok"));
        JSONObject projected = reply.getJSONObject("reading");
        assertEquals(Set.of("coverage", "unit", "value", "version", "as_of"), JsonKeys.of(projected));
        assertEquals("complete", projected.getString("coverage"));
        assertEquals("count", projected.getString("unit"));
        assertEquals(1L, projected.getLong("value"));
    }

    @Test public void foreignOwnerWrongScopeAndUnknownGrantCannotConsumeTheLiveBinding() throws Exception {
        Fixture f = new Fixture(root.newFolder().toPath());
        SiteGrantBindings links = bound(f);
        assertNull(resolve(links, request("remove", Fixture.OTHER, Fixture.OLD, requested(f), f.grant), INITIAL));
        assertNull(resolve(links, request("remove", Fixture.OWNER, Fixture.OLD,
                requested(f).put("binding", "b".repeat(64)), f.grant), INITIAL));
        assertNull(resolve(links, request("remove", Fixture.OWNER, Fixture.OLD,
                requested(f).put("alias", Fixture.ALIAS), f.grant), INITIAL));
        assertNull(resolve(links, request("remove", Fixture.OWNER, Fixture.OLD, requested(f), "other_grant"), INITIAL));
        assertLiveRead(f, links);
        f.assertStored();
    }

    @Test public void replacementSessionCanEraseOnlyTheOriginalSourceWithoutRestoringReadAccess() throws Exception {
        Fixture f = new Fixture(root.newFolder().toPath());
        SiteGrantBindings links = bound(f);
        assertLiveRead(f, links);
        f.rotate();
        links.clear(); // CanaryLocalMeasures.sessionChanged retires the old links before the next request.
        for (String session : new String[]{Fixture.OLD, Fixture.CURRENT}) {
            LocalMeasureRequest read = request("read", Fixture.OWNER, session, requested(f), f.grant);
            assertNull(resolve(links, read, ROTATED));
            JSONObject denied = f.read(Fixture.OWNER, session, f.scope(), f.grant);
            assertEquals(Set.of("coverage"), JsonKeys.of(denied));
            assertEquals("denied", denied.getString("coverage"));
        }
        f.assertStored();
        f.disable();
        assertNull(resolve(links, request("remove", Fixture.OTHER, Fixture.CURRENT, requested(f), f.grant), ROTATED));
        assertNull(resolve(links, request("remove", Fixture.OWNER, Fixture.OLD, requested(f), f.grant), ROTATED));
        assertNull(resolve(links, request("remove", Fixture.OWNER, Fixture.CURRENT, requested(f), f.grant + "x"), ROTATED));
        assertNull(resolve(links, request("remove", Fixture.OWNER, Fixture.CURRENT,
                requested(f).put("binding", "b".repeat(64)), f.grant), ROTATED));
        f.assertStored();

        LocalMeasureRequest remove = request("remove", Fixture.OWNER, Fixture.CURRENT, requested(f), f.grant);
        assertTrue(remove.allowed(false, false, false));
        assertTrue(remove.erase());
        JSONObject local = resolve(links, remove, ROTATED);
        assertExactSource(f, remove, local);
        boolean erased = f.remove(remove.identity().owner(), remove.identity().sessionId(), local,
                remove.grant(), remove.erase());
        JSONObject reply = remove.result(erased, Fixture.NOW);
        assertEquals(Set.of("protocol_version", "owner", "sessionId", "ok", "removed"), JsonKeys.of(reply));
        assertEquals(Fixture.OWNER, reply.getString("owner"));
        assertEquals(Fixture.CURRENT, reply.getString("sessionId"));
        assertTrue(reply.getBoolean("ok"));
        assertTrue(reply.getBoolean("removed"));
        f.assertErasedAfterReopen();
        assertNull(resolve(links, remove, ROTATED));
    }

    /** What the app's own session client reports after the store saved this token. */
    private static LifeDataSessionClient.SiteIdentity stored(String owner, String session, long expires)
            throws Exception {
        String claims = new JSONObject().put("iss", "https://yemqnhnztlbyxmjxidis.supabase.co/auth/v1")
                .put("sub", owner).put("role", "authenticated").put("aud", "authenticated")
                .put("is_anonymous", false).put("session_id", session).put("exp", expires / 1000).toString();
        String token = "e30." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(claims.getBytes(StandardCharsets.UTF_8)) + ".signature";
        SessionStore.Session saved = new SessionStore.Session("https://yemqnhnztlbyxmjxidis.supabase.co",
                "publishable", token, expires, owner, "device");
        var user = new LifeDataSessionClient(() -> saved, () -> Fixture.NOW, (uri, key, access, body) -> {
            throw new AssertionError("No request is sent");
        }).siteIdentity();
        assertNotNull(user);
        assertEquals(owner, user.owner());
        return user;
    }

    /** The two steps of CanaryLocalMeasures.sessionChanged. */
    private static void announce(SiteGrantBindings links, LifeDataSessionClient.SiteIdentity user) {
        links.clear();
        links.follow(user);
    }

    private static LocalMeasureRequest removal(Fixture f, String owner, String session) throws Exception {
        return request("remove", owner, session, requested(f), f.grant);
    }

    @Test public void renewedTokensOfTheSameSessionKeepRemovalAndEndReads() throws Exception {
        Fixture f = new Fixture(root.newFolder().toPath());
        SiteGrantBindings links = bound(f);
        assertLiveRead(f, links);
        for (int hour = 1; hour <= 3; hour++) {
            announce(links, stored(Fixture.OWNER, Fixture.OLD, Fixture.NOW + hour * 3_600_000L));
            f.ledger.session(new SiteOwner(Fixture.OWNER, Fixture.OLD));
        }
        assertNull(resolve(links, request("read", Fixture.OWNER, Fixture.OLD, requested(f), f.grant), INITIAL));
        assertNull(resolve(links, removal(f, Fixture.OTHER, Fixture.OLD), ROTATED));
        assertNull(resolve(links, removal(f, Fixture.OWNER, Fixture.CURRENT), ROTATED));
        assertNull(resolve(links, request("remove", Fixture.OWNER, Fixture.OLD,
                requested(f).put("binding", "b".repeat(64)), f.grant), ROTATED));
        f.assertStored();

        LocalMeasureRequest remove = removal(f, Fixture.OWNER, Fixture.OLD);
        JSONObject local = resolve(links, remove, ROTATED);
        assertExactSource(f, remove, local);
        assertTrue(f.remove(Fixture.OWNER, Fixture.OLD, local, remove.grant(), remove.erase()));
        f.assertErasedAfterReopen();
        assertNull(resolve(links, remove, ROTATED));
    }

    @Test public void renewedTokenDoesNotReviveAReplacedSession() throws Exception {
        Fixture f = new Fixture(root.newFolder().toPath());
        SiteGrantBindings links = bound(f);
        announce(links, stored(Fixture.OWNER, Fixture.OLD, Fixture.NOW + 3_600_000L));
        announce(links, stored(Fixture.OWNER, Fixture.CURRENT, Fixture.NOW + 3_600_000L));
        announce(links, stored(Fixture.OWNER, Fixture.CURRENT, Fixture.NOW + 7_200_000L));
        f.rotate();
        assertNull(resolve(links, removal(f, Fixture.OWNER, Fixture.OLD), ROTATED));
        LocalMeasureRequest remove = removal(f, Fixture.OWNER, Fixture.CURRENT);
        assertExactSource(f, remove, resolve(links, remove, ROTATED));
    }

    @Test public void signOutOrAnotherAccountKeepsNothing() throws Exception {
        for (var user : new LifeDataSessionClient.SiteIdentity[]{null,
                stored(Fixture.OTHER, Fixture.CURRENT, Fixture.NOW + 3_600_000L)}) {
            Fixture f = new Fixture(root.newFolder().toPath());
            SiteGrantBindings links = bound(f);
            announce(links, user);
            // The ledger erases the totals and every right to remove them at the same event.
            f.ledger.session(user == null ? null : new SiteOwner(user.owner(), user.sessionId()));
            f.rotate();
            assertTrue(f.ledger.status().isEmpty());
            assertFalse(f.remove(Fixture.OWNER, Fixture.CURRENT, f.scope(), f.grant, true));
            assertNull(resolve(links, removal(f, Fixture.OTHER, Fixture.CURRENT), ROTATED));
            announce(links, stored(Fixture.OWNER, Fixture.OLD, Fixture.NOW + 3_600_000L));
            for (String session : new String[]{Fixture.OLD, Fixture.CURRENT}) {
                assertNull(resolve(links, removal(f, Fixture.OWNER, session), ROTATED));
            }
        }
    }

    @Test public void anUnusableTokenDoesNotEndTheRemovalOfItsSession() throws Exception {
        Fixture f = new Fixture(root.newFolder().toPath());
        SiteGrantBindings links = bound(f);
        var lapsed = stored(Fixture.OWNER, Fixture.OLD, Fixture.NOW);
        assertNull(lapsed.sessionId());
        announce(links, lapsed);
        assertNull(resolve(links, removal(f, Fixture.OWNER, Fixture.OLD), ROTATED));
        announce(links, stored(Fixture.OWNER, Fixture.OLD, Fixture.NOW + 3_600_000L));
        LocalMeasureRequest remove = removal(f, Fixture.OWNER, Fixture.OLD);
        assertExactSource(f, remove, resolve(links, remove, ROTATED));
    }
}
