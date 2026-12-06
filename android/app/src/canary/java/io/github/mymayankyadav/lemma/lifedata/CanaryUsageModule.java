package io.github.mymayankyadav.lemma.lifedata;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import io.github.mymayankyadav.lemma.usage.ScreenTimeSettingsActivity;
import io.github.mymayankyadav.lemma.usage.UsageHost;
import io.github.mymayankyadav.lemma.usage.UsageSettings;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Screen-time operations available to the Canary Life bridge. */
public final class CanaryUsageModule {
    private CanaryUsageModule() {}

    public static boolean supported() {
        return UsageSettings.supported();
    }

    public static String permission(Context context) {
        String owner = owner(context);
        if (!supported() || owner == null) return "not-needed";
        UsageSettings settings = new UsageSettings(context, owner);
        if (!settings.enabled()) return "not-asked";
        return settings.access() ? "granted" : "denied";
    }

    public static void restore(Context context) {
        UsageSettings.restore(context);
    }

    public static void onSessionChanged(Context context) {
        String owner = owner(context);
        if (supported() && owner != null) new UsageSettings(context, owner).schedulePendingSync(context);
    }

    public static JSONObject status(Activity activity) throws JSONException {
        if (!supported()) return failure("unsupported");
        String owner = owner(activity);
        if (owner == null) return failure("sign_in_required");
        UsageSettings settings = new UsageSettings(activity, owner);
        boolean access = settings.access();
        JSONArray apps = new JSONArray(new TreeSet<>(settings.apps()));
        if (!owner.equals(owner(activity))) return failure("state_changed");
        return success().put("access", access).put("apps", apps);
    }

    public static JSONObject request(Activity activity, JSONObject arguments) throws JSONException {
        if (!supported()) return failure("unsupported");
        if (arguments == null || arguments.length() != 0) return failure("invalid_request");
        String owner = owner(activity);
        if (owner == null) return failure("sign_in_required");
        try {
            activity.startActivity(ScreenTimeSettingsActivity.forOwner(activity, owner));
            return success();
        } catch (ActivityNotFoundException unavailable) {
            return failure("unavailable");
        }
    }

    public static JSONObject set(Activity activity, JSONObject arguments) throws JSONException {
        if (!supported()) return failure("unsupported");
        if (arguments == null || arguments.length() != 1
                || !(arguments.opt("apps") instanceof JSONArray values) || values.length() > UsageSettings.MAX_APPS) {
            return failure("invalid_request");
        }
        Set<String> apps = new HashSet<>();
        for (int index = 0; index < values.length(); index++) {
            if (!(values.opt(index) instanceof String app)) return failure("invalid_request");
            apps.add(app);
        }
        String owner = owner(activity);
        if (owner == null) return failure("sign_in_required");
        UsageSettings settings = new UsageSettings(activity, owner);
        if (!owner.equals(owner(activity))) return failure("state_changed");
        return settings.setApps(apps) ? success() : failure("invalid_request");
    }

    private static String owner(Context context) {
        return context.getApplicationContext() instanceof UsageHost host ? host.usageOwnerId() : null;
    }

    private static JSONObject success() throws JSONException {
        return new JSONObject().put("ok", true);
    }

    private static JSONObject failure(String error) throws JSONException {
        return new JSONObject().put("ok", false).put("error", error);
    }
}
