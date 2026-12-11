package io.github.mymayankyadav.lemma.browser.session;

import static org.junit.Assert.*;

import io.github.mymayankyadav.lemma.browser.features.BrowserProvenancePolicy;
import io.github.mymayankyadav.lemma.browser.siteaccess.ProvenanceGrantFixture;
import io.github.mymayankyadav.lemma.browser.siteaccess.SignedSiteGrant;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.RulesSnapshot;
import io.github.mymayankyadav.lemma.gateway.SiteAccessLease;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import kotlin.jvm.functions.Function0;
import kotlin.jvm.functions.Function1;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class ProvenancePolicyTest {
    private static final String SOURCE = "https://signed-publisher.example", DRIVE = "https://drive.example";
    private static final String LENS = "https://lens.google.com";
    private static final String GROUP = UUID.randomUUID().toString();
    private static final String REVISION = "b".repeat(64);
    @Rule public TemporaryFolder folder = new TemporaryFolder();
    private final AtomicReference<SiteAccessLease.Snapshot> lease = new AtomicReference<>();
    private final Clock clock = Clock.fixed(Instant.ofEpochSecond(ProvenanceGrantFixture.NOW), ZoneOffset.UTC);
    private ProvenanceGrantFixture grants;
    private BrowserProvenancePolicy policy;
    private RuleStore localRules;
    private String defaults, pendingGrant;
    private SignedSiteGrant permanent, drive;
    private long epoch;
    private int imports;

    @Before public void bind() throws Exception {
        grants = new ProvenanceGrantFixture(folder.newFolder().toPath());
        // The app unit-test variant sees the Kit at runtime through browser-host's implementation dependency.
        var defaultsType = Class.forName("org.lemma.browser.rules.RuleDefaults");
        var bundled = defaultsType.getField("Companion").get(null);
        var ruleDefaults = bundled.getClass().getMethod("bundled").invoke(bundled);
        defaults = (String) defaultsType.getMethod("getRevision").invoke(ruleDefaults);
        var authority = Class.forName("org.lemma.browser.rules.PhoneAuthority");
        var keys = authority.getField("Companion").get(null);
        var pinned = keys.getClass().getMethod("fromPinnedKey", String.class, String.class, String.class, byte[].class)
                .invoke(keys, grants.owner, grants.phone, grants.pin.rulesKeyId(), grants.pin.rulesSpki());
        pinned = authority.getMethod("withPinnedPasskey", String.class, byte[].class)
                .invoke(pinned, grants.pin.approvalKeyId(), grants.pin.approvalSpki());
        var engineType = Class.forName("org.lemma.browser.rules.RuleEngine");
        var engine = engineType.getConstructor(defaultsType, authority, Clock.class, boolean.class)
                .newInstance(ruleDefaults, pinned, clock, false);
        localRules = new RuleStore(new RuleStore.Enrollment(grants.owner, grants.phone, grants.pin.rulesKeyId(),
                defaults, grants.pin.rulesSpki()), new RuleStore.PermanentRules() {
                    Map<RuleStore.Key, RuleStore.Row> saved = new HashMap<>();
                    public Map<RuleStore.Key, RuleStore.Row> load(RuleStore.Enrollment unused) { return new HashMap<>(saved); }
                    public void replace(RuleStore.Enrollment unused, Map<RuleStore.Key, RuleStore.Row> rows) { saved = new HashMap<>(rows); }
                }, clock, key -> Decision.ALLOW, unused -> {});
        permanent = grants.grant(SOURCE, defaults, false);
        drive = grants.grant(DRIVE, defaults, true);
        Function1<RulesSnapshot, BrowserProvenancePolicy.Local> local = this::project;
        policy = BrowserProvenancePolicy.class.getConstructor(SiteAccessLease.class, grants.pin.getClass(),
                engineType, Function1.class).newInstance((SiteAccessLease) lease::get, grants.pin, engine, local);
    }

    private BrowserProvenancePolicy.Local project(RulesSnapshot response) {
        imports++;
        var rulesGeneration = localRules.observe();
        long grantGeneration = grants.store.generation();
        try {
            var rules = BrowserRuleSnapshot.personalPolicy(response, defaults, localRules.detached());
            // Deliberately supply a Drive-window snapshot here. The provenance projection still must filter it.
            var signed = grants.store.snapshot(ProvenanceGrantFixture.DRIVE, defaults, ProvenanceGrantFixture.NOW);
            return new BrowserProvenancePolicy.Local(rules, signed,
                    () -> grants.store.generation() == grantGeneration && localRules.stillObserved(rulesGeneration),
                    (origin, ids) -> pendingGrant != null && ids.contains(pendingGrant));
        } catch (Exception failure) { throw new AssertionError(failure); }
    }

    @Test public void signedPermanentGrantRequiresBothStoresAndLiveLease() throws Exception {
        policy.refresh();
        assertNull(policy.begin(() -> true));
        install(new JSONArray(), new JSONArray(), new JSONArray().put(mirror(permanent)).put(mirror(drive)));
        var run = policy.begin(() -> true);
        assertTrue(permits(run, SOURCE, false));
        assertFalse(permits(run, DRIVE, false));
        var visible = new AtomicBoolean(true);
        var privateOrStopped = policy.begin(visible::get);
        visible.set(false);
        assertFalse(permits(privateOrStopped, SOURCE, false));
        assertNull(policy.begin(visible::get));
        policy.refresh();
        assertEquals("same epoch and generation reimported", 1, imports);
        pendingGrant = permanent.statement().grantId();
        assertFalse(permits(run, SOURCE, false));
        pendingGrant = null;
        lease.set(null);
        assertFalse(permits(run, SOURCE, false));
        assertNull(policy.begin(() -> true));

        install(new JSONArray(), new JSONArray(), new JSONArray());
        assertFalse(permits(policy.begin(() -> true), SOURCE, false));
        install(new JSONArray(), new JSONArray(), new JSONArray().put(mirror(permanent).put("rules_signature", "mismatch")));
        assertFalse(permits(policy.begin(() -> true), SOURCE, false));
        // An active-only RPC result containing a revoked row is malformed and cannot retain the prior release.
        publish(new JSONArray(), new JSONArray(), new JSONArray().put(mirror(permanent).put("revoked_at", "2026-12-11T00:00:00Z")));
        assertThrows(RuntimeException.class, policy::refresh);
        assertNull(policy.begin(() -> true));
    }

    @Test public void siteAndGroupReadBlocksApplyOverASignedGrant() throws Exception {
        install(new JSONArray().put(target("site", SOURCE, "read")), new JSONArray(), new JSONArray().put(mirror(permanent)));
        assertFalse(permits(policy.begin(() -> true), SOURCE, false));
        var group = new JSONObject().put("id", GROUP).put("sites", new JSONArray().put(SOURCE));
        var groupRule = target("group", "_" + GROUP, "read");
        groupRule.getJSONArray("permanent").getJSONObject(0).put("scopedDecision", JSONObject.NULL);
        install(new JSONArray().put(groupRule), new JSONArray().put(group),
                new JSONArray().put(mirror(permanent)));
        assertFalse(permits(policy.begin(() -> true), SOURCE, false));
        install(new JSONArray(), new JSONArray(), new JSONArray().put(mirror(permanent)));
        var released = policy.begin(() -> true);
        assertTrue(permits(released, SOURCE, false));
        localRules.blockSite(SOURCE);
        assertFalse(permits(released, SOURCE, false));
        policy.refresh();
        assertFalse(permits(policy.begin(() -> true), SOURCE, false));
    }

    @Test public void aLeaseForAnotherOwnerOrPhoneRefusesAtRelease() throws Exception {
        install(new JSONArray(), new JSONArray(), new JSONArray().put(mirror(permanent)));
        var run = policy.begin(() -> true);
        assertTrue(permits(run, SOURCE, false));
        var original = lease.get();
        for (boolean switchOwner : new boolean[] {true, false}) {
            lease.set(new SiteAccessLease.Snapshot(switchOwner ? UUID.randomUUID() : original.owner(),
                    switchOwner ? original.phone() : UUID.randomUUID(), original.epoch(), original.revision(),
                    original.fetchedElapsedMs(), original.policyJson(), original.groupsJson(), original.grantsJson()));
            assertFalse(permits(run, SOURCE, false));
            policy.refresh();
            assertNull(policy.begin(() -> true));
        }
    }

    @Test public void localGrantRevocationInvalidatesPreparedRunBeforeAnotherRefresh() throws Exception {
        install(new JSONArray(), new JSONArray(), new JSONArray().put(mirror(permanent)));
        var run = policy.begin(() -> true);
        assertTrue(permits(run, SOURCE, false));
        assertTrue(grants.store.revoke(permanent.statement().grantId()));
        assertFalse(permits(run, SOURCE, false));
        assertNull(policy.begin(() -> true));
        policy.refresh();
        assertFalse(permits(policy.begin(() -> true), SOURCE, false));
    }

    @Test public void heldLensUploadLosesItsOneUseVoteAcrossEpochChange() throws Exception {
        install(new JSONArray(), new JSONArray(), new JSONArray());
        Object live = kitPolicy(policy.begin(() -> true));
        var lensRule = Arrays.stream(live.getClass().getMethods())
                .filter(m -> m.getName().startsWith("permitsLensUploadAfterTap") && m.getParameterCount() == 0)
                .findFirst().orElseThrow();
        Function0<Boolean> vote = () -> invokeBoolean(lensRule, live);
        var permit = Class.forName("org.lemma.browser.lookups.LensUploadPermit");
        byte[] jpeg = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xd9};
        Object allowed = permit.getConstructor(byte[].class, Function0.class).newInstance(jpeg, vote);
        Object held = permit.getConstructor(byte[].class, Function0.class).newInstance(jpeg, vote);
        for (Object tap : new Object[] {allowed, held}) {
            assertEquals(true, permit.getMethod("prepare").invoke(tap));
            assertArrayEquals(jpeg, (byte[]) permit.getMethod("next", int.class).invoke(tap, 0));
        }
        assertEquals(true, permit.getMethod("release").invoke(allowed));
        assertEquals(false, permit.getMethod("release").invoke(allowed));
        publish(new JSONArray().put(target("site", LENS, "upload")), new JSONArray(), new JSONArray());
        assertEquals(false, permit.getMethod("release").invoke(held));
        policy.refresh();
        assertFalse(invokeBoolean(lensRule, kitPolicy(policy.begin(() -> true))));
    }

    private static Object kitPolicy(BrowserProvenancePolicy.Run run) throws Exception {
        assertNotNull(run);
        return run.getClass().getMethod("getPolicy").invoke(run);
    }

    private static boolean permits(BrowserProvenancePolicy.Run run, String origin, boolean provider) throws Exception {
        var kit = kitPolicy(run);
        // Origin is an inline class; Kotlin mangles the internal method with both ABI and module suffixes.
        Method check = Arrays.stream(kit.getClass().getMethods()).filter(m -> m.getName().startsWith("permits-")
                && Arrays.equals(m.getParameterTypes(), new Class<?>[] {String.class, boolean.class})).findFirst().orElseThrow();
        return invokeBoolean(check, kit, origin, provider);
    }

    private static boolean invokeBoolean(Method method, Object target, Object... args) {
        try { return (boolean) method.invoke(target, args); }
        catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    private JSONObject mirror(SignedSiteGrant proof) throws Exception {
        var grant = proof.statement();
        return new JSONObject().put("grant_id", grant.grantId()).put("user_id", grants.owner).put("phone_id", grants.phone)
                .put("origin", grant.origin()).put("duration", grant.duration())
                .put("session_id", grant.sessionId() == null ? JSONObject.NULL : grant.sessionId())
                .put("revoked_at", JSONObject.NULL).put("rules_key_id", grants.pin.rulesKeyId())
                .put("approval_key_id", grants.pin.approvalKeyId()).put("rules_signature", proof.signatureBase64())
                .put("approval_signature", proof.passkeySignatureBase64())
                .put("signed_statement", new String(grant.signingBytes(), StandardCharsets.US_ASCII));
    }

    private JSONObject target(String kind, String target, String action) throws Exception {
        var choice = new JSONObject().put("action", action).put("decision", "blocked");
        return new JSONObject().put("kind", kind).put("target", target).put("permanent", new JSONArray().put(choice));
    }

    private void publish(JSONArray targets, JSONArray groups, JSONArray mirrors) throws Exception {
        var rules = new JSONObject().put("revision", REVISION).put("defaultsRevision", defaults)
                .put("sessionId", JSONObject.NULL).put("targets", targets);
        lease.set(new SiteAccessLease.Snapshot(UUID.fromString(grants.owner), UUID.fromString(grants.phone),
                ++epoch, REVISION, epoch * 1000, rules.toString(), groups.toString(), mirrors.toString()));
    }

    private void install(JSONArray targets, JSONArray groups, JSONArray mirrors) throws Exception {
        publish(targets, groups, mirrors);
        policy.refresh();
    }
}
