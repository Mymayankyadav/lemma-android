package io.github.mymayankyadav.lemma.browser;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

/** Decides whether a web link opens Private or Personal, and tells Lemma's own links from the links of other apps. */
final class BrowserLinks {
    /** The Kit's own setting: `BrowserChromePreferences.FILE_NAME` and `KEY_B49_PRIVATE_BY_DEFAULT` in lemma-browser. */
    static final String KIT_PREFERENCES = "lemma.browser.chrome";
    static final String KIT_KEY = "b49_private_by_default";
    static final long OWN_LINK_MS = 10_000;

    private static String own;
    private static long ownSince;

    private BrowserLinks() {}

    /**
     * With the switch on, a link from another app opens Private and a link on Lemma's own screens opens Personal.
     * Private tabs need Android 10. Without them, or with the switch off, every link opens Personal.
     */
    static boolean opensPrivate(boolean newTabsPrivate, int androidVersion, boolean fromLemma) {
        return newTabsPrivate && androidVersion >= Build.VERSION_CODES.Q && !fromLemma;
    }

    /** The owner's switch. A preview build may start with it on. Once the owner has used it, their choice stays. */
    static boolean newTabsPrivate(Context context) {
        return newTabsPrivate(context, BuildConfig.NEW_TABS_PRIVATE);
    }

    static boolean newTabsPrivate(Context context, boolean firstValue) {
        // Before Android 10 there is no switch, so there is nothing to read or to store.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false;
        SharedPreferences chrome = context.getSharedPreferences(KIT_PREFERENCES, Context.MODE_PRIVATE);
        // The Kit reads the same setting and knows no other default than off.
        if (firstValue && !chrome.contains(KIT_KEY)) chrome.edit().putBoolean(KIT_KEY, true).apply();
        return chrome.getBoolean(KIT_KEY, false);
    }

    /**
     * Keep a link of Lemma's own for the browser that starts next. It waits in this process only. No Intent carries it,
     * so another app can neither supply one nor read it, and Android keeps no record of the address.
     */
    static synchronized void keepOwn(String address, long now) {
        own = address;
        ownSince = now;
    }

    /** One use. A browser that starts much later must not open a link that the owner has forgotten. */
    static synchronized String takeOwn(long now) {
        String address = own;
        own = null;
        return address != null && now >= ownSince && now - ownSince < OWN_LINK_MS ? address : null;
    }
}
