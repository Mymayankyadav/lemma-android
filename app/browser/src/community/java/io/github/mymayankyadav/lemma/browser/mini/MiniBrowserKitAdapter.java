package io.github.mymayankyadav.lemma.browser.mini;

import android.app.Activity;
import java.util.function.Consumer;

/** Community has no Kit runtime. */
public final class MiniBrowserKitAdapter {
    private MiniBrowserKitAdapter() {}

    public static void prepare(Activity activity, Consumer<Boolean> ready) {
        ready.accept(false);
    }

    public static MiniBrowserKit create(Activity activity, MiniBrowserKit.Host host) {
        return null;
    }
}
