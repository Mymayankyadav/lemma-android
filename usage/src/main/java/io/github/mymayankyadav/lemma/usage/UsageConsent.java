package io.github.mymayankyadav.lemma.usage;

import android.content.Context;
import android.content.SharedPreferences;
import java.time.LocalDate;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

final class UsageConsent {
    private static final String ENABLED_PREFIX = "enabled.";
    private static final Object CONSENT_LOCK = new Object();

    private final SharedPreferences prefs;
    private final String owner;

    UsageConsent(Context context, String owner) {
        this(preferences(context), owner);
    }

    UsageConsent(SharedPreferences prefs, String owner) {
        this.prefs = prefs;
        this.owner = owner;
    }

    boolean enabled() {
        return epoch() != null;
    }

    static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("lemma.usage.consent", Context.MODE_PRIVATE);
    }

    static boolean hasAnyOptIn(SharedPreferences preferences) {
        return preferences.getAll().keySet().stream().anyMatch(key -> key.startsWith(ENABLED_PREFIX));
    }

    String epoch() {
        return prefs.getString(ENABLED_PREFIX + owner, null);
    }

    void setEnabled(boolean enabled, LocalDate today) {
        synchronized (CONSENT_LOCK) {
            SharedPreferences.Editor edit = prefs.edit();
            if (enabled) {
                edit.putString(ENABLED_PREFIX + owner, UUID.randomUUID().toString());
                edit.putString("nextDay." + owner, today.minusDays(1).toString());
            } else {
                edit.remove(ENABLED_PREFIX + owner).remove("nextDay." + owner);
            }
            edit.apply();
        }
    }

    UsageSync.Cursor cursor(String epoch) {
        return new UsageSync.Cursor() {
            @Override public LocalDate nextDay() {
                String day = prefs.getString("nextDay." + owner, null);
                return epoch.equals(epoch()) && day != null ? LocalDate.parse(day) : null;
            }

            @Override public boolean acknowledge(LocalDate expected, LocalDate next) {
                synchronized (CONSENT_LOCK) {
                    if (!expected.equals(nextDay())) return false;
                    return prefs.edit().putString("nextDay." + owner, next.toString()).commit();
                }
            }
        };
    }

    Set<String> apps() {
        return new HashSet<>(prefs.getStringSet("apps." + owner, Collections.emptySet()));
    }

    void setApps(Set<String> apps) {
        prefs.edit().putStringSet("apps." + owner, new HashSet<>(apps)).apply();
    }
}
