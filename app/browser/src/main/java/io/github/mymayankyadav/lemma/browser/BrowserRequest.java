package io.github.mymayankyadav.lemma.browser;

import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A request on its way to the browser window. It waits in this process under a key for one use. Android keeps the
 * Intent of a start for the task and for Recents, and that Intent holds the key only.
 */
final class BrowserRequest {
    static final String KEY = "io.github.mymayankyadav.lemma.browser.REQUEST";
    static final int LIMIT = 8;
    private static final Map<Binder, BrowserRequest> WAITING = new LinkedHashMap<>();

    final Intent intent;
    /** A window that was not the browser's one window passed it on already. The next window keeps it. */
    final boolean passedOn;

    private BrowserRequest(Intent intent, boolean passedOn) {
        this.intent = intent;
        this.passedOn = passedOn;
    }

    /** The Intent for the browser window. It says nothing about the request. */
    static synchronized Intent keep(Context context, Intent request, boolean passedOn) {
        if (WAITING.size() == LIMIT) WAITING.remove(WAITING.keySet().iterator().next());
        Binder key = new Binder();
        WAITING.put(key, new BrowserRequest(request, passedOn));
        Bundle extras = new Bundle();
        extras.putBinder(KEY, key);
        return new Intent(context, BrowserActivity.class).setAction(Intent.ACTION_MAIN).putExtras(extras)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    /** Null when the Intent is a request itself. Only this process can hold a key: any other Binder arrives as a proxy. */
    static BrowserRequest take(Intent launch) {
        IBinder key = key(launch);
        if (!(key instanceof Binder)) return null;
        synchronized (BrowserRequest.class) {
            return WAITING.remove(key);
        }
    }

    private static IBinder key(Intent launch) {
        try {
            if (launch == null || !Intent.ACTION_MAIN.equals(launch.getAction()) || launch.getData() != null) return null;
            Bundle extras = launch.getExtras();
            return extras != null && extras.size() == 1 ? extras.getBinder(KEY) : null;
        } catch (RuntimeException malformed) {
            return null;
        }
    }
}
