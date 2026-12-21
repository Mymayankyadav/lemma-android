package io.github.mymayankyadav.lemma.bridge;

import static org.junit.Assert.*;

import android.app.Activity;
import android.content.res.Resources;
import com.getcapacitor.Bridge;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import io.github.mymayankyadav.lemma.R;
import io.github.mymayankyadav.lemma.lifedata.PhoneDataProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.JSONObject;
import org.junit.Test;

public final class LifePhoneDataFacadeTest {
    private static final List<String> PHONE_DATA_METHODS = List.of("healthStatus", "healthRequest", "usageStatus",
        "openUsageAccess", "usageSet", "mailImapStatus", "mailImapConnect", "localMeasure");

    private static final class Backend implements PhoneDataProvider {
        final List<String> methods = new ArrayList<>();
        Consumer<JSONObject> pending;
        @Override public void phoneDataCall(String method, Activity activity, JSONObject arguments,
                BooleanSupplier current, Consumer<JSONObject> reply) {
            methods.add(method);
            pending = reply;
        }
        @Override public void phoneDataCapabilities(Activity activity, BooleanSupplier current,
                Consumer<JSONObject> reply) {
            reply.accept(new JSObject().put("health", new JSObject().put("available", true).put("permission", "not-asked"))
                .put("usage", new JSObject().put("available", true).put("permission", "denied"))
                .put("imap", new JSObject().put("available", true).put("permission", "granted")));
        }
        @Override public void phoneDataSessionChanged() {}
        int opened;
        boolean opens = true;
        @Override public boolean phoneDataOpen(Activity activity) {
            opened++;
            return opens;
        }
    }

    private static final class Facade extends LifeBridgeFacade {
        final AtomicBoolean current = new AtomicBoolean(true);
        PhoneDataProvider backend;
        boolean enabled = true;
        boolean browserEnabled;
        boolean guardMustNotRun;
        @SuppressWarnings("deprecation")
        final Activity activity = new Activity() {
            private final Resources resources = new Resources(null, null, null) {
                @Override public boolean getBoolean(int id) {
                    if (id == R.bool.lemma_life_enabled) return enabled;
                    if (id == io.github.mymayankyadav.lemma.browser.R.bool.lemma_browser_enabled) {
                        return browserEnabled;
                    }
                    throw new AssertionError("Unexpected resource " + id);
                }
            };

            @Override public Resources getResources() { return resources; }
        };
        @Override void withWorkspace(Bridge bridge, BiConsumer<Activity, BooleanSupplier> action,
                Consumer<String> refuse) {
            if (guardMustNotRun) fail("Phone data without a provider should bypass the session guard");
            action.accept(activity, current::get);
        }
        @Override protected PhoneDataProvider phoneDataProvider(Activity activity) { return backend; }
    }

    private static final class Reply extends PluginCall {
        JSObject value;
        int replies;
        Reply(String method, JSObject args) { super(null, "LemmaLife", "af2", method, args); }
        @Override public void resolve(JSObject value) { this.value = value; replies++; }
    }

    @Test public void dispatchesEveryInstalledPhoneDataMethodWithTheSharedLifeFlagOff() throws Exception {
        Facade facade = new Facade();
        Backend backend = new Backend();
        facade.backend = backend;
        facade.enabled = false;
        for (String method : PHONE_DATA_METHODS) {
            Reply reply = new Reply(method, new JSObject());
            LifeBridgeFacade.class.getMethod(method, PluginCall.class).invoke(facade, reply);
            assertEquals(method, backend.methods.get(backend.methods.size() - 1));
            backend.pending.accept(new JSObject().put("ok", true));
            backend.pending.accept(new JSObject().put("ok", false));
            assertEquals(1, reply.replies);
            assertTrue(reply.value.getBoolean("ok"));
        }
    }

    @Test public void distributionsWithoutAnInstalledPhoneProviderReturnUnsupportedBeforeTheSessionGuard() throws Exception {
        Facade facade = new Facade();
        facade.enabled = false;
        facade.guardMustNotRun = true;
        for (String method : PHONE_DATA_METHODS) {
            Reply reply = new Reply(method, new JSObject());
            LifeBridgeFacade.class.getMethod(method, PluginCall.class).invoke(facade, reply);
            assertEquals("unsupported", reply.value.getString("error"));
            assertEquals(1, reply.replies);
        }
        facade.guardMustNotRun = false;
        Reply capabilities = new Reply("lifeCapabilities", new JSObject());
        facade.lifeCapabilities(capabilities);
        assertFalse(capabilities.value.getBoolean("enabled"));
        JSONObject values = capabilities.value.getJSONObject("capabilities");
        for (String name : List.of("health", "usage", "imap")) assertFalse(values.getJSONObject(name).getBoolean("available"));
    }

    @Test public void statusArgumentsAreRejectedBeforeCallingTheNativeBackend() throws Exception {
        Facade facade = new Facade();
        Backend backend = new Backend();
        facade.backend = backend;
        for (String method : List.of("healthStatus", "usageStatus", "mailImapStatus", "openUsageAccess")) {
            Reply reply = new Reply(method, new JSObject().put("unexpected", true));
            LifeBridgeFacade.class.getMethod(method, PluginCall.class).invoke(facade, reply);
            assertEquals("invalid_request", reply.value.getString("error"));
        }
        assertTrue(backend.methods.isEmpty());
    }

    @Test public void sessionChangesInvalidateAnAsynchronousNativeReply() throws Exception {
        Facade facade = new Facade();
        Backend backend = new Backend();
        facade.backend = backend;
        Reply reply = new Reply("healthStatus", new JSObject());
        facade.healthStatus(reply);
        facade.current.set(false);
        backend.pending.accept(new JSObject().put("ok", true));
        assertEquals("state_changed", reply.value.getString("error"));
        assertEquals(1, reply.replies);
    }

    @Test public void advertisesInstalledPhoneModulesAndLeavesIntakeUnavailableWithTheSharedLifeFlagOff() throws Exception {
        Facade facade = new Facade();
        Backend backend = new Backend();
        facade.backend = backend;
        facade.enabled = false;
        Reply reply = new Reply("lifeCapabilities", new JSObject());
        facade.lifeCapabilities(reply);
        JSONObject values = reply.value.getJSONObject("capabilities");
        for (String name : List.of("health", "usage", "imap")) assertTrue(values.getJSONObject(name).getBoolean("available"));
        assertFalse(values.getJSONObject("browser").getBoolean("available"));
        assertFalse(values.getJSONObject("rulesSigning").getBoolean("available"));
        assertFalse(values.getJSONObject("activityIntake").getBoolean("available"));
        assertFalse(values.getJSONObject("moneyIntake").getBoolean("available"));
        assertEquals(LifeBridgeFacade.LEGACY_BRIDGE_VERSION, reply.value.getInt("bridgeVersion"));
        assertTrue(reply.value.getBoolean("enabled"));

        Reply intake = new Reply("intakeSet", new JSObject().put("activity", true));
        facade.intakeSet(intake);
        assertEquals("unsupported", intake.value.getString("error"));
        assertTrue(backend.methods.isEmpty());
    }

    @Test public void advertisesTheCanaryBrowserAlongsideTheInstalledPhoneModules() throws Exception {
        Facade facade = new Facade();
        facade.backend = new Backend();
        facade.enabled = false;
        facade.browserEnabled = true;

        Reply reply = new Reply("lifeCapabilities", new JSObject());
        facade.lifeCapabilities(reply);

        assertEquals(1, reply.replies);
        assertTrue(reply.value.getBoolean("enabled"));
        JSONObject values = reply.value.getJSONObject("capabilities");
        for (String name : List.of("browser", "health", "usage", "imap")) {
            assertTrue(name, values.getJSONObject(name).getBoolean("available"));
        }
        assertFalse(values.getJSONObject("activityIntake").getBoolean("available"));
    }

    // A29: More › Phone data opens the installed phone data screen.
    @Test public void phoneDataOpenStartsTheInstalledScreenOnceAndResolvesOk() throws Exception {
        Facade facade = new Facade();
        Backend backend = new Backend();
        facade.backend = backend;
        facade.enabled = false;
        Reply reply = new Reply("phoneDataOpen", new JSObject());
        facade.phoneDataOpen(reply);
        assertEquals(1, backend.opened);
        assertEquals(1, reply.replies);
        assertTrue(reply.value.getBoolean("ok"));
        assertTrue(backend.methods.isEmpty());
    }

    @Test public void phoneDataOpenWithoutAProviderIsUnsupportedBeforeTheSessionGuard() throws Exception {
        Facade facade = new Facade();
        facade.guardMustNotRun = true;
        Reply reply = new Reply("phoneDataOpen", new JSObject());
        facade.phoneDataOpen(reply);
        assertEquals(1, reply.replies);
        assertEquals("unsupported", reply.value.getString("error"));
    }

    @Test public void phoneDataOpenRefusesArgumentsWithoutStartingTheScreen() throws Exception {
        Facade facade = new Facade();
        Backend backend = new Backend();
        facade.backend = backend;
        Reply reply = new Reply("phoneDataOpen", new JSObject().put("screen", "health"));
        facade.phoneDataOpen(reply);
        assertEquals("invalid_request", reply.value.getString("error"));
        assertEquals(0, backend.opened);
    }

    @Test public void phoneDataOpenReportsAScreenThatCouldNotStartOrAChangedSession() throws Exception {
        Facade facade = new Facade();
        Backend backend = new Backend();
        facade.backend = backend;
        backend.opens = false;
        Reply failed = new Reply("phoneDataOpen", new JSObject());
        facade.phoneDataOpen(failed);
        assertEquals("unavailable", failed.value.getString("error"));

        backend.opens = true;
        facade.current.set(false);
        Reply changed = new Reply("phoneDataOpen", new JSObject());
        facade.phoneDataOpen(changed);
        assertEquals("state_changed", changed.value.getString("error"));
        assertEquals(1, backend.opened);
    }
}
