package io.github.mymayankyadav.lemma.browser.session;

import android.content.SharedPreferences;
import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement;
import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.Scope;
import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.TargetKind;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.RulesSnapshot;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Action;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Real Android rule serialization, two independent stores, and real A9 signatures. */
public final class RuleStoreConcurrencyTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final RuleStore.Key X = key("https://first.fixture.invalid");
    private static final RuleStore.Key Y = key("https://second.fixture.invalid");

    public static void main(String[] args) throws Exception {
        unrelatedWritesPreserveTightenings();
        staleWriterCannotEraseConsumedReceipts();
        staleProofUsesTheLatestPersistedPrior();
        delayedSnapshotCannotUndoAnObservedBlock(true);
        delayedSnapshotCannotUndoAnObservedBlock(false);
        osL28EffectiveBlocksSurviveOnAFreshPhone();
        osL28NullDefaultsDoNotPreventLoading();
        osL28InheritedBlocksDoNotBecomeSiteEdits();
        osL28ExactProofStillPersists();
        System.out.println("A8_RULE_STORE_CONCURRENCY_PASS");
    }

    private static void osL28EffectiveBlocksSurviveOnAFreshPhone() throws Exception {
        var fixture = new Fixture(ignored -> Decision.ALLOW);
        var store = fixture.open();
        var choices = new JSONArray()
                .put(new JSONObject().put("action", "read").put("decision", "blocked").put("unsigned", false))
                .put(new JSONObject().put("action", "navigate").put("decision", "blocked").put("unsigned", false))
                .put(new JSONObject().put("action", "secret.fill.code").put("decision", "passkey").put("unsigned", false));
        var target = new JSONObject().put("kind", "site").put("target", X.target()).put("permanent", choices);
        var policy = new JSONObject().put("revision", "d".repeat(64))
                .put("defaultsRevision", fixture.enrollment.defaultsRevision())
                .put("targets", new JSONArray().put(target));
        var snapshot = BrowserRuleSnapshot.load(() -> new RulesSnapshot(policy, new JSONArray()), null,
                fixture.enrollment.defaultsRevision(), store);
        check(snapshot.scoped(X.target(), Action.READ, false) == Decision.BLOCKED,
                "OS-L28's effective read Block disappeared on a fresh phone");
        check(snapshot.scoped(X.target(), Action.NAVIGATE, false) == Decision.BLOCKED,
                "OS-L28's effective navigate Block disappeared on a fresh phone");
        // A separate, explicit owner edit must survive a later effective Allow.
        store.importEdits(List.of(block(X)));
        choices.getJSONObject(0).put("decision", "allow");
        var unsignedRelaxation = BrowserRuleSnapshot.load(() -> new RulesSnapshot(policy, new JSONArray()), null,
                fixture.enrollment.defaultsRevision(), store);
        check(unsignedRelaxation.scoped(X.target(), Action.READ, false) == Decision.BLOCKED,
                "An effective decision without an exact scoped proof relaxed a saved Block");
    }

    private static void osL28NullDefaultsDoNotPreventLoading() throws Exception {
        var fixture = new Fixture(ignored -> Decision.ALLOW);
        var choices = new JSONArray();
        for (var action : Action.values()) {
            choices.put(new JSONObject().put("action", action.wireName()).put("decision", JSONObject.NULL));
        }
        choices.put(new JSONObject().put("action", "secret.fill.password").put("decision", "passkey"));
        var target = new JSONObject().put("kind", "site").put("target", X.target())
                .put("permanent", choices).put("session", new JSONArray());
        var policy = new JSONObject().put("revision", "d".repeat(64))
                .put("defaultsRevision", fixture.enrollment.defaultsRevision())
                .put("targets", new JSONArray().put(target));
        var snapshot = BrowserRuleSnapshot.load(() -> new RulesSnapshot(policy, new JSONArray()), null,
                fixture.enrollment.defaultsRevision(), fixture.open());
        check(snapshot.scoped(X.target(), Action.READ, false) == null,
                "A null legacy choice should leave the built-in rule in charge");
        check(fixture.preferences.getAll().isEmpty(), "Null defaults wrote permanent site rules");
    }

    private static void osL28InheritedBlocksDoNotBecomeSiteEdits() throws Exception {
        var fixture = new Fixture(ignored -> Decision.ALLOW);
        String groupId = "12345678-1234-1234-1234-123456789abc";
        var choices = new JSONArray().put(new JSONObject().put("action", "read").put("decision", "blocked"));
        var targets = new JSONArray()
                .put(new JSONObject().put("kind", "group").put("target", "_" + groupId).put("permanent", choices))
                .put(new JSONObject().put("kind", "site").put("target", X.target()).put("permanent", choices));
        var policy = new JSONObject().put("revision", "d".repeat(64))
                .put("defaultsRevision", fixture.enrollment.defaultsRevision()).put("targets", targets);
        var groups = new JSONArray().put(new JSONObject().put("id", groupId)
                .put("sites", new JSONArray().put(X.target())));
        var snapshot = BrowserRuleSnapshot.load(() -> new RulesSnapshot(policy, groups), null,
                fixture.enrollment.defaultsRevision(), fixture.open());
        check(snapshot.scoped(X.target(), Action.READ, false) == Decision.BLOCKED,
                "An inherited restriction must constrain the current snapshot");
        check(fixture.preferences.getAll().isEmpty(), "An inherited restriction became a durable site/group edit");
        // Core's next authenticated snapshot reflects the owner's group change. Reopen
        // the real storage to ensure a synthetic exact-site Block cannot survive it.
        choices.getJSONObject(0).put("decision", "allow");
        policy.put("revision", "e".repeat(64));
        var changed = BrowserRuleSnapshot.load(() -> new RulesSnapshot(policy, groups), null,
                fixture.enrollment.defaultsRevision(), fixture.open());
        check(changed.scoped(X.target(), Action.READ, false) == Decision.ALLOW,
                "Removing the inherited Block still required an unrelated site proof");
        check(fixture.open().decision(X) == Decision.ALLOW, "Inherited policy contaminated durable owner choices");
    }

    private static void osL28ExactProofStillPersists() throws Exception {
        var fixture = new Fixture(ignored -> Decision.BLOCKED);
        var response = snapshot("f".repeat(64), fixture.enrollment.defaultsRevision(),
                fixture.proof(Decision.BLOCKED, Decision.ALLOW, "a".repeat(64)));
        response.policy().getJSONArray("targets").getJSONObject(0).getJSONArray("permanent")
                .getJSONObject(0).remove("scopedDecision");
        BrowserRuleSnapshot.load(() -> response, null, fixture.enrollment.defaultsRevision(), fixture.open());
        check(fixture.open().decision(X) == Decision.ALLOW,
                "An exact verified policy edit was discarded with the transient effective choices");
    }

    private static void unrelatedWritesPreserveTightenings() throws Exception {
        var fixture = new Fixture(ignored -> Decision.ALLOW);
        var first = fixture.open();
        var second = fixture.open();
        first.importEdits(List.of(block(X)));
        second.importEdits(List.of(block(Y)));
        var restored = fixture.open();
        check(restored.decision(X) == Decision.BLOCKED && restored.decision(Y) == Decision.BLOCKED,
                "an unrelated write through a stale store erased a saved tightening");
        check(first.decision(Y) == Decision.BLOCKED && second.decision(X) == Decision.BLOCKED,
                "an existing store kept serving a stale permissive permanent decision");
    }

    private static void staleWriterCannotEraseConsumedReceipts() throws Exception {
        var fixture = new Fixture(key -> key.equals(X) ? Decision.BLOCKED : Decision.ALLOW);
        var first = fixture.open();
        var stale = fixture.open();
        var approved = fixture.proof(Decision.BLOCKED, Decision.ALLOW, "a".repeat(64));
        first.importEdits(List.of(approved));
        check(first.decision(X) == Decision.ALLOW, "fixture signature did not authorize the original change");
        first.importEdits(List.of(block(X)));
        stale.importEdits(List.of(block(Y)));
        var restored = fixture.open();
        restored.importEdits(List.of(approved));
        check(restored.decision(X) == Decision.BLOCKED && restored.decision(Y) == Decision.BLOCKED,
                "a stale replacement discarded the consumed signature receipt");
        check(fixture.refusals.stream().anyMatch(row -> row.reason() == RuleStore.Refusal.STALE_REVISION),
                "the old signed revision was not rejected as consumed");
    }

    private static void staleProofUsesTheLatestPersistedPrior() throws Exception {
        var fixture = new Fixture(ignored -> Decision.BLOCKED);
        var first = fixture.open();
        first.importEdits(List.of(fixture.proof(Decision.BLOCKED, Decision.ASK_EVERY_TIME, "a".repeat(64))));
        var stale = fixture.open();
        var oldApproval = fixture.proof(Decision.ASK_EVERY_TIME, Decision.ALLOW, "b".repeat(64));
        first.importEdits(List.of(block(X)));
        stale.importEdits(List.of(oldApproval));
        check(fixture.open().decision(X) == Decision.BLOCKED,
                "a proof for an obsolete prior decision undid another store's tightening");
        check(fixture.refusals.stream().anyMatch(row -> row.reason() == RuleStore.Refusal.INVALID_PROOF),
                "proof verification did not bind the current persisted prior");
    }

    private static void delayedSnapshotCannotUndoAnObservedBlock(boolean coreUpdate) throws Exception {
        var fixture = new Fixture(ignored -> Decision.BLOCKED);
        var reader = fixture.open();
        var writer = fixture.open();
        writer.importEdits(List.of(block(X)));
        String defaults = fixture.enrollment.defaultsRevision();
        var old = snapshot("f".repeat(64), defaults, fixture.proof(Decision.BLOCKED, Decision.ALLOW, "a".repeat(64)));
        var current = snapshot("0".repeat(64), defaults, block(X));
        var fetching = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var delayed = new CompletableFuture<BrowserRuleSnapshot>();
        new Thread(() -> {
            try {
                delayed.complete(BrowserRuleSnapshot.load(() -> {
                    fetching.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("Timed out waiting for the later update");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                    return old;
                }, null, defaults, reader));
            } catch (Exception | AssertionError failed) {
                delayed.completeExceptionally(failed);
            }
        }, "delayed-rule-snapshot").start();

        check(fetching.await(5, TimeUnit.SECONDS), "The old Core snapshot read did not start");
        try {
            if (coreUpdate) {
                var newer = BrowserRuleSnapshot.load(() -> current, null, defaults, writer);
                check(newer.scoped(X.target(), Action.READ, false) == Decision.BLOCKED,
                        "The newer Core snapshot did not retain the block");
            } else {
                writer.importEdits(List.of(block(X)));
            }
        } finally {
            release.countDown();
        }

        try {
            delayed.get(5, TimeUnit.SECONDS);
            throw new AssertionError("A delayed signed Allow was accepted after a newer Block observation");
        } catch (ExecutionException refused) {
            check(refused.getCause() instanceof IOException stale
                    && "Browser policy changed during the rules fetch".equals(stale.getMessage()),
                    "The delayed fetch failed for an unrelated reason");
        }
        check(reader.decision(X) == Decision.BLOCKED && fixture.open().decision(X) == Decision.BLOCKED,
                "The stale snapshot changed the live or reopened rule");
        var retry = BrowserRuleSnapshot.load(() -> current, null, defaults, reader);
        check(retry.scoped(X.target(), Action.READ, false) == Decision.BLOCKED,
                "Retrying with a fresh observation did not preserve the effective block");
    }

    private static RulesSnapshot snapshot(String revision, String defaults, RuleStore.Edit edit) throws JSONException {
        var choice = new JSONObject().put("action", edit.key().action().wireName())
                .put("decision", edit.decision().wireName()).put("scopedDecision", edit.decision().wireName())
                .put("unsigned", edit.statement() == null);
        if (edit.statement() != null) {
            var proof = new JSONObject().put("statement", new String(edit.statement(), StandardCharsets.US_ASCII))
                    .put("signatureBase64", edit.signature());
            choice.put("policyEdit", proof).put("acceptedAt", edit.acceptedAt().toString());
        }
        var site = new JSONObject().put("kind", "site").put("target", edit.key().target())
                .put("permanent", new JSONArray().put(choice));
        var policy = new JSONObject().put("revision", revision).put("defaultsRevision", defaults)
                .put("targets", new JSONArray().put(site));
        return new RulesSnapshot(policy, new JSONArray());
    }

    private static RuleStore.Key key(String origin) {
        return new RuleStore.Key(TargetKind.SITE, origin, Action.READ, null);
    }

    private static RuleStore.Edit block(RuleStore.Key key) {
        return new RuleStore.Edit(key, Decision.BLOCKED, null, null, null);
    }

    private static final class Fixture {
        final Preferences preferences = new Preferences();
        final ArrayList<RuleStore.Rejected> refusals = new ArrayList<>();
        final Function<RuleStore.Key, Decision> baseline;
        final KeyPair key;
        final RuleStore.Enrollment enrollment;

        Fixture(Function<RuleStore.Key, Decision> baseline) throws Exception {
            this.baseline = baseline;
            var generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            key = generator.generateKeyPair();
            byte[] spki = key.getPublic().getEncoded();
            String id = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(spki));
            enrollment = new RuleStore.Enrollment("fixture-owner", "fixture-phone", id, "c".repeat(64), spki);
        }

        RuleStore open() {
            return new RuleStore(enrollment, new AndroidRuleStore(preferences), Clock.fixed(NOW, ZoneOffset.UTC),
                    baseline, refusals::add);
        }

        RuleStore.Edit proof(Decision from, Decision to, String revision) throws Exception {
            var statement = new PolicyEditStatement(enrollment.keyId(), enrollment.ownerId(), enrollment.phoneId(),
                    revision, enrollment.defaultsRevision(), X.kind(), X.target(), X.action(), Scope.PERMANENT,
                    from, to, NOW.getEpochSecond(), NOW.plusSeconds(60).getEpochSecond());
            byte[] bytes = statement.signingBytes();
            var signer = Signature.getInstance("SHA256withECDSA");
            signer.initSign(key.getPrivate());
            signer.update(bytes);
            return new RuleStore.Edit(X, to, revision, bytes, Base64.getEncoder().encodeToString(signer.sign()), NOW);
        }
    }

    /** Only the Android persistence primitive is replaced; production load/encode/commit code runs unchanged. */
    private static final class Preferences implements SharedPreferences {
        private final Map<String, Object> values = new HashMap<>();
        public synchronized Map<String, ?> getAll() { return new HashMap<>(values); }
        public synchronized String getString(String key, String fallback) { return (String) values.getOrDefault(key, fallback); }
        @SuppressWarnings("unchecked")
        public synchronized Set<String> getStringSet(String key, Set<String> fallback) {
            return (Set<String>) values.getOrDefault(key, fallback);
        }
        public synchronized int getInt(String key, int fallback) { return (Integer) values.getOrDefault(key, fallback); }
        public synchronized long getLong(String key, long fallback) { return (Long) values.getOrDefault(key, fallback); }
        public synchronized float getFloat(String key, float fallback) { return (Float) values.getOrDefault(key, fallback); }
        public synchronized boolean getBoolean(String key, boolean fallback) { return (Boolean) values.getOrDefault(key, fallback); }
        public synchronized boolean contains(String key) { return values.containsKey(key); }
        public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {}
        public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {}
        public Editor edit() {
            return new Editor() {
                final Map<String, Object> changes = new HashMap<>();
                final Set<String> removed = new HashSet<>();
                boolean clear;
                private Editor put(String key, Object value) { changes.put(key, value); return this; }
                public Editor putString(String key, String value) { return put(key, value); }
                public Editor putStringSet(String key, Set<String> value) { return put(key, value); }
                public Editor putInt(String key, int value) { return put(key, value); }
                public Editor putLong(String key, long value) { return put(key, value); }
                public Editor putFloat(String key, float value) { return put(key, value); }
                public Editor putBoolean(String key, boolean value) { return put(key, value); }
                public Editor remove(String key) { removed.add(key); return this; }
                public Editor clear() { clear = true; return this; }
                public boolean commit() {
                    synchronized (Preferences.this) {
                        if (clear) values.clear();
                        removed.forEach(values::remove);
                        values.putAll(changes);
                    }
                    return true;
                }
                public void apply() { commit(); }
            };
        }
    }

    private static void check(boolean passed, String message) {
        if (!passed) throw new AssertionError(message);
    }
}
