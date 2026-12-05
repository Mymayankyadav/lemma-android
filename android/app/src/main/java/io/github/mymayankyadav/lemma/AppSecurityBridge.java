package io.github.mymayankyadav.lemma;

import android.app.Activity;
import com.getcapacitor.Bridge;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Validates security requests and keeps the reply bound to the originating workspace. */
public final class AppSecurityBridge {
    private AppSecurityBridge() {}

    public static void setSecureWindow(Bridge bridge, PluginCall call) {
        Boolean enabled = AndroidAppSecurity.readSecureWindowRequest(call.getData());
        if (enabled == null) {
            call.resolve(new JSObject().put("ok", false));
            return;
        }
        invoke(bridge, call, "ok", (activity, reply) -> AndroidAppSecurity.setSecureWindow(activity, enabled, reply));
    }

    public static void confirmAppLock(Bridge bridge, PluginCall call) {
        if (!AndroidAppSecurity.isAppLockRequest(call.getData())) {
            call.resolve(new JSObject().put("authenticated", false));
            return;
        }
        invoke(bridge, call, "authenticated", AndroidAppSecurity::confirmAppLock);
    }

    private static void invoke(Bridge bridge, PluginCall call, String field,
            BiConsumer<Activity, Consumer<Boolean>> operation) {
        AtomicBoolean completed = new AtomicBoolean();
        Consumer<Boolean> reply = status -> {
            if (completed.compareAndSet(false, true)) call.resolve(new JSObject().put(field, status.booleanValue()));
        };
        WorkspaceBridgeAccess.withCurrentSession(bridge, (activity, current) -> operation.accept(activity,
            status -> reply.accept(status && current.getAsBoolean())), ignored -> reply.accept(false));
    }
}
