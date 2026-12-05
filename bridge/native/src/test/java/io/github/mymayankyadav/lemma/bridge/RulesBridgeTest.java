package io.github.mymayankyadav.lemma.bridge;

import io.github.mymayankyadav.lemma.bridge.RulesBridge.Change;
import io.github.mymayankyadav.lemma.bridge.RulesBridge.BrowserSession;
import io.github.mymayankyadav.lemma.bridge.RulesBridge.PolicyTarget;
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
import java.security.KeyPair;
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
        String revisionOverride;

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
        public String nextPolicyRevision(Snapshot expected, List<Change> changes) {
            if (!expected.equals(current)) return null;
            return revisionOverride == null ? String.format(java.util.Locale.ROOT, "%064x", expected.revision() + 1)
                : revisionOverride;
        }

        @Override
        public boolean applyIfCurrent(Snapshot expected, String nextPolicyRevision, List<Update> updates) {
            if (rejectCommit || !expected.equals(current)) return false;
            List<Rule> next = new ArrayList<>(current.rules());
            for (Update update : updates) {
                Change change = update.change();
                for (int i = 0; i < next.size(); i++) {
                    Rule row = next.get(i);
                    Change existing = row.current();
                    if (change.target().equals(existing.target()) && change.actionClass().equals(existing.actionClass())
                        && change.scope() == existing.scope()) {
                        next.set(i, new Rule(change, row.source(), update.policyEdit() != null, row.target(), row.relaxation()));
                    }
                }
            }
            long revision = current.revision() + 1;
            SigningContext context = current.signingContext();
            if (context != null) {
                context = new SigningContext(context.keyId(), context.phoneId(), nextPolicyRevision,
                    context.defaultsRevision(), context.browserSession());
            }
            current = new Snapshot(current.ownerId(), current.authSessionId(), revision, context, next);
            received = List.copyOf(updates);
            commits++;
            return true;
        }
    }

    private record Prompt(byte[] bytes, long expires, boolean policyEdit, BooleanSupplier current,
        CompletableFuture<String> result) {}

    private static final class Signer implements RulesBridge.Signer {
        List<Prompt> prompts = new ArrayList<>();
        boolean available = true;

        @Override
        public boolean available() {
            return available;
        }

        @Override
        public CompletableFuture<String> sign(RulesRelaxationStatement statement, BooleanSupplier current) {
            return prompt(statement.signingBytes(), statement.expiresAtEpochSecond(), false, current);
        }

        @Override
        public CompletableFuture<String> signPolicyEdit(PolicyEditStatement statement, BooleanSupplier current) {
            return prompt(statement.signingBytes(), statement.expiresAtEpochSecond(), true, current);
        }

        private CompletableFuture<String> prompt(byte[] bytes, long expires, boolean policyEdit, BooleanSupplier current) {
            CompletableFuture<String> result = new CompletableFuture<>();
            prompts.add(new Prompt(bytes, expires, policyEdit, current, result));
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
        assertNull(store.received.get(0).policyEdit());
        assertNull(store.received.get(0).sessionException());
        JSONObject edit = replies.get(0).getJSONArray("changes").getJSONObject(0);
        assertEquals("blocked", edit.getString("decision"));
        assertFalse(edit.has("policyEdit"));
        assertFalse(edit.has("sessionException"));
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

        Prompt policy = signer.prompts.get(0);
        byte[] expectedPolicy = String.join("\n", "org.lemma.browser.rules/policy-edit/v1", "key_a", "owner",
            "phone_a", POLICY, DEFAULTS, "site", ORIGIN, "read", "session", "ask-every-time", "allow",
            "1000", "1180", "").getBytes(StandardCharsets.US_ASCII);
        assertTrue(policy.policyEdit());
        assertArrayEquals(expectedPolicy, policy.bytes());
        String nextPolicyRevision = "0".repeat(63) + "5";
        byte[] expectedSession = String.join("\n", "org.lemma.browser.rules/class-relaxation/v1", "key_a", "owner",
            "phone_a", "browser_a", nextPolicyRevision, DEFAULTS, ORIGIN, "read", "standard", "session-only", "allow",
            "1000", "1180", "").getBytes(StandardCharsets.US_ASCII);
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        var pair = generator.generateKeyPair();
        String policySignature = signature(pair, policy.bytes());
        policy.result().complete(policySignature);
        assertEquals(0, store.commits);
        Prompt session = signer.prompts.get(1);
        assertFalse(session.policyEdit());
        assertArrayEquals(expectedSession, session.bytes());
        String sessionSignature = signature(pair, session.bytes());
        session.result().complete(sessionSignature);

        assertSuccess(replies, 1);
        assertEquals(1, store.commits);
        Update update = store.received.get(0);
        assertArrayEquals(expectedPolicy, update.policyEdit().statement().signingBytes());
        assertArrayEquals(expectedSession, update.sessionException().statement().signingBytes());
        assertEquals(POLICY, update.policyEdit().statement().policyRevision());
        assertEquals(nextPolicyRevision, store.current.signingContext().policyRevision());
        assertEquals(store.current.signingContext().policyRevision(), update.sessionException().statement().policyRevision());
        JSONObject edit = replies.get(0).getJSONArray("changes").getJSONObject(0);
        assertWireProof(edit.getJSONObject("policyEdit"), expectedPolicy, policySignature);
        assertWireProof(edit.getJSONObject("sessionException"), expectedSession, sessionSignature);
        Signature softwareFixture = Signature.getInstance("SHA256withECDSA");
        softwareFixture.initVerify(pair.getPublic());
        softwareFixture.update(expectedPolicy);
        assertTrue(softwareFixture.verify(Base64.getDecoder().decode(update.policyEdit().signatureBase64())));
        softwareFixture.initVerify(pair.getPublic());
        softwareFixture.update(expectedSession);
        assertTrue(softwareFixture.verify(Base64.getDecoder().decode(update.sessionException().signatureBase64())));
        JSONObject view = bridge.get(OWNER).getJSONArray("rules").getJSONObject(0);
        assertTrue(view.getBoolean("signedHere"));
        assertFalse(view.has("signatureBase64"));
        assertFalse(view.has("ownerId"));
    }

    @Test
    public void restoringASiteRuleToItsClassDefaultSignsForPermanentAndSessionScopes() throws Exception {
        for (Scope scope : Scope.values()) {
            Rule row = rule("read", BLOCKED, scope, SESSION_ONLY, ALLOW);
            store.current = scope == Scope.ALL
                ? new Snapshot("owner", "auth_a", 1, new SigningContext("key_a", "phone_a", POLICY, DEFAULTS, null), List.of(row))
                : snapshot(1_500, row);
            assertTrue(bridge.canSign(OWNER));
            int promptsBefore = signer.prompts.size();
            List<JSONObject> replies = new ArrayList<>();
            String editorScope = scope == Scope.ALL ? "all" : "session";
            bridge.set(OWNER, request(change("read", "session-only", editorScope)), replies::add);
            assertEquals(promptsBefore + 1, signer.prompts.size());
            Prompt prompt = signer.prompts.get(promptsBefore);
            assertTrue(prompt.policyEdit());
            prompt.result().complete("policy-proof");
            assertSuccess(replies, 1);
            var update = store.received.get(0);
            assertEquals(BLOCKED, update.policyEdit().statement().from());
            assertEquals(SESSION_ONLY, update.policyEdit().statement().to());
            assertEquals(scope == Scope.ALL ? PolicyEditStatement.Scope.PERMANENT : PolicyEditStatement.Scope.SESSION,
                update.policyEdit().statement().scope());
            assertNull(update.sessionException());
            assertEquals(promptsBefore + 1, signer.prompts.size());
        }
    }

    @Test
    public void looseningAGroupSignsOnlyThePolicyEditInBothScopes() throws Exception {
        String group = "-commerce";
        for (Scope scope : Scope.values()) {
            String editorScope = scope == Scope.ALL ? "all" : "session";
            store.current = snapshot(1_500, new Rule(new Change(group, "navigate", BLOCKED, scope),
                Source.GROUP, false, new PolicyTarget(PolicyEditStatement.TargetKind.GROUP, group), null));
            int promptsBefore = signer.prompts.size();
            List<JSONObject> replies = new ArrayList<>();
            bridge.set(OWNER, request(change("navigate", "allow", editorScope).put("target", group)), replies::add);
            assertEquals(promptsBefore + 1, signer.prompts.size());
            signer.prompts.get(promptsBefore).result().complete("group-proof");
            assertSuccess(replies, 1);
            var update = store.received.get(0);
            assertEquals(PolicyEditStatement.TargetKind.GROUP, update.policyEdit().statement().targetKind());
            assertEquals(group, update.policyEdit().statement().target());
            assertEquals(scope == Scope.ALL ? PolicyEditStatement.Scope.PERMANENT : PolicyEditStatement.Scope.SESSION,
                update.policyEdit().statement().scope());
            assertNull(update.sessionException());
            assertEquals(promptsBefore + 1, signer.prompts.size());
        }
    }

    @Test
    public void aNonAdvancingOrInvalidRevisionCannotOpenTheAppLock() throws Exception {
        store.current = snapshot(1_500, rule("read", SESSION_ONLY, Scope.SESSION, SESSION_ONLY, ALLOW));
        List<JSONObject> replies = new ArrayList<>();
        JSONObject options = request(change("read", "allow", "session"));
        for (String invalid : List.of(POLICY, "invalid")) {
            store.revisionOverride = invalid;
            bridge.set(OWNER, options, replies::add);
        }
        assertEquals(2, replies.size());
        for (JSONObject reply : replies) assertFailure(reply, "unavailable");
        assertTrue(signer.prompts.isEmpty());
        assertEquals(0, store.commits);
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
    public void rejectsFixedActionsAndUntrustedFieldsBeforeOpeningAppLock() throws Exception {
        store.current = snapshot(1_500,
            rule("read", ASK_EVERY_TIME, Scope.SESSION, SESSION_ONLY, ALLOW),
            rule("read", SESSION_ONLY, Scope.ALL, SESSION_ONLY, ALLOW),
            rule("download", BLOCKED, Scope.SESSION, BLOCKED, ASK_EVERY_TIME),
            new Rule(new Change(TARGET, "send", BLOCKED, Scope.SESSION), Source.FIXED, false,
                new PolicyTarget(PolicyEditStatement.TargetKind.SITE, ORIGIN), null));
        List<JSONObject> replies = new ArrayList<>();
        bridge.set(OWNER, request(change("send", "allow", "session")), replies::add);
        bridge.set(OWNER, request(change("read", "allow", "session").put("ownerId", "other")), replies::add);
        bridge.set(OWNER, request(change("read", "allow", "session"), change("read", "blocked", "session")), replies::add);
        JSONArray oversized = new JSONArray();
        for (int index = 0; index < 65; index++) {
            oversized.put(change("read", "allow", "session").put("target", "test-" + index + ".invalid"));
        }
        bridge.set(OWNER, new JSONObject(Map.of("changes", oversized)), replies::add);

        assertEquals(4, replies.size());
        for (JSONObject reply : replies) assertFailure(reply, "invalid_request");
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
        signer.prompts.get(2).result().complete("session-proof");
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
        assertEquals(1_300, signer.prompts.get(0).expires());
        now.set(1_001);
        signer.prompts.get(0).result().complete("old-proof");
        signer.prompts.get(1).result().complete("old-exception");
        now.set(1_300);
        signer.prompts.get(2).result().complete("current-proof");
        signer.prompts.get(3).result().complete("current-exception");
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
            new SigningContext("key_a", "phone_a", POLICY, DEFAULTS,
                new BrowserSession("browser_a", Preset.STANDARD, sessionExpiry)),
            List.of(rules));
    }

    private static Rule rule(String action, Decision decision, Scope scope, Decision classDefault, Decision ceiling) {
        return new Rule(new Change(TARGET, action, decision, scope), scope == Scope.ALL ? Source.SITE : Source.SESSION,
            false, new PolicyTarget(PolicyEditStatement.TargetKind.SITE, ORIGIN), new Relaxation(classDefault, ceiling));
    }

    private static JSONObject change(String action, String decision, String scope) {
        return new JSONObject(Map.of("target", TARGET, "actionClass", action, "decision", decision, "scope", scope));
    }

    private static JSONObject request(JSONObject... changes) {
        return new JSONObject(Map.of("changes", new JSONArray(List.of(changes))));
    }

    private static String signature(KeyPair pair, byte[] bytes) throws Exception {
        Signature signature = Signature.getInstance("SHA256withECDSA");
        signature.initSign(pair.getPrivate());
        signature.update(bytes);
        return Base64.getEncoder().encodeToString(signature.sign());
    }

    private static void assertWireProof(JSONObject proof, byte[] bytes, String signature) throws Exception {
        assertEquals(new String(bytes, StandardCharsets.US_ASCII), proof.getString("statement"));
        assertEquals(signature, proof.getString("signatureBase64"));
        assertEquals(2, proof.length());
    }

    private static void assertSuccess(List<JSONObject> replies, int applied) throws Exception {
        assertEquals(1, replies.size());
        assertTrue(replies.get(0).getBoolean("ok"));
        assertEquals(applied, replies.get(0).getInt("applied"));
        assertEquals(applied, replies.get(0).getJSONArray("changes").length());
        assertEquals(3, replies.get(0).length());
    }

    private static void assertFailure(JSONObject reply, String error) throws Exception {
        assertFalse(reply.getBoolean("ok"));
        assertEquals(error, reply.getString("error"));
        assertEquals(2, reply.length());
    }
}
