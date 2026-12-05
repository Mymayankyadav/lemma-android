package io.github.mymayankyadav.lemma.bridge;

import io.github.mymayankyadav.lemma.bridge.RulesBridge.Change;
import io.github.mymayankyadav.lemma.bridge.RulesBridge.Relaxation;
import io.github.mymayankyadav.lemma.bridge.RulesBridge.Rule;
import io.github.mymayankyadav.lemma.bridge.RulesBridge.Scope;
import io.github.mymayankyadav.lemma.bridge.RulesBridge.SigningContext;
import io.github.mymayankyadav.lemma.bridge.RulesBridge.Snapshot;
import io.github.mymayankyadav.lemma.bridge.RulesBridge.Source;
import io.github.mymayankyadav.lemma.bridge.RulesBridge.Update;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Preset;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision.ALLOW;
import static io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision.ASK_EVERY_TIME;
import static io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision.BLOCKED;
import static io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision.SESSION_ONLY;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public final class RulesBridgeTest {
    private static final String TARGET = "general.fixture.invalid";
    private static final String ORIGIN = "https://general.fixture.invalid";
    private static final String POLICY = "a".repeat(64);
    private static final String DEFAULTS = "b".repeat(64);
    private static final LifeBridge.OwnerSession OWNER = new LifeBridge.OwnerSession("owner", "auth_a");

    private static final class Store implements RulesBridge.Store {
        Snapshot current;
        Snapshot replaceAfterRead;
        int commits;
        List<Update> received = List.of();
        boolean rejectCommit;

        @Override
        public Snapshot snapshot() {
            Snapshot snapshot = current;
            if (replaceAfterRead != null) {
                current = replaceAfterRead;
                replaceAfterRead = null;
            }
            return snapshot;
        }

        @Override
        public boolean applyIfCurrent(Snapshot expected, List<Update> updates) {
            if (rejectCommit || !expected.equals(current)) return false;
            List<Rule> next = new ArrayList<>(current.rules());
            for (Update update : updates) {
                Change change = update.change();
                for (int i = 0; i < next.size(); i++) {
                    Rule row = next.get(i);
                    Change existing = row.current();
                    if (change.target().equals(existing.target()) && change.actionClass().equals(existing.actionClass())
                        && change.scope() == existing.scope()) {
                        next.set(i, new Rule(change, row.source(), update.proof() != null, row.relaxation()));
                    }
                }
            }
            current = new Snapshot(current.ownerId(), current.authSessionId(), current.revision() + 1,
                current.signingContext(), next);
            received = List.copyOf(updates);
            commits++;
            return true;
        }
    }

    private record Prompt(RulesRelaxationStatement statement, BooleanSupplier current, CompletableFuture<String> result) {}

    private static final class Signer implements RulesBridge.Signer {
        List<Prompt> prompts = new ArrayList<>();
        boolean available = true;

        @Override
        public boolean available() {
            return available;
        }

        @Override
        public CompletableFuture<String> sign(RulesRelaxationStatement statement, BooleanSupplier current) {
            CompletableFuture<String> result = new CompletableFuture<>();
            prompts.add(new Prompt(statement, current, result));
            return result;
        }
    }

    private final Store store = new Store();
    private final Signer signer = new Signer();
    private final AtomicLong now = new AtomicLong(1_000);
    private final RulesBridge bridge = new RulesBridge(store, signer, now::get);

    @Test
    public void tighteningUsesTrustedRuleStateAndCommitsWithoutAKeyOrPrompt() throws Exception {
        store.current = new Snapshot("owner", "auth_a", 1, null, List.of(
            rule("read", SESSION_ONLY, Scope.ALL, SESSION_ONLY, ALLOW)));
        signer.available = false;
        List<JSONObject> replies = new ArrayList<>();
        bridge.set(OWNER, request(change("read", "blocked", "all")), replies::add);

        assertSuccess(replies, 1);
        assertTrue(signer.prompts.isEmpty());
        assertEquals(1, store.commits);
        assertNull(store.received.get(0).proof());
        JSONObject view = bridge.get(OWNER).getJSONArray("rules").getJSONObject(0);
        assertEquals("blocked", view.getString("decision"));
        assertEquals("site", view.getString("source"));
        assertEquals(TARGET, view.getString("target"));
        assertEquals("read", view.getString("actionClass"));
        assertFalse(view.getBoolean("signedHere"));
        assertEquals(5, view.length());
        assertFalse(bridge.canSign(OWNER));
    }

    @Test
    public void relaxationSignsTheExactB11StatementWithTheClassDefaultAndSessionExpiry() throws Exception {
        store.current = snapshot(1_180, rule("read", ASK_EVERY_TIME, Scope.SESSION, SESSION_ONLY, ALLOW));
        List<JSONObject> replies = new ArrayList<>();
        assertTrue(bridge.canSign(OWNER));
        bridge.set(OWNER, request(change("read", "allow", "session")), replies::add);
        assertEquals(0, store.commits);
        assertTrue(replies.isEmpty());

        Prompt prompt = signer.prompts.get(0);
        byte[] expected = String.join("\n", "org.lemma.browser.rules/class-relaxation/v1", "key_a", "owner",
            "phone_a", "browser_a", POLICY, DEFAULTS, ORIGIN, "read", "standard", "session-only", "allow",
            "1000", "1180", "").getBytes(StandardCharsets.US_ASCII);
        assertArrayEquals(expected, prompt.statement().signingBytes());
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        var pair = generator.generateKeyPair();
        Signature softwareFixture = Signature.getInstance("SHA256withECDSA");
        softwareFixture.initSign(pair.getPrivate());
        softwareFixture.update(prompt.statement().signingBytes());
        prompt.result().complete(Base64.getEncoder().encodeToString(softwareFixture.sign()));

        assertSuccess(replies, 1);
        assertEquals(1, store.commits);
        var proof = store.received.get(0).proof();
        assertEquals(prompt.statement(), proof.statement());
        softwareFixture.initVerify(pair.getPublic());
        softwareFixture.update(expected);
        assertTrue(softwareFixture.verify(Base64.getDecoder().decode(proof.signatureBase64())));
        JSONObject view = bridge.get(OWNER).getJSONArray("rules").getJSONObject(0);
        assertTrue(view.getBoolean("signedHere"));
        assertFalse(view.has("signatureBase64"));
        assertFalse(view.has("ownerId"));
    }

    @Test
    public void refusalOfAnyPromptLeavesMixedBatchUncommittedAndCancelIgnoresLateResults() throws Exception {
        store.current = snapshot(1_800, rule("read", SESSION_ONLY, Scope.SESSION, SESSION_ONLY, ALLOW),
            rule("navigate", SESSION_ONLY, Scope.SESSION, SESSION_ONLY, ALLOW),
            rule("download", ALLOW, Scope.ALL, BLOCKED, ALLOW));
        JSONObject options = request(change("download", "blocked", "all"), change("read", "allow", "session"),
            change("navigate", "allow", "session"));
        List<JSONObject> replies = new ArrayList<>();
        bridge.set(OWNER, options, replies::add);
        assertEquals(1, signer.prompts.size());
        signer.prompts.get(0).result().complete("first-proof");
        assertEquals(2, signer.prompts.size());
        assertEquals(0, store.commits);
        signer.prompts.get(1).result().complete(null);
        assertFailure(replies.get(0), "authentication_failed");
        assertEquals(0, store.commits);

        bridge.set(OWNER, options, replies::add);
        Prompt pending = signer.prompts.get(2);
        bridge.cancel();
        assertTrue(pending.result().isCancelled());
        assertFalse(pending.result().complete("late-proof"));
        assertFailure(replies.get(1), "state_changed");
        assertEquals(2, replies.size());
        assertEquals(0, store.commits);
    }

    @Test
    public void rejectsFixedActionsUntrustedFieldsAndUnsupportedRelaxationsBeforeOpeningAppLock() throws Exception {
        store.current = snapshot(1_500,
            rule("read", ASK_EVERY_TIME, Scope.SESSION, SESSION_ONLY, ALLOW),
            rule("read", SESSION_ONLY, Scope.ALL, SESSION_ONLY, ALLOW),
            rule("download", BLOCKED, Scope.SESSION, BLOCKED, ASK_EVERY_TIME),
            new Rule(new Change(TARGET, "send", BLOCKED, Scope.SESSION), Source.FIXED, false, null));
        List<JSONObject> replies = new ArrayList<>();
        bridge.set(OWNER, request(change("send", "allow", "session")), replies::add);
        bridge.set(OWNER, request(change("read", "allow", "session").put("ownerId", "other")), replies::add);
        bridge.set(OWNER, request(change("read", "allow", "session"), change("read", "blocked", "session")), replies::add);
        bridge.set(OWNER, request(change("read", "allow", "all")), replies::add);
        bridge.set(OWNER, request(change("read", "session-only", "session")), replies::add);
        bridge.set(OWNER, request(change("download", "allow", "session")), replies::add);
        JSONArray oversized = new JSONArray();
        for (int index = 0; index < 65; index++) {
            oversized.put(change("read", "allow", "session").put("target", "test-" + index + ".invalid"));
        }
        bridge.set(OWNER, new JSONObject(Map.of("changes", oversized)), replies::add);

        for (int index = 0; index < 3; index++) assertFailure(replies.get(index), "invalid_request");
        for (int index = 3; index < 6; index++) assertFailure(replies.get(index), "unsupported");
        assertFailure(replies.get(6), "invalid_request");
        assertTrue(signer.prompts.isEmpty());
        assertEquals(0, store.commits);
    }

    @Test
    public void rejectsAnAccountChangeAndACommitRaceAfterAuthentication() throws Exception {
        Snapshot initial = snapshot(1_500, rule("read", SESSION_ONLY, Scope.SESSION, SESSION_ONLY, ALLOW));
        store.current = initial;
        JSONObject options = request(change("read", "allow", "session"));
        List<JSONObject> replies = new ArrayList<>();
        bridge.set(OWNER, options, replies::add);
        bridge.set(OWNER, options, replies::add);
        assertFailure(replies.get(0), "unavailable");
        store.current = new Snapshot(initial.ownerId(), "auth_b", initial.revision(), initial.signingContext(), initial.rules());
        signer.prompts.get(0).result().complete("proof");
        assertFailure(replies.get(1), "state_changed");
        assertEquals(0, store.commits);

        store.current = initial;
        bridge.set(OWNER, options, replies::add);
        store.rejectCommit = true;
        signer.prompts.get(1).result().complete("proof");
        assertFailure(replies.get(2), "state_changed");
        assertEquals(0, store.commits);
    }

    @Test
    public void expiredEarlierProofAndMissingAppLockAreRefused() throws Exception {
        store.current = snapshot(1_900, rule("read", SESSION_ONLY, Scope.SESSION, SESSION_ONLY, ALLOW),
            rule("navigate", SESSION_ONLY, Scope.SESSION, SESSION_ONLY, ALLOW));
        JSONObject options = request(change("read", "allow", "session"), change("navigate", "allow", "session"));
        List<JSONObject> replies = new ArrayList<>();
        signer.available = false;
        bridge.set(OWNER, options, replies::add);
        assertFailure(replies.get(0), "authentication_failed");
        assertTrue(signer.prompts.isEmpty());
        signer.available = true;
        bridge.set(OWNER, options, replies::add);
        assertEquals(1_300, signer.prompts.get(0).statement().expiresAtEpochSecond());
        now.set(1_001);
        signer.prompts.get(0).result().complete("old-proof");
        now.set(1_300);
        signer.prompts.get(1).result().complete("current-proof");
        assertFailure(replies.get(1), "state_changed");
        assertEquals(0, store.commits);
    }

    @Test
    public void noNativeOwnerSessionMeansNoReadsOrChanges() throws Exception {
        assertFailure(bridge.get(null), "sign_in_required");
        List<JSONObject> replies = new ArrayList<>();
        bridge.set(null, request(change("read", "blocked", "all")), replies::add);
        assertFailure(replies.get(0), "sign_in_required");
        assertEquals(0, store.commits);
    }

    @Test
    public void rulesGetDiscardsRulesWhenTheOwnerChangesDuringTheRead() throws Exception {
        store.current = snapshot(1_500, rule("read", SESSION_ONLY, Scope.SESSION, SESSION_ONLY, ALLOW));
        store.replaceAfterRead = new Snapshot("other-owner", "auth_b", 4, null, List.of());
        assertFailure(bridge.get(OWNER), "state_changed");
    }

    @Test
    public void readAndWriteNeverAdoptTheStoresNewOwnerOrSession() throws Exception {
        Snapshot original = snapshot(1_500, rule("read", SESSION_ONLY, Scope.SESSION, SESSION_ONLY, ALLOW));
        List<Snapshot> replaced = List.of(
            new Snapshot("other-owner", original.authSessionId(), original.revision(),
                original.signingContext(), original.rules()),
            new Snapshot(original.ownerId(), "other-session", original.revision(),
                original.signingContext(), original.rules()));
        for (Snapshot current : replaced) {
            store.current = current;
            List<JSONObject> replies = new ArrayList<>();
            assertFailure(bridge.get(OWNER), "state_changed");
            assertFalse(bridge.canSign(OWNER));
            bridge.set(OWNER, request(change("read", "blocked", "session")), replies::add);
            assertEquals(1, replies.size());
            assertFailure(replies.get(0), "state_changed");
            assertEquals(0, store.commits);
            assertTrue(signer.prompts.isEmpty());
        }
    }

    @Test
    public void stalePolicyCannotOpenAnAppLockForAnEarlierRequest() throws Exception {
        Snapshot original = snapshot(1_500, rule("read", SESSION_ONLY, Scope.SESSION, SESSION_ONLY, ALLOW));
        store.current = original;
        List<JSONObject> replies = new ArrayList<>();
        bridge.set(OWNER, request(change("read", "allow", "session")), replies::add);
        Prompt prompt = signer.prompts.get(0);
        assertTrue(prompt.current().getAsBoolean());
        store.current = new Snapshot(original.ownerId(), original.authSessionId(), original.revision() + 1,
            original.signingContext(), original.rules());
        assertFalse(prompt.current().getAsBoolean());
        prompt.result().complete(null);
        assertEquals(1, replies.size());
        assertFailure(replies.get(0), "state_changed");
        assertEquals(0, store.commits);
    }

    private static Snapshot snapshot(long sessionExpiry, Rule... rules) {
        return new Snapshot("owner", "auth_a", 4,
            new SigningContext("key_a", "phone_a", "browser_a", POLICY, DEFAULTS, Preset.STANDARD, sessionExpiry),
            List.of(rules));
    }

    private static Rule rule(String action, Decision decision, Scope scope, Decision classDefault, Decision ceiling) {
        return new Rule(new Change(TARGET, action, decision, scope), scope == Scope.ALL ? Source.SITE : Source.SESSION,
            false, new Relaxation(ORIGIN, classDefault, ceiling));
    }

    private static JSONObject change(String action, String decision, String scope) {
        return new JSONObject(Map.of("target", TARGET, "actionClass", action, "decision", decision, "scope", scope));
    }

    private static JSONObject request(JSONObject... changes) {
        return new JSONObject(Map.of("changes", new JSONArray(List.of(changes))));
    }

    private static void assertSuccess(List<JSONObject> replies, int applied) throws Exception {
        assertEquals(1, replies.size());
        assertTrue(replies.get(0).getBoolean("ok"));
        assertEquals(applied, replies.get(0).getInt("applied"));
        assertEquals(2, replies.get(0).length());
    }

    private static void assertFailure(JSONObject reply, String error) throws Exception {
        assertFalse(reply.getBoolean("ok"));
        assertEquals(error, reply.getString("error"));
        assertEquals(2, reply.length());
    }
}
