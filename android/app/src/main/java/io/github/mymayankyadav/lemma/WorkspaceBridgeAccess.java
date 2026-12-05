package io.github.mymayankyadav.lemma;

import android.app.Activity;
import androidx.annotation.MainThread;
import com.getcapacitor.Bridge;
import java.net.URI;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Checks that sensitive native calls have the origin-bound, main-frame workspace transport. */
public final class WorkspaceBridgeAccess {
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

    private WorkspaceBridgeAccess() {}

    /** Bind the app session before going to the UI queue and provide a check for asynchronous replies. */
    public static void withCurrentSession(Bridge bridge, BiConsumer<Activity, BooleanSupplier> operation,
            Consumer<String> refuse) {
        try {
            Activity activity = bridge == null ? null : bridge.getActivity();
            if (activity == null) {
                refuse.accept("unsupported");
                return;
            }
            OwnerSession owner = currentOwner(activity);
            BooleanSupplier current = () -> isCurrent(activity, bridge, owner);
            activity.runOnUiThread(() -> {
                if (!isWorkspaceActive(activity, bridge)) {
                    refuse.accept("unsupported");
                    return;
                }
                checkMessageListener(bridge, present -> {
                    try {
                        if (!present) refuse.accept("unsupported");
                        else if (!current.getAsBoolean()) refuse.accept("state_changed");
                        else operation.accept(activity, current);
                    } catch (RuntimeException unavailable) {
                        refuse.accept("unavailable");
                    }
                });
            });
        } catch (RuntimeException unavailable) {
            refuse.accept("unavailable");
        }
    }

    private record OwnerSession(String owner, String session) {}

    private static OwnerSession currentOwner(Activity activity) {
        SessionStore.Session session = SessionStore.load(activity);
        return session == null ? null : new OwnerSession(session.ownerId, session.authSessionId());
    }

    @MainThread
    private static boolean isCurrent(Activity activity, Bridge bridge, OwnerSession owner) {
        try {
            return isWorkspaceActive(activity, bridge) && Objects.equals(owner, currentOwner(activity));
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    @MainThread
    public static boolean isWorkspaceActive(Activity activity, Bridge bridge) {
        try {
            if (activity == null || bridge == null || activity != bridge.getActivity() || activity.isFinishing()
                    || activity.isDestroyed() || bridge.getConfig().isUsingLegacyBridge()) return false;
            var origins = bridge.getAllowedOriginRules();
            return origins.size() == 1 && origins.contains(WORKSPACE_ORIGIN)
                && isWorkspaceUrl(bridge.getWebView().getUrl());
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    @MainThread
    public static void checkMessageListener(Bridge bridge, Consumer<Boolean> completion) {
        try {
            bridge.getWebView().evaluateJavascript(MESSAGE_LISTENER_PRESENT,
                present -> completion.accept("true".equals(present)));
        } catch (RuntimeException unavailable) {
            completion.accept(false);
        }
    }

    public static boolean isWorkspaceUrl(String value) {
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
}
