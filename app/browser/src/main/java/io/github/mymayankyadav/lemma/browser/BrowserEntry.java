package io.github.mymayankyadav.lemma.browser;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

/** Shared browser entry points for the app and the browser activity. */
public final class BrowserEntry {
    private BrowserEntry() {}

    public static boolean isAvailable(Context context) {
        return context.getResources().getBoolean(R.bool.lemma_browser_enabled);
    }

    public static boolean isWebAddress(String url) {
        return BrowserIntent.webAddress(url) != null;
    }

    public static boolean open(Context context, String url) {
        if (!isAvailable(context)) return false;

        Intent intent = new Intent(context, BrowserActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (url == null) {
            intent.setAction(Intent.ACTION_MAIN);
        } else {
            String address = BrowserIntent.webAddress(url);
            if (address == null) return false;
            intent.setAction(Intent.ACTION_VIEW);
            intent.setData(Uri.parse(address));
        }

        try {
            context.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException unavailable) {
            return false;
        }
    }
}
