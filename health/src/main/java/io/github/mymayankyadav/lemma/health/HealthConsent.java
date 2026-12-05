package io.github.mymayankyadav.lemma.health;

import android.content.Context;
import android.content.SharedPreferences;

final class HealthConsent {
    private final SharedPreferences prefs;
    private final String owner;

    HealthConsent(Context context, String owner) {
        prefs = context.getSharedPreferences("lemma.health.consent", Context.MODE_PRIVATE);
        this.owner = owner;
    }

    boolean enabled() {
        return prefs.getBoolean("enabled." + owner, false);
    }

    boolean background() {
        return enabled() && prefs.getBoolean("background." + owner, false);
    }

    void setEnabled(boolean enabled) {
        SharedPreferences.Editor edit = prefs.edit().putBoolean("enabled." + owner, enabled);
        if (!enabled) edit.remove("background." + owner);
        edit.apply();
    }

    void setBackground(boolean enabled) {
        prefs.edit().putBoolean("background." + owner, enabled).apply();
    }
}
