package io.github.mymayankyadav.lemma.browser;

import android.app.Activity;
import java.io.ByteArrayInputStream;
import org.lemma.browser.shell.features.BrowserDownloads;
import org.lemma.browser.shell.features.OwnerInteraction;
import org.mozilla.geckoview.WebResponse;

/** Test-only source of a synthetic, already received PNG. No network or exception to Private HTTPS. */
final class A37PrivateDownload {
    private A37PrivateDownload() {}

    static void offer(Activity activity, String name, byte[] image) {
        var response = new WebResponse.Builder("https://example.org/" + name)
                .statusCode(200).header("Content-Type", "image/png")
                .header("Content-Length", Integer.toString(image.length))
                .body(new ByteArrayInputStream(image)).build();
        var owner = new OwnerInteraction(true, activity::hasWindowFocus);
        new BrowserDownloads(activity, owner, true, ignored -> null, null).offer(response, null);
    }
}
