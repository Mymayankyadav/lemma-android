package io.github.mymayankyadav.lemma.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.Resources;
import com.getcapacitor.Bridge;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import io.github.mymayankyadav.lemma.R;
import io.github.mymayankyadav.lemma.SessionStore;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class LifeBridgeFacadeTest {
    @Test public void advertisesOnlyTheBrowserWhenItsOwnFlagIsEnabled() throws Exception {
        List<String> names = List.of("browser", "miniBrowser", "browserWatch", "browserDrive", "lookups", "health", "usage", "imap",
            "memorySignals", "approvals", "deviceRevocation", "rulesSigning", "activityIntake", "moneyIntake");
        for (boolean lifeEnabled : new boolean[] {false, true}) {
            for (boolean browserEnabled : new boolean[] {false, true}) {
                var facade = new FixtureFacade(new RecordingActivity(lifeEnabled, browserEnabled, "ready"), "current");
                var response = new Reply("lifeCapabilities", new JSObject());
                facade.lifeCapabilities(response);
                assertEquals(1, response.count);
                JSONObject reply = response.body;
                assertEquals(4, reply.length());
                assertTrue(reply.getBoolean("ok"));
                assertEquals(LifeBridgeFacade.LEGACY_BRIDGE_VERSION, reply.getInt("bridgeVersion"));
                assertEquals(lifeEnabled || browserEnabled, reply.getBoolean("enabled"));
                JSONObject capabilities = reply.getJSONObject("capabilities");
                assertEquals(names.size(), capabilities.length());
                for (String name : names) {
                    JSONObject capability = capabilities.getJSONObject(name);
                    assertEquals(2, capability.length());
                    assertEquals(browserEnabled && name.equals("browser"), capability.get("available"));
                    assertEquals("not-needed", capability.getString("permission"));
                }
            }
        }
    }

    @Test public void currentAndLegacyCapabilityHandshakesExposeTheSameFeatures() throws Exception {
        var facade = new FixtureFacade(new RecordingActivity(true, true, "ready"), "current");
        var legacy = new Reply("lifeCapabilities", new JSObject());
        var current = new Reply("lifeCapabilities", new JSObject().put("bridgeVersion", 5));
        facade.lifeCapabilities(legacy);
        facade.lifeCapabilities(current);
        assertEquals(4, legacy.body.getInt("bridgeVersion"));
        assertEquals(5, current.body.getInt("bridgeVersion"));
        assertEquals(legacy.body.getJSONObject("capabilities").toString(),
                current.body.getJSONObject("capabilities").toString());
        for (var data : List.of(new JSObject().put("bridgeVersion", "5"),
                new JSObject().put("bridgeVersion", 6), new JSObject().put("other", true))) {
            var invalid = new Reply("lifeCapabilities", data);
            facade.lifeCapabilities(invalid);
            assertEquals("invalid_request", invalid.body.getString("error"));
        }
    }

    @Test public void capabilityHandshakeWaitsForTheCanaryHostAndRechecksOwner() throws Exception {
        for (boolean ready : new boolean[] {false, true}) {
            var startup = new CompletableFuture<Boolean>();
            var ownerChanged = new AtomicBoolean(false);
            var activity = new RecordingActivity(true, true, "ready");
            var facade = new LifeBridgeFacade() {
                @Override void withWorkspace(Bridge bridge, BiConsumer<Activity, BooleanSupplier> operation,
                        Consumer<String> refuse) {
                    boolean captured = ownerChanged.get();
                    operation.accept(activity, () -> captured == ownerChanged.get());
                }

                @Override CompletionStage<Boolean> miniBrowserReadiness(Activity ignored) {
                    return startup;
                }
            };
            var legacy = new Reply("lifeCapabilities", new JSObject());
            var abandoned = new Reply("lifeCapabilities", new JSObject().put("bridgeVersion", 5));
            facade.lifeCapabilities(abandoned);
            ownerChanged.set(true);
            facade.lifeCapabilities(legacy);
            assertEquals(0, abandoned.count);
            assertEquals(0, legacy.count);
            startup.complete(ready);

            assertEquals(1, abandoned.count);
            assertEquals("state_changed", abandoned.body.getString("error"));
            assertEquals(1, legacy.count);
            assertEquals(4, legacy.body.getInt("bridgeVersion"));
            assertEquals(ready, legacy.body.getJSONObject("capabilities").getJSONObject("miniBrowser").getBoolean("available"));
        }
    }

    @Test public void browserOpenMatchesTheWireFixturesAndDispatchesOnlyApprovedLaunches() throws Exception {
        JSONArray cases;
        try (var input = getClass().getResourceAsStream("/a7-browser-open.json")) {
            assertNotNull("Browser bridge fixture resource", input);
            cases = new JSONArray(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
        for (int index = 0; index < cases.length(); index++) {
            JSONObject fixture = cases.getJSONObject(index);
            String name = fixture.getString("name");
            var activity = new RecordingActivity(fixture.optBoolean("lifeEnabled"), fixture.getBoolean("browserEnabled"),
                fixture.optString("activity", "ready"));
            var facade = new FixtureFacade(activity, fixture.optString("workspace", "current"));
            var reply = new Reply("browserOpen", JSObject.fromJSONObject(fixture.getJSONObject("request")));
            facade.browserOpen(reply);

            JSONObject expected = fixture.getJSONObject("result");
            assertEquals(name + " reply count", 1, reply.count);
            assertEquals(name + " reply fields", expected.length(), reply.body.length());
            assertEquals(name + " acknowledgement", expected.get("ok"), reply.body.get("ok"));
            assertEquals(name + " error", expected.opt("error"), reply.body.opt("error"));

            JSONArray launches = fixture.getJSONArray("launches");
            assertEquals(name + " Android activity launches", launches.length(), activity.starts);
            assertEquals(name + " bridge dispatch count", launches.length(), facade.addresses.size());
            for (int launch = 0; launch < launches.length(); launch++) {
                assertEquals(name + " launch address", launches.isNull(launch) ? null : launches.getString(launch),
                    facade.addresses.get(launch));
            }
        }
    }

    @Test public void mountedFacadeReturnsExactRefusalsWithoutAWorkspaceOrLifeBackend() throws Exception {
        var facade = new LifeBridgeFacade();
        var secure = new Reply("setSecureWindow", new JSObject().put("enabled", true));
        var confirm = new Reply("confirmAppLock", new JSObject());
        var rules = new Reply("rulesGet", new JSObject());
        var browser = new Reply("browserOpen", new JSObject().put("url", "https://example.invalid/"));
        facade.setSecureWindow(secure);
        facade.confirmAppLock(confirm);
        facade.rulesGet(rules);
        facade.browserOpen(browser);
        assertEquals(1, secure.body.length());
        assertEquals(Boolean.FALSE, secure.body.get("ok"));
        assertEquals(1, confirm.body.length());
        assertEquals(Boolean.FALSE, confirm.body.get("authenticated"));
        assertEquals(Boolean.FALSE, rules.body.get("ok"));
        assertEquals("unsupported", rules.body.getString("error"));
        assertEquals(2, browser.body.length());
        assertEquals(Boolean.FALSE, browser.body.get("ok"));
        assertEquals("unsupported", browser.body.getString("error"));
    }

    @Test public void miniBrowserPromisesValidateBeforeUseAndRequireTheWorkspaceGate() throws Exception {
        var gated = new LifeBridgeFacade() {
            @Override void withWorkspace(Bridge bridge, BiConsumer<Activity, BooleanSupplier> operation,
                    Consumer<String> refuse) {
                refuse.accept("state_changed");
            }
        };
        var open = new Reply("browserPeek", new JSObject().put("url", "https://example.invalid/reference")
                .put("mode", "dock").put("from", "tutor"));
        var mode = new Reply("browserPeekSet", new JSObject().put("mode", "float").put("size", "medium"));
        var close = new Reply("browserPeekClose", new JSObject());
        var context = new Reply("browserPeekContext", new JSObject());
        var spoofedContext = new Reply("browserPeekContext", new JSObject().put("consented", true));
        gated.browserPeek(open);
        gated.browserPeekSet(mode);
        gated.browserPeekClose(close);
        gated.browserPeekContext(context);
        gated.browserPeekContext(spoofedContext);
        for (Reply reply : List.of(open, mode, close, context, spoofedContext)) {
            assertEquals(1, reply.count);
            assertEquals(2, reply.body.length());
            assertEquals(Boolean.FALSE, reply.body.get("ok"));
            assertEquals(reply == spoofedContext ? "invalid_request" : "state_changed", reply.body.getString("error"));
        }
    }

    @Test public void siteAccessSettingsIsOffWhenOnlyTheBrowserIsEnabled() {
        String owner = "63000000-0000-4000-8000-000000000001";
        var facade = new FixtureFacade(new RecordingActivity(false, true, "ready"), "current");
        var response = new Reply("siteAccessList", new JSObject().put("expected_owner", owner));
        facade.siteAccessList(response);
        assertEquals(1, response.count);
        assertEquals(Boolean.FALSE, response.body.opt("ok"));
        assertEquals("unsupported", response.body.opt("error"));
    }

    @Test public void siteAccessSettingsBindsTheExpectedOwnerToTheCapturedAppSession() throws Exception {
        String owner = "63000000-0000-4000-8000-000000000001";
        String otherOwner = "63000000-0000-4000-8000-000000000002";
        String id = "63000000-0000-4000-8000-000000000003";
        var claims = new JSONObject().put("sub", owner).put("session_id", id);
        var captured = new SessionStore.Session("https://example.invalid", "key", "e30."
                + Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8))
                + ".signature", Long.MAX_VALUE, owner, "fixture");
        assertEquals(id, LifeBridgeFacade.siteAccessSession(captured, owner));
        assertNull(LifeBridgeFacade.siteAccessSession(captured, otherOwner));
        assertNull(LifeBridgeFacade.siteAccessSession(null, owner));
    }

    private static final class FixtureFacade extends LifeBridgeFacade {
        private final Activity activity;
        private final String workspace;
        private final List<String> addresses = new ArrayList<>();

        FixtureFacade(Activity activity, String workspace) {
            this.activity = activity;
            this.workspace = workspace;
        }

        @Override void withWorkspace(Bridge bridge, BiConsumer<Activity, BooleanSupplier> operation,
                Consumer<String> refuse) {
            if (workspace.equals("untrusted")) refuse.accept("unsupported");
            else operation.accept(activity, () -> workspace.equals("current"));
        }

        @Override boolean openBrowser(Activity activity, String address) {
            // Observe the forwarded string while retaining the real BrowserEntry launch path.
            addresses.add(address);
            return super.openBrowser(activity, address);
        }
    }

    private static final class RecordingActivity extends Activity {
        private final Resources resources;
        private final String state;
        private int starts;

        @SuppressWarnings("deprecation")
        RecordingActivity(boolean lifeEnabled, boolean browserEnabled, String state) {
            this.state = state;
            resources = new Resources(null, null, null) {
                @Override public boolean getBoolean(int id) {
                    if (id == R.bool.lemma_life_enabled) return lifeEnabled;
                    if (id == io.github.mymayankyadav.lemma.browser.R.bool.lemma_browser_enabled) return browserEnabled;
                    throw new AssertionError("Unexpected resource " + id);
                }
            };
        }

        @Override public Resources getResources() {
            return resources;
        }

        @Override public void startActivity(Intent intent) {
            assertNotNull(intent);
            starts++;
            if (state.equals("missing")) throw new ActivityNotFoundException();
            if (state.equals("denied")) throw new SecurityException("Fixture denied launch");
        }
    }

    private static final class Reply extends PluginCall {
        private JSObject body;
        private int count;

        Reply(String method, JSObject options) {
            super(null, "LemmaLife", "life-facade-test", method, options);
        }

        @Override public void resolve(JSObject body) {
            this.body = body;
            count++;
        }
    }
}
