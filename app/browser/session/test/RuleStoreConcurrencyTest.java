package io.github.mymayankyadav.lemma.browser.session;

import android.content.SharedPreferences;
import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement;
import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.Scope;
import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.TargetKind;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Action;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision;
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
import java.util.function.Function;

/** Real Android rule serialization, two independent stores, and real A9 signatures. */
public final class RuleStoreConcurrencyTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final RuleStore.Key X = key("https://first.fixture.invalid");
    private static final RuleStore.Key Y = key("https://second.fixture.invalid");

    public static void main(String[] args) throws Exception {
        unrelatedWritesPreserveTightenings();
        staleWriterCannotEraseConsumedReceipts();
        staleProofUsesTheLatestPersistedPrior();
        System.out.println("A8_RULE_STORE_CONCURRENCY_PASS");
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
