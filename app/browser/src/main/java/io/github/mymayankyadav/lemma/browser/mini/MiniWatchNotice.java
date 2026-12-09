package io.github.mymayankyadav.lemma.browser.mini;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import java.util.UUID;

/** An explicit notification route. The request is read again from Life before any review. */
public final class MiniWatchNotice {
    private static final String REQUEST = "io.github.mymayankyadav.lemma.life.MINI_WATCH_ATTACH";

    private MiniWatchNotice() {}

    public static Intent intent(Context context, Class<? extends Activity> activity, UUID request) {
        String id = request.toString();
        return new Intent(context, activity).setAction(Intent.ACTION_MAIN)
                .addCategory(REQUEST + "." + id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(REQUEST, id);
    }

    public static UUID takeRequest(Intent intent) {
        if (intent == null || !Intent.ACTION_MAIN.equals(intent.getAction()) || intent.getData() != null) return null;
        try {
            String value = intent.getStringExtra(REQUEST);
            if (value == null || value.length() != 36) return null;
            intent.removeExtra(REQUEST);
            UUID request = UUID.fromString(value);
            intent.removeCategory(REQUEST + "." + value);
            return request.toString().equals(value) ? request : null;
        } catch (RuntimeException malformed) {
            return null;
        }
    }
}
