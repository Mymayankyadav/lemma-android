package io.github.mymayankyadav.lemma.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.getcapacitor.Bridge;
import com.getcapacitor.JSExport;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginHandle;
import com.getcapacitor.PluginMethod;
import io.github.mymayankyadav.lemma.WorkspaceBridgeAccess;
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
import java.util.function.Consumer;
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
        Set<LifeBridge.Method> covered = new HashSet<>();
        for (int index = 0; index < cases.length(); index++) {
            JSONObject item = cases.getJSONObject(index);
            String name = item.getString("name");
            String scenario = item.optString("scenario", "");
            LifeBridge.Method method = LifeBridge.Method.fromWireName(item.getString("method"));
            assertNotNull(name, method);
            covered.add(method);

            FixtureHost host = new FixtureHost(scenario);
            LifeBridge bridge = new LifeBridge(host, host.rules, host, host, () -> !scenario.equals("disabled"));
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
            boolean securityAllowed = !List.of("disabled", "invalid_security_request").contains(scenario);
            if (method == LifeBridge.Method.SET_SECURE_WINDOW) {
                List<Boolean> expectedSettings = securityAllowed ? List.of(request.getBoolean("enabled")) : List.of();
                assertEquals(name + " window changes", expectedSettings, host.secureWindowSettings);
            }
            if (method == LifeBridge.Method.CONFIRM_APP_LOCK) {
                assertEquals(name + " app lock prompts", securityAllowed ? 1 : 0, host.appLockPrompts);
            }
        }
        Set<LifeBridge.Method> hostMethods = new HashSet<>(Arrays.asList(LifeBridge.Method.values()));
        hostMethods.removeIf(LifeBridge.Method::usesBrowserSearchFacade);
        assertEquals(hostMethods, covered);
    }

    @Test
    public void capacitorDiscoversTheSamePromisesInTheInstalledAndHostBackedLifePlugins() throws Exception {
        assertEquals(5, LifeBridgeFacade.BRIDGE_VERSION);
        assertEquals(LifeBridgeFacade.BRIDGE_VERSION, LifeBridge.BRIDGE_VERSION);
        // Index the public methods with Capacitor without starting a native activity.
        var indexMethods = PluginHandle.class.getDeclaredConstructor(Class.class, Bridge.class);
        indexMethods.setAccessible(true);
        String headerMarker = "\nwindow.Capacitor.PluginHeaders = ";
        Set<String> expected = new HashSet<>();
        for (LifeBridge.Method method : LifeBridge.Method.values()) expected.add(method.wireName());
        expected.addAll(List.of("siteAccessList", "siteAccessRevoke", "browserPeek", "browserPeekSet",
            "browserPeekClose", "browserPeekContext"));
        for (var plugin : List.of(LifeBridgeFacade.class, LifeBridgePlugin.class)) {
            PluginHandle handle = indexMethods.newInstance(plugin, null);
            String script = JSExport.getPluginJS(List.of(handle));
            int headerStart = script.indexOf(headerMarker);
            assertTrue(headerStart >= 0 && script.endsWith(";"));
            JSONArray headers = new JSONArray(script.substring(headerStart + headerMarker.length(), script.length() - 1));
            assertEquals(1, headers.length());
            JSONObject header = headers.getJSONObject(0);
            assertEquals("LemmaLife", header.getString("name"));
            JSONArray advertisedMethods = header.getJSONArray("methods");
            Set<String> exposed = new HashSet<>();
            for (int index = 0; index < advertisedMethods.length(); index++) {
                JSONObject entry = advertisedMethods.getJSONObject(index);
                String name = entry.getString("name");
                var declaration = plugin.getMethod(name, PluginCall.class);
                if (declaration.getDeclaringClass() == Plugin.class) continue;
                assertEquals(LifeBridgeFacade.class, declaration.getDeclaringClass());
                assertEquals(PluginMethod.RETURN_PROMISE, entry.getString("rtype"));
                assertTrue("Duplicate promise method " + name, exposed.add(name));
            }
            assertEquals(plugin.getSimpleName(), expected, exposed);
        }
    }

    @Test
    public void sharedPromiseMethodsDispatchToTheirWireNames() throws Exception {
        List<LifeBridge.Method> forwarded = new ArrayList<>();
        LifeBridgeFacade facade = new LifeBridgeFacade() {
            @Override
            protected void invoke(String wireName, PluginCall call) {
                forwarded.add(LifeBridge.Method.fromWireName(wireName));
            }
        };
        for (LifeBridge.Method method : LifeBridge.Method.values()) {
            LifeBridgeFacade.class.getMethod(method.wireName(), PluginCall.class).invoke(facade, (PluginCall) null);
        }
        assertEquals(Arrays.asList(LifeBridge.Method.values()), forwarded);
    }

    @Test
    public void siteAccessPromisesUseTheSameWorkspaceAndValidateTheOwnerSettingsRequest() throws Exception {
        String owner = "63000000-0000-4000-8000-000000000001";
        var list = new JSObject().put("expected_owner", owner);
        var revoke = new JSObject("""
                {"expected_owner":"63000000-0000-4000-8000-000000000001",
                 "operation_id":"63000000-0000-4000-8000-000000000002","revoked_from":"phone",
                 "target":{"kind":"installed","origin":"https://reading.fixture.invalid"}}
                """);
        for (var plugin : List.of(new LifeBridgeFacade(), new LifeBridgePlugin())) {
            var listWithoutOwner = new RecordedReply("siteAccessList", new JSObject());
            var webRevoke = new RecordedReply("siteAccessRevoke", new JSObject(revoke.toString()).put("revoked_from", "web"));
            var validList = new RecordedReply("siteAccessList", list);
            var validRevoke = new RecordedReply("siteAccessRevoke", revoke);
            plugin.siteAccessList(listWithoutOwner);
            plugin.siteAccessRevoke(webRevoke);
            plugin.siteAccessList(validList);
            plugin.siteAccessRevoke(validRevoke);
            listWithoutOwner.check("invalid_request");
            webRevoke.check("invalid_request");
            validList.check("unsupported");
            validRevoke.check("unsupported");
        }
    }

    @Test
    public void browserSearchPromisesUseTheSameRequestChecksAndWorkspaceGateInBothPlugins() throws Exception {
        var requests = Map.of(
            "browserSearchLocal", new JSObject().put("q", "garden").put("limit", 5),
            "browserSuggest", new JSObject().put("q", "garden"),
            "browserSettingsOpen", new JSObject(),
            "browserOpenTab", new JSObject().put("url", "https://example.test/"));
        for (var plugin : List.of(new LifeBridgeFacade(), new LifeBridgePlugin())) {
            for (var request : requests.entrySet()) {
                var method = plugin.getClass().getMethod(request.getKey(), PluginCall.class);
                var valid = new RecordedReply(request.getKey(), request.getValue());
                var invalid = new RecordedReply(request.getKey(),
                    new JSObject(request.getValue().toString()).put("private", true));
                method.invoke(plugin, valid);
                method.invoke(plugin, invalid);
                valid.check("unsupported");
                invalid.check("invalid_request");
            }
        }
    }

    private static final class RecordedReply extends PluginCall {
        private final List<JSObject> results = new ArrayList<>();

        RecordedReply(String method, JSObject request) {
            super(null, "LemmaLife", "life-contract", method, request);
        }

        @Override public void resolve(JSObject result) { results.add(result); }

        void check(String error) {
            assertEquals(1, results.size());
            assertEquals(Boolean.FALSE, results.get(0).opt("ok"));
            assertEquals(error, results.get(0).opt("error"));
        }
    }

    @Test
    public void nativePluginScopesCallsToTheWorkspaceOriginAndRoute() {
        assertTrue(WorkspaceBridgeAccess.isWorkspaceUrl("https://localhost/lemma/"));
        assertTrue(WorkspaceBridgeAccess.isWorkspaceUrl("https://localhost/lemma/settings?tab=life"));
        assertFalse(WorkspaceBridgeAccess.isWorkspaceUrl("https://example.invalid/lemma/"));
        assertFalse(WorkspaceBridgeAccess.isWorkspaceUrl("https://localhost:444/lemma/"));
        assertFalse(WorkspaceBridgeAccess.isWorkspaceUrl("http://localhost/lemma/"));
        assertFalse(WorkspaceBridgeAccess.isWorkspaceUrl("https://localhost/lemma/../elsewhere"));
        assertFalse(WorkspaceBridgeAccess.isWorkspaceUrl("https://localhost/lemma/%2e%2e/elsewhere"));
        assertFalse(WorkspaceBridgeAccess.isWorkspaceUrl("https://localhost/lemma-other/"));
    }

    @Test
    public void aCallCapturedBeforeAnAccountChangeCannotReadOrWriteIntake() throws Exception {
        FixtureHost host = new FixtureHost("");
        LifeBridge bridge = new LifeBridge(host, host.rules, host, host, () -> true);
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

    @Test
    public void securityCallsCapturedBeforeAnAccountChangeFailWithoutAccessingTheDevice() throws Exception {
        FixtureHost host = new FixtureHost("");
        LifeBridge bridge = new LifeBridge(host, host.rules, host, host, () -> true);
        LifeBridge.OwnerSession captured = bridge.ownerForCall();
        host.current = new LifeBridge.OwnerSession("other-owner", "other-session");
        List<JSONObject> replies = new ArrayList<>();
        bridge.dispatch(LifeBridge.Method.SET_SECURE_WINDOW, new JSONObject().put("enabled", true), captured, replies::add);
        bridge.dispatch(LifeBridge.Method.CONFIRM_APP_LOCK, new JSONObject(), captured, replies::add);
        assertEquals(List.of(Map.of("ok", false), Map.of("authenticated", false)), structured(new JSONArray(replies)));
        assertTrue(host.secureWindowSettings.isEmpty());
        assertEquals(0, host.appLockPrompts);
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
            LifeBridge.NotificationAccess, LifeBridge.AppSecurity, RulesBridge.Store, RulesBridge.Signer {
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
        final List<Boolean> secureWindowSettings = new ArrayList<>();
        int appLockPrompts;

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

        @Override public void setSecureWindow(boolean enabled, Consumer<Boolean> complete) {
            secureWindowSettings.add(enabled);
            if (scenario.equals("security_runtime_failure")) throw new IllegalStateException("fixture window unavailable");
            complete.accept(true);
        }

        @Override public void confirmAppLock(Consumer<Boolean> complete) {
            appLockPrompts++;
            if (scenario.equals("security_runtime_failure")) throw new IllegalStateException("fixture app lock unavailable");
            complete.accept(!scenario.equals("lock_cancelled"));
        }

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
