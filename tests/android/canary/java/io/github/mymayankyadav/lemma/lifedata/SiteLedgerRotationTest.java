package io.github.mymayankyadav.lemma.lifedata;

import static io.github.mymayankyadav.lemma.lifedata.SiteLedgerRotationTest.Fixture.*;
import static org.junit.Assert.*;

import io.github.mymayankyadav.lemma.browser.activity.ledger.*;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** OS-L75 replaces the session before removal and sends the original grant and scope. */
public class SiteLedgerRotationTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    static final class Fixture {
        static final String OWNER = "c4887d22-7857-4836-ad32-cd87444e6761";
        static final String OTHER = "0a9d0dff-15a5-4022-b694-435d3d4ec380";
        static final String OLD = "9481ff94-c6bf-49a2-9ac7-9e804e17cdca";
        static final String CURRENT = "30c29257-5844-4e6b-9bc8-0b041c391202";
        static final String ALIAS = "site_7";
        private static final LocalDate DAY = LocalDate.of(2026, 3, 8);
        private static final ZoneId UTC = ZoneId.of("UTC");
        static final long NOW = DAY.atStartOfDay(UTC).toInstant().toEpochMilli();
        static final long EXPIRES = NOW + 60_000L;

        private final Path root;
        private final SecretKey key;
        private final SiteVault vault;
        private SiteClock clock = new SiteClock(NOW, 0, 1);
        private boolean enabled = true;
        final SiteLedger ledger;
        final String grant;

        Fixture(Path root) throws Exception {
            this.root = root;
            KeyGenerator generator = KeyGenerator.getInstance("AES");
            generator.init(256);
            key = generator.generateKey();
            vault = new SiteVault(root, () -> key);
            ledger = new SiteLedger(vault, () -> clock, () -> enabled, () -> true);
            SiteOwner owner = new SiteOwner(OWNER, OLD);
            ledger.session(owner);
            assertTrue(ledger.consent(new Selection(7, "selected.invalid", UTC, false, true, false)));
            WindowState visible = new WindowState(true, true, true, true, true);
            WindowGrant window = ledger.open(visible);
            assertNotNull(window);
            assertTrue(ledger.observe(window, visible, new LocalSignal.Visit(7, 0)));
            ledger.close(window);

            grant = ledger.approve(owner, SiteScope.Companion.parse(scope()), EXPIRES, true, false);
            assertNotNull(grant);
            JSONObject first = read(OWNER, OLD, scope(), grant);
            assertEquals("complete", first.getString("coverage"));
            assertEquals("count", first.getString("unit"));
            assertEquals(1L, first.getLong("value"));
            assertStored();
        }

        JSONObject scope() throws Exception {
            return new JSONObject().put("measure_id", "site.visits").put("unit", "count").put("alias", ALIAS)
                    .put("start_on", DAY.toString()).put("end_on", DAY.plusDays(1).toString()).put("zone", "UTC")
                    .put("window", "day").put("purpose", "goal").put("placement", "goal")
                    .put("binding", "a".repeat(64));
        }

        void rotate() {
            ledger.session(new SiteOwner(OWNER, CURRENT));
        }

        void disable() {
            enabled = false;
            ledger.unavailable();
        }

        JSONObject read(String owner, String session, JSONObject scope, String token) {
            return ledger.read(new SiteOwner(owner, session), SiteScope.Companion.parse(scope), token, false);
        }

        boolean remove(String owner, String session, JSONObject scope, String token, boolean erase) {
            return ledger.remove(new SiteOwner(owner, session), SiteScope.Companion.parse(scope), token, erase);
        }

        void assertStored() throws Exception {
            var sources = ledger.status();
            assertEquals(1, sources.size());
            assertEquals(ALIAS, sources.get(0).getAlias());
            assertEquals(1L, sources.get(0).getToday().getVisits());
            JSONObject row = vault.read();
            assertNotNull(row);
            assertEquals(1, row.getJSONArray("totals").length());
            assertEquals(1L, row.getJSONArray("totals").getJSONObject(0).getLong("visits"));
        }

        void assertErasedAfterReopen() {
            assertTrue(ledger.status().isEmpty());
            SiteVault reopened = new SiteVault(root, () -> key);
            assertFalse(reopened.hasLocalData());
            assertNull(reopened.read());
            SiteLedger fresh = new SiteLedger(reopened, () -> clock, () -> true, () -> true);
            fresh.session(new SiteOwner(OWNER, CURRENT));
            assertTrue(fresh.status().isEmpty());
            assertTrue(fresh.choices().isEmpty());
            assertFalse(reopened.hasLocalData());
        }
    }

    private static void assertDenied(JSONObject response) throws Exception {
        assertEquals(1, response.length());
        assertEquals("denied", response.getString("coverage"));
    }

    @Test public void replacementSessionCanEraseWithoutRestoringReadAccess() throws Exception {
        Fixture f = new Fixture(folder.getRoot().toPath());
        JSONObject original = f.scope();
        f.rotate();
        assertDenied(f.read(OWNER, OLD, original, f.grant));
        assertDenied(f.read(OWNER, CURRENT, original, f.grant));
        assertFalse(f.remove(OTHER, CURRENT, original, f.grant, true));
        assertFalse(f.remove(OWNER, OLD, original, f.grant, true));
        assertFalse(f.remove(OWNER, CURRENT, f.scope().put("binding", "b".repeat(64)), f.grant, true));
        assertFalse(f.remove(OWNER, CURRENT, original, f.grant + "x", true));
        f.assertStored();

        assertTrue("Current owner must be able to erase with the original scope and grant",
                f.remove(OWNER, CURRENT, original, f.grant, true));
        f.assertErasedAfterReopen();
        assertFalse(f.remove(OWNER, CURRENT, original, f.grant, true));
        assertDenied(f.read(OWNER, CURRENT, original, f.grant));
    }

    @Test public void removalSurvivesFeatureLossAndSessionReplacement() throws Exception {
        Fixture f = new Fixture(folder.getRoot().toPath());
        f.disable();
        f.rotate();
        f.assertStored();
        assertTrue(f.remove(OWNER, CURRENT, f.scope(), f.grant, true));
        f.assertErasedAfterReopen();
    }

    @Test public void expiredGrantCannotEraseAfterSessionReplacement() throws Exception {
        Fixture f = new Fixture(folder.getRoot().toPath());
        f.rotate();
        f.clock = new SiteClock(EXPIRES, EXPIRES - NOW, 1);
        assertFalse(f.remove(OWNER, CURRENT, f.scope(), f.grant, true));
        f.assertStored();
    }
}
