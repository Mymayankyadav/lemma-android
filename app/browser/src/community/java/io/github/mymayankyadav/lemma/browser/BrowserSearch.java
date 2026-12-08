package io.github.mymayankyadav.lemma.browser;

import android.content.Context;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Community does not include the native browser runtime. */
public final class BrowserSearch {
    private BrowserSearch() {}

    public static boolean isAvailable(Context context) { return false; }

    public static boolean isAvailable(Context context, String method) { return false; }

    public static void searchLocal(Context context, String q, int limit, BooleanSupplier current, Consumer<JSONObject> reply) {
        refuse(reply);
    }

    public static void suggest(Context context, String q, BooleanSupplier current, Consumer<JSONObject> reply) {
        refuse(reply);
    }

    public static void openSettings(Context context, BooleanSupplier current, Consumer<JSONObject> reply) {
        refuse(reply);
    }

    public static void openTab(Context context, String url, boolean background, BooleanSupplier current, Consumer<JSONObject> reply) {
        refuse(reply);
    }

    static void openAskHandoff(Context context, String text, byte[] sanitizedJpeg,
            BooleanSupplier current, Consumer<Boolean> delivered) {
        delivered.accept(false);
    }

    private static void refuse(Consumer<JSONObject> reply) {
        try {
            reply.accept(new JSONObject().put("ok", false).put("error", "unsupported"));
        } catch (JSONException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
