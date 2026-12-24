package io.github.mymayankyadav.lemma.gateway;

import static org.junit.Assert.*;

import io.github.mymayankyadav.lemma.browser.journey.JourneyAccess;
import io.github.mymayankyadav.lemma.browser.journey.JourneyAuthority;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Base64;
import javax.net.ssl.HttpsURLConnection;
import org.junit.After;
import org.junit.Test;

/** Exercise the native registration path, replacing only HTTPS, clocks and platform capability probes. */
public class CanaryJourneyOwnerTest {
    private static final String OWNER = "009e02c0-06e1-470f-a182-fe93e7f9be99";
    private static final String SESSION = "d654bb1f-1a47-407e-8495-9cbb5470400f";
    private static final long NOW = 1_800_000_000_000L;
    private long version = 2, wall = NOW, elapsed = 100;
    private boolean linked = true, viewer = true;
    private String response = settings("{\"workflows\":true,\"habitGoals\":true}");
    private int status = 200, requests, binds;
    private JourneyAuthority last;
    private final ArrayDeque<Runnable> ui = new ArrayDeque<>();

    private static String settings(String flags) {
        return "[{\"user_id\":\"" + OWNER + "\",\"flags\":" + flags + "}]";
    }

    private static CoreAccess.AppSession session() {
        var payload = """
                {"sub":"%s","iss":"%s/auth/v1","aud":"authenticated","role":"authenticated",
                 "is_anonymous":false,"exp":1800003600,"session_id":"%s"}
                """.formatted(OWNER, CoreAccess.ORIGIN, SESSION);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        return new CoreAccess.AppSession(CoreAccess.ORIGIN.toString(), "fixture_key", "x." + token + ".x",
                OWNER, NOW + 3_600_000);
    }

    private final CoreAccess core = new CoreAccess(CanaryJourneyOwnerTest::session,
            Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC), uri -> {
                requests++;
                assertEquals(CoreAccess.ORIGIN + "/rest/v1/settings?select=user_id,flags&user_id=eq." + OWNER +
                        "&limit=2", uri.toString());
                return new HttpsURLConnection(uri.toURL()) {
                    @Override public void disconnect() {}
                    @Override public void connect() { fail("The transport fixture must not use the network."); }
                    @Override public boolean usingProxy() { return false; }
                    @Override public String getCipherSuite() { return null; }
                    @Override public Certificate[] getLocalCertificates() { return null; }
                    @Override public Certificate[] getServerCertificates() { return null; }
                    @Override public int getResponseCode() {
                        assertEquals("GET", getRequestMethod());
                        assertFalse(getInstanceFollowRedirects());
                        assertTrue(getRequestProperty("Authorization").startsWith("Bearer "));
                        return status;
                    }
                    @Override public InputStream getInputStream() {
                        return new ByteArrayInputStream(response.getBytes(StandardCharsets.UTF_8));
                    }
                };
            });
    private final CanaryJourneyOwner owner = new CanaryJourneyOwner(core, () -> version, () -> wall, () -> elapsed,
            () -> linked, () -> viewer, Runnable::run, ui::add, authority -> {
                binds++;
                last = authority;
                assertTrue(authority.current(OWNER, SESSION));
                return JourneyAccess.bind(authority, OWNER, SESSION);
            });

    private void refresh() { owner.refresh(); ui.remove().run(); }
    private boolean goals() { return JourneyAccess.habits(OWNER, SESSION, elapsed); }
    private boolean workflows() { return JourneyAccess.workflows(OWNER, SESSION, elapsed); }

    @After public void close() { owner.sessionChanged(); JourneyAccess.revoke(); }

    @Test public void bothFlagsAndViewerNeedSeparatePositiveRuntimeChecks() {
        linked = false;
        owner.refresh();
        assertEquals(0, requests);
        assertFalse(goals());
        linked = true;
        viewer = false;
        refresh();
        assertTrue(goals());
        assertTrue(workflows());
        assertFalse(last.localFilesAvailable());
        assertFalse(JourneyAccess.habits(SESSION, OWNER, elapsed));
        viewer = true;
        refresh();
        assertTrue(last.localFilesAvailable());
        response = settings("{\"habitGoals\":true,\"workflows\":\"true\"}");
        refresh();
        assertTrue(goals());
        assertFalse(workflows());
        assertFalse(last.localFilesAvailable());
    }

    @Test public void invalidFlagsMissingRowsCrossOwnerAndServerDenialRetireThePreviousGrant() {
        for (String malformed : new String[] {settings("{}"), settings("{\"workflows\":1}"),
                response.replace(OWNER, SESSION), "[]", "[{},{}]", "null", "malformed"}) {
            response = settings("{\"workflows\":true}");
            refresh();
            assertTrue(workflows());
            response = malformed;
            refresh();
            assertFalse(goals());
            assertFalse(workflows());
        }
        response = settings("{\"habitGoals\":true}");
        refresh();
        status = 403;
        refresh();
        assertFalse(goals());
    }

    @Test public void sessionRotationAndLateRepliesCannotRestoreAccess() {
        owner.refresh();
        owner.refresh();
        assertEquals(1, requests);
        owner.sessionChanged();
        ui.remove().run();
        assertEquals(0, binds);
        owner.refresh();
        version += 2;
        ui.remove().run();
        assertFalse(goals());
        refresh();
        assertTrue(goals());
        version++;
        assertFalse(workflows());
        owner.refresh();
        assertEquals(3, requests);
    }

    @Test public void currentConfirmationIsBoundedByElapsedAndAccountExpiry() {
        refresh();
        long deadline = last.expiresAtElapsed();
        elapsed += 30_000;
        refresh();
        assertEquals(1, binds);
        assertEquals(deadline, last.expiresAtElapsed());
        elapsed += CanaryJourneyOwner.CONFIRM_MS;
        assertFalse(goals());
        owner.refresh();
        elapsed += CanaryJourneyOwner.CONFIRM_MS;
        ui.remove().run();
        assertFalse(goals());
        refresh();
        assertTrue(goals());
        wall = NOW + 3_570_000;
        assertFalse(workflows());
    }

    @Test public void eachSharedPlacementRequiresItsOwnCurrentFlags() {
        response = settings("{\"habitGoals\":true,\"customViews\":true}");
        refresh();
        assertTrue(JourneyAccess.sharing(OWNER, SESSION, elapsed, "today"));
        assertFalse(JourneyAccess.sharing(OWNER, SESSION, elapsed, "tutor"));
        response = settings("{\"habitGoals\":true,\"customViews\":true,\"tutorWidgets\":true}");
        refresh();
        assertTrue(JourneyAccess.sharing(OWNER, SESSION, elapsed, "tutor"));
        assertFalse(JourneyAccess.sharing(OWNER, SESSION, elapsed, "notification"));
        response = settings("{\"habitGoals\":true,\"tutorWidgets\":true}");
        refresh();
        assertFalse(JourneyAccess.sharing(OWNER, SESSION, elapsed, "tutor"));
        assertFalse(JourneyAccess.sharing(OWNER, SESSION, elapsed, "today"));
        owner.sessionChanged();
        assertFalse(JourneyAccess.sharing(OWNER, SESSION, elapsed, "today"));
    }
}
