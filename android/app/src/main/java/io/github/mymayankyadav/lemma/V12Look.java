package io.github.mymayankyadav.lemma;

import android.content.Context;
import android.content.SharedPreferences;
import android.webkit.WebView;

/**
 * A28 · the native screens follow the app's look. Beta testing turns on the v12 look in the app (core `v12Look`,
 * OS-F7); the app keeps that choice in the WebView's storage, so the host reads it there and copies it for the browser
 * kit (B42 `BrowserChromePreferences.v12Look`) and for the native settings screens ({@link V12NativeBars}).
 */
final class V12Look {
    /** Core's Beta testing switch: `SURFACE_BETA_KEY` in core `src/app/surfaceBetaPreference.ts`, "1" when on. */
    static final String CORE_BETA_KEY = "lemma.v7.beta-testing";
    /** The browser kit's chrome settings (B42): `BrowserChromePreferences.FILE_NAME` and `KEY_V12_LOOK`. */
    static final String KIT_PREFERENCES = "lemma.browser.chrome";
    static final String KIT_KEY = "v12_look";
    static final String HOST_PREFERENCES = "lemma.v12";
    static final String HOST_KEY = "look";
    /** Answers "1" or "0" on the app's own page and "?" anywhere else (a blank page before the app has loaded). */
    static final String READ_SCRIPT = "(function(){if(location.origin!=='https://localhost')return '?';"
        + "try{return localStorage.getItem('" + CORE_BETA_KEY + "')==='1'?'1':'0'}catch(e){return '?'}})()";

    private V12Look() {}

    /** The JSON string {@link WebView#evaluateJavascript} returns for {@link #READ_SCRIPT}; null when it is unknown. */
    static Boolean fromScriptResult(String result) {
        if ("\"1\"".equals(result)) return Boolean.TRUE;
        if ("\"0\"".equals(result)) return Boolean.FALSE;
        return null;
    }

    static boolean enabled(Context context) {
        return context.getApplicationContext().getSharedPreferences(HOST_PREFERENCES, Context.MODE_PRIVATE)
            .getBoolean(HOST_KEY, false);
    }

    static void store(Context context, boolean enabled) {
        Context app = context.getApplicationContext();
        SharedPreferences host = app.getSharedPreferences(HOST_PREFERENCES, Context.MODE_PRIVATE);
        SharedPreferences kit = app.getSharedPreferences(KIT_PREFERENCES, Context.MODE_PRIVATE);
        if (host.contains(HOST_KEY) && host.getBoolean(HOST_KEY, false) == enabled
            && kit.contains(KIT_KEY) && kit.getBoolean(KIT_KEY, false) == enabled) return;
        host.edit().putBoolean(HOST_KEY, enabled).apply();
        // The kit redraws an open browser when this key changes.
        kit.edit().putBoolean(KIT_KEY, enabled).apply();
    }

    /** Read the app's choice from its page; an unknown answer keeps the last stored one. */
    static void read(WebView webView) {
        if (webView == null) return;
        Context context = webView.getContext().getApplicationContext();
        webView.evaluateJavascript(READ_SCRIPT, result -> {
            Boolean enabled = fromScriptResult(result);
            if (enabled != null) store(context, enabled);
        });
    }
}
