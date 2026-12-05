package io.github.mymayankyadav.lemma.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Preset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

public final class LifeBridgeContractTest {
    private static final long NOW = 1_800_000_000L;
    private static final String MOCK_SIGNATURE = "MAYCAQECAQE=";
    private static final LifeBridge.OwnerSession OWNER = new LifeBridge.OwnerSession("fixture-owner", "fixture-app-session");

    @Test
    public void nativeDispatcherMatchesTheSharedRequestsAndResponses() throws Exception {
        JSONArray cases = new JSONObject(new String(Files.readAllBytes(
            Path.of(System.getProperty("lemma.life.fixtures"))), StandardCharsets.UTF_8)).getJSONArray("cases");
        Map<String, LifeBridge.Method> methods = new HashMap<>();
        for (LifeBridge.Method method : LifeBridge.Method.values()) methods.put(method.wireName(), method);
        Set<LifeBridge.Method> covered = new HashSet<>();
        for (int index = 0; index < cases.length(); index++) {
            JSONObject item = cases.getJSONObject(index);
            String name = item.getString("name");
            String scenario = item.optString("scenario", "");
            LifeBridge.Method method = methods.get(item.getString("method"));
            assertNotNull(name, method);
            covered.add(method);

            FixtureHost host = new FixtureHost(scenario);
            LifeBridge bridge = new LifeBridge(host, host.rules, host, () -> !scenario.equals("disabled"));
            List<JSONObject> replies = new ArrayList<>();
            JSONObject request = item.getJSONObject("request");
            bridge.dispatch(method, request, bridge.ownerForCall(), replies::add);
            assertEquals(name + " reply count", 1, replies.size());
            JSONObject expected = item.getJSONObject("result");
            assertEquals(name, structured(expected), structured(replies.get(0)));

            if (method == LifeBridge.Method.RULES_SET) {
                boolean applied = expected.optInt("applied", 0) > 0;
                JSONObject change = applied ? expected.getJSONArray("changes").getJSONObject(0) : new JSONObject();
                boolean policyProof = change.has("policyEdit");
                boolean sessionProof = change.has("sessionException");
                assertEquals(name + " store writes", applied ? 1 : 0, host.ruleWrites);
                assertEquals(name + " policy app locks", policyProof || scenario.equals("auth_refused") ? 1 : 0,
                    host.policyPrompts);
                assertEquals(name + " B11 app locks", sessionProof ? 1 : 0, host.sessionPrompts);
                if (applied) {
                    assertEquals(name + " policy proof presence", policyProof, host.updates.get(0).policyEdit() != null);
                    assertEquals(name + " session proof presence", sessionProof,
                        host.updates.get(0).sessionException() != null);
                }
            }
            if (method == LifeBridge.Method.INTAKE_SET) {
                assertEquals(name + " store writes", expected.optBoolean("ok") ? 1 : 0, host.intakeWrites);
                if (expected.optBoolean("ok")) {
                    assertTrue(host.settings.activity());
                    assertTrue(host.settings.money());
                    assertEquals(List.of("com.example.store"), host.settings.apps());
                }
            }
            if (method == LifeBridge.Method.OPEN_NOTIFICATION_ACCESS) assertEquals(1, host.notificationSettingsOpened);
            if (method == LifeBridge.Method.OPEN_RESTRICTED_SETTINGS_HELP) assertEquals(1, host.restrictedSettingsOpened);
        }
        assertEquals(new HashSet<>(Arrays.asList(LifeBridge.Method.values())), covered);
    }

    @Test
    public void capacitorPluginDeclaresEveryContractMethodAsAPromise() {
        assertEquals("LemmaLife", LifeBridgePlugin.class.getAnnotation(CapacitorPlugin.class).name());
        Set<String> exposed = new HashSet<>();
        for (var method : LifeBridgePlugin.class.getDeclaredMethods()) {
            PluginMethod annotation = method.getAnnotation(PluginMethod.class);
            if (annotation == null) continue;
            assertEquals(PluginMethod.RETURN_PROMISE, annotation.returnType());
            assertEquals(List.of(PluginCall.class), Arrays.asList(method.getParameterTypes()));
            exposed.add(method.getName());
        }
        Set<String> expected = new HashSet<>();
        for (LifeBridge.Method method : LifeBridge.Method.values()) expected.add(method.wireName());
        assertEquals(expected, exposed);
    }

    @Test
    public void nativePluginScopesCallsToTheWorkspaceOriginAndRoute() {
        assertTrue(LifeBridgePlugin.isWorkspaceUrl("https://localhost/lemma/"));
        assertTrue(LifeBridgePlugin.isWorkspaceUrl("https://localhost/lemma/settings?tab=life"));
        assertFalse(LifeBridgePlugin.isWorkspaceUrl("https://example.invalid/lemma/"));
        assertFalse(LifeBridgePlugin.isWorkspaceUrl("https://localhost:444/lemma/"));
        assertFalse(LifeBridgePlugin.isWorkspaceUrl("http://localhost/lemma/"));
        assertFalse(LifeBridgePlugin.isWorkspaceUrl("https://localhost/lemma/../elsewhere"));
        assertFalse(LifeBridgePlugin.isWorkspaceUrl("https://localhost/lemma/%2e%2e/elsewhere"));
        assertFalse(LifeBridgePlugin.isWorkspaceUrl("https://localhost/lemma-other/"));
    }

    @Test
    public void aCallCapturedBeforeAnAccountChangeCannotReadOrWriteIntake() throws Exception {
        FixtureHost host = new FixtureHost("");
        LifeBridge bridge = new LifeBridge(host, host.rules, host, () -> true);
        LifeBridge.OwnerSession captured = bridge.ownerForCall();
        host.current = new LifeBridge.OwnerSession("other-owner", "other-session");
        List<JSONObject> replies = new ArrayList<>();
        bridge.dispatch(LifeBridge.Method.INTAKE_SETTINGS, new JSONObject(), captured, replies::add);
        JSONObject change = new JSONObject().put("activity", true).put("money", true)
            .put("apps", new JSONArray(List.of("com.example.commerce")));
        bridge.dispatch(LifeBridge.Method.INTAKE_SET, change, captured, replies::add);
        assertEquals(2, replies.size());
        for (JSONObject reply : replies) {
            assertFalse(reply.getBoolean("ok"));
            assertEquals("state_changed", reply.getString("error"));
        }
        assertEquals(0, host.intakeWrites);
    }

    private static Object structured(Object value) throws JSONException {
        if (value instanceof JSONObject json) {
            Map<String, Object> object = new HashMap<>();
            for (Iterator<String> keys = json.keys(); keys.hasNext();) {
                String key = keys.next();
                object.put(key, structured(json.get(key)));
            }
            return object;
        }
        if (value instanceof JSONArray json) {
            List<Object> array = new ArrayList<>();
            for (int index = 0; index < json.length(); index++) array.add(structured(json.get(index)));
            return array;
        }
        return value;
    }

    private static final class FixtureHost implements LifeBridge.Host, LifeBridge.IntakeStore,
            LifeBridge.NotificationAccess, RulesBridge.Store, RulesBridge.Signer {
        final String scenario;
        final RulesBridge rules = new RulesBridge(this, this, () -> NOW);
        RulesBridge.Snapshot snapshot;
        LifeBridge.IntakeSettings settings = new LifeBridge.IntakeSettings(false, false, List.of());
        LifeBridge.OwnerSession current = OWNER;
        List<RulesBridge.Update> updates = List.of();
        int intakeWrites;
        int notificationSettingsOpened;
        int restrictedSettingsOpened;
        int policyPrompts;
        int sessionPrompts;
        int ruleWrites;

        FixtureHost(String scenario) {
            this.scenario = scenario;
            boolean group = scenario.startsWith("group_relax_");
            boolean restore = scenario.startsWith("site_restore_");
            boolean permanent = scenario.endsWith("_all");
            RulesBridge.Scope scope = permanent ? RulesBridge.Scope.ALL : RulesBridge.Scope.SESSION;
            RulesBridge.Source source = group ? RulesBridge.Source.GROUP
                : permanent ? RulesBridge.Source.SITE : RulesBridge.Source.SESSION;
            RulesBridge.BrowserSession browser = permanent ? null
                : new RulesBridge.BrowserSession("fixture-browser", Preset.STANDARD, NOW + 300);
            String target = group ? "_commerce" : "example.invalid";
            RulesBridge.PolicyTarget policyTarget = group
                ? new RulesBridge.PolicyTarget(PolicyEditStatement.TargetKind.GROUP, target)
                : new RulesBridge.PolicyTarget(PolicyEditStatement.TargetKind.SITE, "https://example.invalid");
            snapshot = new RulesBridge.Snapshot(OWNER.ownerId(), OWNER.sessionId(), 1,
                new RulesBridge.SigningContext("fixture-key", "fixture-phone", "a".repeat(64), "b".repeat(64), browser),
                List.of(new RulesBridge.Rule(
                    new RulesBridge.Change(target, "read", group || restore ? Decision.BLOCKED : Decision.SESSION_ONLY, scope),
                    source, false, policyTarget,
                    group ? null : new RulesBridge.Relaxation(Decision.SESSION_ONLY, Decision.ALLOW))));
        }

        @Override public LifeBridge.OwnerSession currentOwner() {
            return scenario.equals("signed_out") ? null : current;
        }

        @Override public LifeBridge.IntakeStore intake() { return this; }
        @Override public boolean supportsActivity() { return true; }
        @Override public boolean supportsMoney() { return true; }
        @Override public LifeBridge.IntakeSettings read(LifeBridge.OwnerSession owner) {
            return OWNER.equals(owner) ? settings : null;
        }

        @Override public boolean updateIfCurrent(LifeBridge.OwnerSession owner, LifeBridge.IntakeSettings value) {
            if (!OWNER.equals(owner) || scenario.equals("owner_changed")) return false;
            settings = value;
            intakeWrites++;
            return true;
        }

        @Override public boolean granted() { return !scenario.equals("no_notification_access"); }
        @Override public boolean openSettings() { notificationSettingsOpened++; return true; }
        @Override public boolean openRestrictedSettingsHelp() { restrictedSettingsOpened++; return true; }
        @Override public RulesBridge.Snapshot snapshot() { return currentOwner() == null ? null : snapshot; }
        @Override public boolean available() { return true; }

        @Override public String nextPolicyRevision(RulesBridge.Snapshot expected, List<RulesBridge.Change> changes) {
            return expected.equals(snapshot()) ? "c".repeat(64) : null;
        }

        @Override public boolean applyIfCurrent(RulesBridge.Snapshot expected, String nextPolicyRevision,
                List<RulesBridge.Update> changes) {
            if (!expected.equals(snapshot())) return false;
            updates = changes;
            ruleWrites++;
            RulesBridge.SigningContext signing = expected.signingContext();
            snapshot = new RulesBridge.Snapshot(expected.ownerId(), expected.authSessionId(), expected.revision() + 1,
                new RulesBridge.SigningContext(signing.keyId(), signing.phoneId(), nextPolicyRevision, signing.defaultsRevision(),
                    signing.browserSession()), expected.rules());
            return true;
        }

        @Override public CompletableFuture<String> sign(RulesRelaxationStatement statement, BooleanSupplier current) {
            assertTrue(current.getAsBoolean());
            assertEquals("https://example.invalid", statement.origin());
            assertEquals("c".repeat(64), statement.policyRevision());
            assertEquals(Decision.SESSION_ONLY, statement.from());
            assertEquals(Decision.ALLOW, statement.to());
            sessionPrompts++;
            return CompletableFuture.completedFuture(MOCK_SIGNATURE);
        }

        @Override public CompletableFuture<String> signPolicyEdit(PolicyEditStatement statement, BooleanSupplier current) {
            assertTrue(current.getAsBoolean());
            assertEquals(OWNER.ownerId(), statement.ownerId());
            assertEquals("a".repeat(64), statement.policyRevision());
            policyPrompts++;
            return CompletableFuture.completedFuture(scenario.equals("auth_refused") ? null : MOCK_SIGNATURE);
        }
    }
}
