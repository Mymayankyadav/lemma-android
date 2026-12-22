package io.github.mymayankyadav.lemma.browser;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/**
 * The way in for links, the Browser shortcut and other apps. It has no screen: it checks the request, passes only the
 * address on, and closes. The browser window decides which profile opens the address.
 */
public final class BrowserEntrance extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState == null && BrowserEntry.isAvailable(this)) {
            Intent launch = getIntent();
            enter(launch.getAction(), launch.getDataString());
        }
        finish();
    }

    private void enter(String action, String data) {
        BrowserIntent request = BrowserIntent.parse(action, data);
        if (request == null) return;
        if (request.address() == null) {
            BrowserEntry.open(this, null);
            return;
        }
        // A VIEW without anything else of the caller: for the window this is another app's link.
        Intent link = new Intent(Intent.ACTION_VIEW, Uri.parse(request.address()));
        BrowserEntry.start(this, BrowserRequest.keep(this, link, false));
    }
}
