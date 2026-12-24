package io.github.mymayankyadav.lemma.browser;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserLayer;
import java.util.function.Consumer;
import org.json.JSONObject;

/** The Community distribution has no browser Kit. */
public final class RunningHost {
    private RunningHost() {}
    public static void install(android.app.Application application) {}
    public static void workspaceClosed() {}
    public static void receive(Activity activity, Intent intent) {}
    public static void attach(Activity activity, MiniBrowserLayer layer, Consumer<JSONObject> seat, Bundle saved) {}
    public static void save(Bundle state) {}
}
