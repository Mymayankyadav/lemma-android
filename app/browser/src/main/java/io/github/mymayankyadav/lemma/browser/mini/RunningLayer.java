package io.github.mymayankyadav.lemma.browser.mini;

import android.view.View;
import org.json.JSONObject;

/** Optional page control hosted between the workspace and the existing mini-browser. */
public interface RunningLayer extends AutoCloseable {
    View view();
    void frame(JSONObject bounds);
    boolean back();
    @Override void close();
}
