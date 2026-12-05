package io.github.mymayankyadav.lemma.bridge;

import android.app.Activity;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import io.github.mymayankyadav.lemma.R;
import java.net.URI;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.JSONException;
import org.json.JSONObject;

/** Capacitor entry point for the Life extension of the workspace port. */
@CapacitorPlugin(name = "LemmaLife")
public final class LifeBridgePlugin extends Plugin {
    private static final String WORKSPACE_ORIGIN = "https://localhost";
    // Capacitor can fall back to an unscoped JavascriptInterface even with legacy mode off.
    // Only the frame-bound WebMessageListener transport exposes these event methods.
    private static final String MESSAGE_LISTENER_PRESENT = """
        (() => {
          const channel = window.androidBridge;
          return window.top === window && !!channel
            && typeof channel.addEventListener === 'function'
            && typeof channel.removeEventListener === 'function';
        })()
        """;
    private LifeBridge lifeBridge;
    private LifeBridge.Host boundHost;
    private boolean destroyed;

    /** The workspace activity exposes a stable native host to Capacitor's plugin and UI threads. */
    public interface HostProvider {
        LifeBridge.Host lifeBridgeHost();
    }

    private void invoke(LifeBridge.Method method, PluginCall call) {
        Activity activity = getActivity();
        if (activity == null) {
            resolve(call, LifeBridge.failure("unsupported"));
            return;
        }
        final LifeBridge.Host host;
        final LifeBridge.OwnerSession owner;
        try {
            // A setSession call can run on Capacitor's plugin thread while the UI queue waits.
            host = hostFor(activity);
            owner = host == null ? null : host.currentOwner();
        } catch (RuntimeException unavailable) {
            resolve(call, LifeBridge.failure("unavailable"));
            return;
        }
        activity.runOnUiThread(() -> {
            AtomicBoolean replied = new AtomicBoolean();
            Consumer<JSONObject> complete = result -> {
                if (replied.compareAndSet(false, true)) resolve(call, result);
            };
            try {
                if (!isWorkspaceActive(activity)) {
                    complete.accept(LifeBridge.failure("unsupported"));
                    return;
                }
                getBridge().getWebView().evaluateJavascript(MESSAGE_LISTENER_PRESENT, present -> {
                    try {
                        if (!"true".equals(present) || !isWorkspaceActive(activity)) {
                            complete.accept(LifeBridge.failure("unsupported"));
                            return;
                        }
                        if (hostFor(activity) != host) {
                            complete.accept(LifeBridge.failure("state_changed"));
                            return;
                        }
                        LifeBridge bound = bridgeFor(activity, host);
                        bound.dispatch(method, call.getData(), owner, result -> activity.runOnUiThread(() -> {
                            boolean current = isWorkspaceActive(activity) && hostFor(activity) == host
                                && Objects.equals(owner, bound.ownerForCall());
                            complete.accept(current ? result : LifeBridge.failure("state_changed"));
                        }));
                    } catch (RuntimeException unavailable) {
                        complete.accept(LifeBridge.failure("unavailable"));
                    }
                });
            } catch (RuntimeException unavailable) {
                complete.accept(LifeBridge.failure("unavailable"));
            }
        });
    }

    private static LifeBridge.Host hostFor(Activity activity) {
        return activity instanceof HostProvider provider ? provider.lifeBridgeHost() : null;
    }

    private LifeBridge bridgeFor(Activity activity, LifeBridge.Host supplied) {
        if (lifeBridge != null && boundHost == supplied) return lifeBridge;
        if (lifeBridge != null) lifeBridge.cancel();
        LifeBridge.Host host = supplied == null ? () -> null : supplied;
        BooleanSupplier enabled = () -> supplied != null && activity.getResources().getBoolean(R.bool.lemma_life_enabled)
            && isWorkspaceActive(activity) && hostFor(activity) == supplied;
        RulesBridge.Store store = host.rulesStore();
        RulesBridge rules = store == null ? null : new RulesBridge(store, new AndroidRulesSigner(activity, enabled));
        lifeBridge = new LifeBridge(host, rules, new AndroidNotificationAccess(activity), enabled);
        boundHost = supplied;
        return lifeBridge;
    }

    private boolean isWorkspaceActive(Activity activity) {
        if (destroyed || activity.isFinishing() || activity.isDestroyed() || getActivity() != activity
                || getBridge().getConfig().isUsingLegacyBridge()) return false;
        var origins = getBridge().getAllowedOriginRules();
        return origins.size() == 1 && origins.contains(WORKSPACE_ORIGIN)
            && isWorkspaceUrl(getBridge().getWebView().getUrl());
    }

    static boolean isWorkspaceUrl(String value) {
        if (value == null) return false;
        try {
            URI uri = URI.create(value).normalize();
            String path = uri.getPath();
            return "https".equals(uri.getScheme()) && "localhost".equals(uri.getHost())
                && (uri.getPort() == -1 || uri.getPort() == 443) && uri.getUserInfo() == null
                && path != null && path.startsWith("/lemma/") && !path.contains("/../") && !path.endsWith("/..");
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static void resolve(PluginCall call, JSONObject result) {
        try {
            call.resolve(JSObject.fromJSONObject(result));
        } catch (JSONException invalid) {
            call.resolve(new JSObject().put("ok", false).put("error", "unavailable"));
        }
    }

    @Override
    protected void handleOnDestroy() {
        destroyed = true;
        if (lifeBridge != null) lifeBridge.cancel();
        super.handleOnDestroy();
    }

    @PluginMethod
    public void lifeCapabilities(PluginCall call) {
        invoke(LifeBridge.Method.LIFE_CAPABILITIES, call);
    }

    @PluginMethod
    public void browserOpen(PluginCall call) {
        invoke(LifeBridge.Method.BROWSER_OPEN, call);
    }

    @PluginMethod
    public void browserDrive(PluginCall call) {
        invoke(LifeBridge.Method.BROWSER_DRIVE, call);
    }

    @PluginMethod
    public void browserWatch(PluginCall call) {
        invoke(LifeBridge.Method.BROWSER_WATCH, call);
    }

    @PluginMethod
    public void browserSessions(PluginCall call) {
        invoke(LifeBridge.Method.BROWSER_SESSIONS, call);
    }

    @PluginMethod
    public void browserStop(PluginCall call) {
        invoke(LifeBridge.Method.BROWSER_STOP, call);
    }

    @PluginMethod
    public void siteConnect(PluginCall call) {
        invoke(LifeBridge.Method.SITE_CONNECT, call);
    }

    @PluginMethod
    public void siteForget(PluginCall call) {
        invoke(LifeBridge.Method.SITE_FORGET, call);
    }

    @PluginMethod
    public void siteStatus(PluginCall call) {
        invoke(LifeBridge.Method.SITE_STATUS, call);
    }

    @PluginMethod
    public void rulesGet(PluginCall call) {
        invoke(LifeBridge.Method.RULES_GET, call);
    }

    @PluginMethod
    public void rulesSet(PluginCall call) {
        invoke(LifeBridge.Method.RULES_SET, call);
    }

    @PluginMethod
    public void lookupWindowStart(PluginCall call) {
        invoke(LifeBridge.Method.LOOKUP_WINDOW_START, call);
    }

    @PluginMethod
    public void lookupStop(PluginCall call) {
        invoke(LifeBridge.Method.LOOKUP_STOP, call);
    }

    @PluginMethod
    public void lookupStatus(PluginCall call) {
        invoke(LifeBridge.Method.LOOKUP_STATUS, call);
    }

    @PluginMethod
    public void approvalsPending(PluginCall call) {
        invoke(LifeBridge.Method.APPROVALS_PENDING, call);
    }

    @PluginMethod
    public void approvalDecide(PluginCall call) {
        invoke(LifeBridge.Method.APPROVAL_DECIDE, call);
    }

    @PluginMethod
    public void intakeSettings(PluginCall call) {
        invoke(LifeBridge.Method.INTAKE_SETTINGS, call);
    }

    @PluginMethod
    public void intakeSet(PluginCall call) {
        invoke(LifeBridge.Method.INTAKE_SET, call);
    }

    @PluginMethod
    public void openNotificationAccess(PluginCall call) {
        invoke(LifeBridge.Method.OPEN_NOTIFICATION_ACCESS, call);
    }

    @PluginMethod
    public void openRestrictedSettingsHelp(PluginCall call) {
        invoke(LifeBridge.Method.OPEN_RESTRICTED_SETTINGS_HELP, call);
    }

    @PluginMethod
    public void healthStatus(PluginCall call) {
        invoke(LifeBridge.Method.HEALTH_STATUS, call);
    }

    @PluginMethod
    public void healthRequest(PluginCall call) {
        invoke(LifeBridge.Method.HEALTH_REQUEST, call);
    }

    @PluginMethod
    public void usageStatus(PluginCall call) {
        invoke(LifeBridge.Method.USAGE_STATUS, call);
    }

    @PluginMethod
    public void openUsageAccess(PluginCall call) {
        invoke(LifeBridge.Method.OPEN_USAGE_ACCESS, call);
    }

    @PluginMethod
    public void usageSet(PluginCall call) {
        invoke(LifeBridge.Method.USAGE_SET, call);
    }

    @PluginMethod
    public void memorySignals(PluginCall call) {
        invoke(LifeBridge.Method.MEMORY_SIGNALS, call);
    }

    @PluginMethod
    public void mailImapStatus(PluginCall call) {
        invoke(LifeBridge.Method.MAIL_IMAP_STATUS, call);
    }

    @PluginMethod
    public void mailImapConnect(PluginCall call) {
        invoke(LifeBridge.Method.MAIL_IMAP_CONNECT, call);
    }

    @PluginMethod
    public void deviceRevokeSelf(PluginCall call) {
        invoke(LifeBridge.Method.DEVICE_REVOKE_SELF, call);
    }
}
