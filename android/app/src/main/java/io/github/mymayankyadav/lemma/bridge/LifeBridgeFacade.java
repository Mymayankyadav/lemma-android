package io.github.mymayankyadav.lemma.bridge;

import android.app.Activity;
import com.getcapacitor.Bridge;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import io.github.mymayankyadav.lemma.AndroidAppSecurity;
import io.github.mymayankyadav.lemma.AppSecurityBridge;
import io.github.mymayankyadav.lemma.WorkspaceBridgeAccess;
import io.github.mymayankyadav.lemma.lifedata.PhoneDataProvider;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.JSONObject;

/** Installed Life bridge surface, with native security available when the Life flag is enabled. */
@CapacitorPlugin(name = "LemmaLife")
public class LifeBridgeFacade extends Plugin {
    public static final int BRIDGE_VERSION = 3;

    private static final String[] CAPABILITIES = {"browser", "browserWatch", "browserDrive", "lookups",
        "health", "usage", "imap", "memorySignals", "approvals", "deviceRevocation", "rulesSigning",
        "activityIntake", "moneyIntake"};
    private volatile boolean destroyed;

    protected void invoke(String method, PluginCall call) {
        Bridge bridge = destroyed ? null : getBridge();
        switch (method) {
            case "setSecureWindow" -> AppSecurityBridge.setSecureWindow(bridge, call);
            case "confirmAppLock" -> AppSecurityBridge.confirmAppLock(bridge, call);
            case "lifeCapabilities" -> resolveCapabilities(bridge, call);
            case "healthStatus", "healthRequest", "usageStatus", "openUsageAccess", "usageSet",
                    "mailImapStatus", "mailImapConnect" -> resolvePhoneData(bridge, method, call);
            default -> call.resolve(failure("unsupported"));
        }
    }

    private void resolveCapabilities(Bridge bridge, PluginCall call) {
        AtomicBoolean completed = new AtomicBoolean();
        Consumer<JSObject> reply = result -> {
            if (completed.compareAndSet(false, true)) call.resolve(result);
        };
        withCurrentSession(bridge, (activity, current) -> {
            if (call.getData() == null || call.getData().length() != 0) {
                reply.accept(failure("invalid_request"));
                return;
            }
            PhoneDataProvider provider = phoneDataProvider(activity);
            if (provider != null) {
                provider.phoneDataCapabilities(activity, current, data -> {
                    if (destroyed || !current.getAsBoolean()) {
                        reply.accept(failure("state_changed"));
                        return;
                    }
                    // The web handshake must allow the installed phone-data calls. Native Activity intake
                    // and app security still each read the shared Life resource independently.
                    JSObject result = capabilities(true);
                    JSONObject values = result.optJSONObject("capabilities");
                    for (String name : new String[] {"health", "usage", "imap"}) {
                        JSONObject value = data == null ? null : data.optJSONObject(name);
                        if (value != null) {
                            try { values.put(name, value); }
                            catch (org.json.JSONException invalid) { reply.accept(failure("unavailable")); return; }
                        }
                    }
                    reply.accept(result);
                });
            } else {
                reply.accept(!destroyed && current.getAsBoolean()
                    ? capabilities(lifeEnabled(activity)) : failure("state_changed"));
            }
        }, reason -> reply.accept(failure(reason)));
    }

    private void resolvePhoneData(Bridge bridge, String method, PluginCall call) {
        PhoneDataProvider provider = phoneDataProvider(bridge == null ? null : bridge.getActivity());
        if (provider == null) {
            call.resolve(failure("unsupported"));
            return;
        }
        AtomicBoolean completed = new AtomicBoolean();
        Consumer<JSObject> reply = result -> {
            if (completed.compareAndSet(false, true)) call.resolve(result);
        };
        withCurrentSession(bridge, (activity, current) -> {
            JSONObject arguments = call.getData();
            if (arguments == null || ((method.endsWith("Status") || "openUsageAccess".equals(method))
                    && arguments.length() != 0)) {
                reply.accept(failure("invalid_request"));
                return;
            }
            provider.phoneDataCall(method, activity, arguments, current, data -> {
                if (destroyed || !current.getAsBoolean()) reply.accept(failure("state_changed"));
                else {
                    try { reply.accept(new JSObject(data.toString())); }
                    catch (Exception malformed) { reply.accept(failure("unavailable")); }
                }
            });
        }, reason -> reply.accept(failure(reason)));
    }

    protected void withCurrentSession(Bridge bridge, BiConsumer<Activity, BooleanSupplier> operation,
            Consumer<String> refuse) {
        WorkspaceBridgeAccess.withCurrentSession(bridge, operation, refuse);
    }

    protected boolean lifeEnabled(Activity activity) {
        return AndroidAppSecurity.featureEnabled(activity);
    }

    protected PhoneDataProvider phoneDataProvider(Activity activity) {
        return activity != null && activity.getApplication() instanceof PhoneDataProvider provider ? provider : null;
    }

    static JSObject capabilities(boolean enabled) {
        JSObject capabilities = new JSObject();
        for (String name : CAPABILITIES) {
            capabilities.put(name, new JSObject().put("available", false).put("permission", "not-needed"));
        }
        return new JSObject().put("ok", true).put("bridgeVersion", BRIDGE_VERSION).put("enabled", enabled)
            .put("capabilities", capabilities);
    }

    private static JSObject failure(String error) {
        return new JSObject().put("ok", false).put("error", error);
    }

    @Override
    public void load() {
        restoreSecureWindow();
    }

    @Override
    protected void handleOnStart() {
        restoreSecureWindow();
        super.handleOnStart();
    }

    private void restoreSecureWindow() {
        try {
            Bridge bridge = getBridge();
            Activity activity = bridge == null ? null : bridge.getActivity();
            if (!destroyed && activity != null && !activity.isFinishing() && !activity.isDestroyed()
                    && activity.getWindow() != null) AndroidAppSecurity.restoreSecureWindow(activity);
        } catch (RuntimeException unavailable) {
            // The host activity or its window can become unavailable during bridge startup.
        }
    }

    @Override
    protected void handleOnDestroy() {
        destroyed = true;
        Bridge bridge = getBridge();
        if (bridge != null) AndroidAppSecurity.cancelAppLock(bridge.getActivity());
        super.handleOnDestroy();
    }

    @PluginMethod
    public void lifeCapabilities(PluginCall call) {
        invoke("lifeCapabilities", call);
    }

    @PluginMethod
    public void browserOpen(PluginCall call) {
        invoke("browserOpen", call);
    }

    @PluginMethod
    public void browserDrive(PluginCall call) {
        invoke("browserDrive", call);
    }

    @PluginMethod
    public void browserWatch(PluginCall call) {
        invoke("browserWatch", call);
    }

    @PluginMethod
    public void browserSessions(PluginCall call) {
        invoke("browserSessions", call);
    }

    @PluginMethod
    public void browserStop(PluginCall call) {
        invoke("browserStop", call);
    }

    @PluginMethod
    public void siteConnect(PluginCall call) {
        invoke("siteConnect", call);
    }

    @PluginMethod
    public void siteForget(PluginCall call) {
        invoke("siteForget", call);
    }

    @PluginMethod
    public void siteStatus(PluginCall call) {
        invoke("siteStatus", call);
    }

    @PluginMethod
    public void rulesGet(PluginCall call) {
        invoke("rulesGet", call);
    }

    @PluginMethod
    public void rulesSet(PluginCall call) {
        invoke("rulesSet", call);
    }

    @PluginMethod
    public void lookupWindowStart(PluginCall call) {
        invoke("lookupWindowStart", call);
    }

    @PluginMethod
    public void lookupStop(PluginCall call) {
        invoke("lookupStop", call);
    }

    @PluginMethod
    public void lookupStatus(PluginCall call) {
        invoke("lookupStatus", call);
    }

    @PluginMethod
    public void approvalsPending(PluginCall call) {
        invoke("approvalsPending", call);
    }

    @PluginMethod
    public void approvalDecide(PluginCall call) {
        invoke("approvalDecide", call);
    }

    @PluginMethod
    public void intakeSettings(PluginCall call) {
        invoke("intakeSettings", call);
    }

    @PluginMethod
    public void intakeSet(PluginCall call) {
        invoke("intakeSet", call);
    }

    @PluginMethod
    public void openNotificationAccess(PluginCall call) {
        invoke("openNotificationAccess", call);
    }

    @PluginMethod
    public void openRestrictedSettingsHelp(PluginCall call) {
        invoke("openRestrictedSettingsHelp", call);
    }

    @PluginMethod
    public void healthStatus(PluginCall call) {
        invoke("healthStatus", call);
    }

    @PluginMethod
    public void healthRequest(PluginCall call) {
        invoke("healthRequest", call);
    }

    @PluginMethod
    public void usageStatus(PluginCall call) {
        invoke("usageStatus", call);
    }

    @PluginMethod
    public void openUsageAccess(PluginCall call) {
        invoke("openUsageAccess", call);
    }

    @PluginMethod
    public void usageSet(PluginCall call) {
        invoke("usageSet", call);
    }

    @PluginMethod
    public void memorySignals(PluginCall call) {
        invoke("memorySignals", call);
    }

    @PluginMethod
    public void mailImapStatus(PluginCall call) {
        invoke("mailImapStatus", call);
    }

    @PluginMethod
    public void mailImapConnect(PluginCall call) {
        invoke("mailImapConnect", call);
    }

    @PluginMethod
    public void deviceRevokeSelf(PluginCall call) {
        invoke("deviceRevokeSelf", call);
    }

    @PluginMethod
    public void setSecureWindow(PluginCall call) {
        invoke("setSecureWindow", call);
    }

    @PluginMethod
    public void confirmAppLock(PluginCall call) {
        invoke("confirmAppLock", call);
    }
}
