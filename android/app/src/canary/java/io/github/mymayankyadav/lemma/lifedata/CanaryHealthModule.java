package io.github.mymayankyadav.lemma.lifedata;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import io.github.mymayankyadav.lemma.health.DailyHealthJob;
import io.github.mymayankyadav.lemma.health.HealthHost;
import io.github.mymayankyadav.lemma.health.HealthSettings;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Canary's Health Connect settings, permission status and job hooks. */
public final class CanaryHealthModule {
    private static final ExecutorService PERMISSIONS = Executors.newSingleThreadExecutor();

    private CanaryHealthModule() {}

    public static void restore(Context context) {
        DailyHealthJob.restore(context);
    }

    public static void onSessionChanged(Context context) {
        DailyHealthJob.onSessionChanged(context);
    }

    public static void status(Activity activity, BooleanSupplier current, Consumer<JSONObject> reply) {
        dispatch(activity, false, current, reply);
    }

    public static void request(Activity activity, JSONObject args, BooleanSupplier current, Consumer<JSONObject> reply) {
        if (!validRequest(args)) {
            reply.accept(failure("invalid_request"));
            return;
        }
        // Permission requests follow separate taps in the native, account-bound Health settings.
        dispatch(activity, true, current, reply);
    }

    private static void dispatch(Activity activity, boolean openSettings, BooleanSupplier current,
            Consumer<JSONObject> reply) {
        if (!current.getAsBoolean()) {
            reply.accept(failure("state_changed"));
            return;
        }
        if (!(activity.getApplication() instanceof HealthHost host)) {
            reply.accept(failure("unsupported"));
            return;
        }
        String owner = host.healthOwnerId();
        if (owner == null) {
            reply.accept(failure("sign_in_required"));
            return;
        }
        if (openSettings) {
            if (!current.getAsBoolean() || !owner.equals(host.healthOwnerId())) {
                reply.accept(failure("state_changed"));
                return;
            }
            try {
                activity.startActivity(HealthSettings.intent(activity, owner));
            } catch (ActivityNotFoundException | SecurityException unavailable) {
                reply.accept(failure("unavailable"));
                return;
            }
        }
        PERMISSIONS.execute(() -> {
            JSONObject status = readStatus(activity.getApplicationContext(), host, owner);
            activity.runOnUiThread(() -> reply.accept(current.getAsBoolean() && owner.equals(host.healthOwnerId())
                ? status : failure("state_changed")));
        });
    }

    private static JSONObject readStatus(Context context, HealthHost host, String owner) {
        if (!owner.equals(host.healthOwnerId())) return failure("state_changed");
        try {
            return statusResult(HealthSettings.status(context, owner));
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return failure("unavailable");
        } catch (IOException | JSONException | RuntimeException unavailable) {
            return failure("unavailable");
        }
    }

    static JSONObject statusResult(HealthSettings.Status status) throws JSONException {
        String permission = "not-needed";
        if (status.available()) {
            if (!status.enabled()) permission = "not-asked";
            else permission = status.types().size() == 3 ? "granted" : "denied";
        }
        return new JSONObject().put("ok", true).put("available", status.available()).put("permission", permission)
            .put("types", new JSONArray(status.types())).put("background", status.background())
            .put("history", status.history());
    }

    static boolean validRequest(JSONObject args) {
        if (args == null || args.length() != 3 || !(args.opt("types") instanceof JSONArray types)
                || !(args.opt("background") instanceof Boolean) || !(args.opt("history") instanceof Boolean)) return false;
        for (int i = 0; i < types.length(); i++) {
            Object type = types.opt(i);
            if (!("sleep".equals(type) || "steps".equals(type) || "exercise".equals(type))) return false;
        }
        return true;
    }

    private static JSONObject failure(String reason) {
        try {
            return new JSONObject().put("ok", false).put("error", reason);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
