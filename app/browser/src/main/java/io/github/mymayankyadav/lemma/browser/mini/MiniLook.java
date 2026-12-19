package io.github.mymayankyadav.lemma.browser.mini;

import android.content.Context;
import android.content.SharedPreferences;

/** The mini host follows the same chrome preference as the browser kit. */
final class MiniLook implements AutoCloseable {
    // Kept in sync with V12Look.KIT_PREFERENCES and V12Look.KIT_KEY in the app.
    static final String PREFERENCES = "lemma.browser.chrome";
    static final String KEY = "v12_look";

    private final SharedPreferences preferences;
    private final SharedPreferences.OnSharedPreferenceChangeListener listener;

    private MiniLook(Context context, Runnable onChange) {
        preferences = preferences(context);
        listener = (prefs, key) -> {
            if (key == null || KEY.equals(key)) onChange.run();
        };
        preferences.registerOnSharedPreferenceChangeListener(listener);
    }

    private static SharedPreferences preferences(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
    }

    static boolean enabled(Context context) {
        return preferences(context).getBoolean(KEY, false);
    }

    static MiniLook watch(Context context, Runnable onChange) {
        return new MiniLook(context, onChange);
    }

    @Override
    public void close() {
        preferences.unregisterOnSharedPreferenceChangeListener(listener);
    }
}
