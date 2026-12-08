package io.github.mymayankyadav.lemma.bridge;

import android.app.Activity;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import com.getcapacitor.annotation.CapacitorPlugin;
import io.github.mymayankyadav.lemma.AndroidAppSecurity;
import io.github.mymayankyadav.lemma.R;
import io.github.mymayankyadav.lemma.WorkspaceBridgeAccess;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.JSONException;
import org.json.JSONObject;

/** Capacitor entry point for the Life extension of the workspace port. */
@CapacitorPlugin(name = "LemmaLife")
public final class LifeBridgePlugin extends LifeBridgeFacade {
    private LifeBridge lifeBridge;
    private LifeBridge.Host boundHost;
    private boolean destroyed;

    /** The workspace activity exposes a stable native host to Capacitor's plugin and UI threads. */
    public interface HostProvider {
        LifeBridge.Host lifeBridgeHost();
    }

    @Override
    protected void invoke(String wireName, PluginCall call) {
        if (isSiteAccessMethod(wireName)) {
            // Settings shares the workspace gate and private Canary provider with the installed façade.
            super.invoke(wireName, call);
            return;
        }
        LifeBridge.Method method = LifeBridge.Method.fromWireName(wireName);
        if (method == null || method.usesBrowserSearchFacade()) {
            super.invoke(wireName, call);
            return;
        }
        AtomicBoolean replied = new AtomicBoolean();
        Consumer<JSONObject> complete = result -> {
            if (replied.compareAndSet(false, true)) resolve(method, call, result);
        };
        Runnable unavailable = () -> complete.accept(method.failure("unavailable"));
        try {
            Activity activity = getActivity();
            if (activity == null) {
                complete.accept(method.failure("unsupported"));
                return;
            }
            // A setSession call can run on Capacitor's plugin thread while the UI queue waits.
            LifeBridge.Host host = hostFor(activity);
            LifeBridge.OwnerSession owner = host == null ? null : host.currentOwner();
            onUiThread(activity, () -> {
                if (!isWorkspaceActive(activity)) {
                    complete.accept(method.failure("unsupported"));
                    return;
                }
                WorkspaceBridgeAccess.checkMessageListener(getBridge(), present -> {
                    try {
                        if (!present || !isWorkspaceActive(activity)) {
                            complete.accept(method.failure("unsupported"));
                            return;
                        }
                        if (hostFor(activity) != host) {
                            complete.accept(method.failure("state_changed"));
                            return;
                        }
                        LifeBridge bound = bridgeFor(activity, host);
                        bound.dispatch(method, call.getData(), owner, result -> onUiThread(activity, () -> {
                            boolean current = isWorkspaceActive(activity) && hostFor(activity) == host
                                && Objects.equals(owner, bound.ownerForCall());
                            complete.accept(current ? result : method.failure("state_changed"));
                        }, unavailable));
                    } catch (RuntimeException ignored) {
                        unavailable.run();
                    }
                });
            }, unavailable);
        } catch (RuntimeException ignored) {
            unavailable.run();
        }
    }

    private static void onUiThread(Activity activity, Runnable action, Runnable unavailable) {
        try {
            activity.runOnUiThread(() -> {
                try {
                    action.run();
                } catch (RuntimeException ignored) {
                    unavailable.run();
                }
            });
        } catch (RuntimeException ignored) {
            unavailable.run();
        }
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
        LifeBridge.AppSecurity appSecurity = new LifeBridge.AppSecurity() {
            @Override
            public void setSecureWindow(boolean setting, Consumer<Boolean> complete) {
                AndroidAppSecurity.setSecureWindow(activity, setting, complete);
            }

            @Override
            public void confirmAppLock(Consumer<Boolean> complete) {
                AndroidAppSecurity.confirmAppLock(activity, complete);
            }
        };
        lifeBridge = new LifeBridge(host, rules, new AndroidNotificationAccess(activity), appSecurity, enabled);
        boundHost = supplied;
        return lifeBridge;
    }

    private boolean isWorkspaceActive(Activity activity) {
        return !destroyed && getActivity() == activity
            && WorkspaceBridgeAccess.isWorkspaceActive(activity, getBridge());
    }

    private static void resolve(LifeBridge.Method method, PluginCall call, JSONObject result) {
        try {
            call.resolve(JSObject.fromJSONObject(result));
        } catch (JSONException invalid) {
            String field = method.securityResultField();
            JSObject failure = field == null ? new JSObject().put("ok", false).put("error", "unavailable")
                : new JSObject().put(field, false);
            call.resolve(failure);
        }
    }

    @Override
    protected void handleOnDestroy() {
        destroyed = true;
        try {
            if (lifeBridge != null) lifeBridge.cancel();
        } finally {
            super.handleOnDestroy();
        }
    }
}
