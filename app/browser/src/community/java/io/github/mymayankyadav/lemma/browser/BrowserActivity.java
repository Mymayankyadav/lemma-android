package io.github.mymayankyadav.lemma.browser;

import android.app.Activity;
import android.os.Bundle;

/** The Community browser component closes immediately if Android creates it. */
public final class BrowserActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        finish();
    }
}
