package io.github.mymayankyadav.lemma.usage;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

final class UsageConsent {
    private final SharedPreferences prefs;
    private final String owner;

    UsageConsent(Context context, String owner) {
        prefs = context.getSharedPreferences("lemma.usage.consent", Context.MODE_PRIVATE);
        this.owner = owner;
    }

    boolean enabled() {
        return prefs.getBoolean("enabled." + owner, false);
    }

    void setEnabled(boolean enabled) {
        prefs.edit().putBoolean("enabled." + owner, enabled).apply();
    }

    Set<String> apps() {
        return new HashSet<>(prefs.getStringSet("apps." + owner, Collections.emptySet()));
    }

    void setApps(Set<String> apps) {
        prefs.edit().putStringSet("apps." + owner, new HashSet<>(apps)).apply();
    }
}
