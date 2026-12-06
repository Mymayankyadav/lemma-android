package io.github.mymayankyadav.lemma.lifedata;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import io.github.mymayankyadav.lemma.mail.ImscMailActivity;
import io.github.mymayankyadav.lemma.mail.ImscMailJob;
import io.github.mymayankyadav.lemma.mail.MailHost;
import io.github.mymayankyadav.lemma.mail.MailSession;
import org.json.JSONException;
import org.json.JSONObject;

public final class CanaryMailModule {
    private CanaryMailModule() {}

    public static void restore(Context context) {
        ImscMailJob.restore(context);
    }

    public static void onSessionChanged(Context context) {
        MailSession.changed();
        if (ImscMailJob.isConnected(context)) ImscMailJob.onAppOpened(context);
    }

    public static JSONObject status(Activity activity) throws JSONException {
        return new JSONObject().put("ok", true).put("connected", ImscMailJob.isConnected(activity));
    }

    public static JSONObject connect(Activity activity, JSONObject args) throws JSONException {
        if (!matchesEndpoint(args)) return failure("invalid_request");
        if (!(activity.getApplication() instanceof MailHost host)) return failure("unsupported");
        String owner = host.mailOwnerId();
        if (owner == null) return failure("sign_in_required");
        activity.startActivity(settingsIntent(activity, owner));
        return new JSONObject().put("ok", true);
    }

    static Intent settingsIntent(Activity activity, String owner) {
        return new Intent(activity, ImscMailActivity.class).putExtra(ImscMailActivity.EXTRA_OWNER, owner);
    }

    static boolean matchesEndpoint(JSONObject args) {
        MailHost.Server endpoint = CanaryMailHost.IMSC_SERVER;
        return args != null && args.length() == 3
            && args.opt("host") instanceof String host && endpoint.hostname().equalsIgnoreCase(host)
            && args.opt("port") instanceof Number port && port.doubleValue() == endpoint.port()
            && args.opt("user") instanceof String user && !user.trim().isEmpty();
    }

    private static JSONObject failure(String error) throws JSONException {
        return new JSONObject().put("ok", false).put("error", error);
    }
}
