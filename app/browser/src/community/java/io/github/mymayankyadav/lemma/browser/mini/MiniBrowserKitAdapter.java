package io.github.mymayankyadav.lemma.browser.mini;

import android.app.Activity;

/** Community has no Kit runtime. */
public final class MiniBrowserKitAdapter {
    private MiniBrowserKitAdapter() {}

    public static void prepare(Activity activity, Runnable ready) {}

    public static MiniBrowserKit create(Activity activity, MiniBrowserKit.Host host) {
        return null;
    }
}
