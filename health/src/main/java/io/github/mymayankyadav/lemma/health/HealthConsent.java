package io.github.mymayankyadav.lemma.health;

import android.content.Context;
import android.content.SharedPreferences;
import java.time.LocalDate;
import java.util.UUID;

final class HealthConsent {
    private static final String BACKGROUND_PREFIX = "background.";
    private static final String ENABLED_EPOCH_PREFIX = "enabledEpoch.";
    private static final Object CONSENT_LOCK = new Object();

    private final SharedPreferences prefs;
    private final String owner;

    HealthConsent(Context context, String owner) {
        this(preferences(context), owner);
    }

    HealthConsent(SharedPreferences prefs, String owner) {
        this.prefs = prefs;
        this.owner = owner;
    }

    boolean enabled() {
        return enabledEpoch() != null;
    }

    String enabledEpoch() {
        synchronized (CONSENT_LOCK) {
            if (!prefs.getBoolean("enabled." + owner, false)) return null;
            return prefs.getString(ENABLED_EPOCH_PREFIX + owner, "legacy");
        }
    }

    boolean background() {
        return backgroundEpoch() != null;
    }

    static boolean hasAnyBackgroundOptIn(Context context) {
        return hasAnyBackgroundOptIn(preferences(context));
    }

    static boolean hasAnyBackgroundOptIn(SharedPreferences prefs) {
        return prefs.getAll().keySet().stream().anyMatch(key -> key.startsWith(BACKGROUND_PREFIX));
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("lemma.health.consent", Context.MODE_PRIVATE);
    }

    String backgroundEpoch() {
        synchronized (CONSENT_LOCK) {
            return enabled() ? prefs.getString(BACKGROUND_PREFIX + owner, null) : null;
        }
    }

    void setEnabled(boolean enabled) {
        synchronized (CONSENT_LOCK) {
            SharedPreferences.Editor edit = prefs.edit().putBoolean("enabled." + owner, enabled);
            if (enabled && !enabled()) {
                edit.putString(ENABLED_EPOCH_PREFIX + owner, UUID.randomUUID().toString());
            } else if (!enabled) {
                edit.remove(ENABLED_EPOCH_PREFIX + owner).remove(BACKGROUND_PREFIX + owner).remove("nextDay." + owner);
            }
            edit.apply();
        }
    }

    void setBackground(boolean enabled) {
        synchronized (CONSENT_LOCK) {
            SharedPreferences.Editor edit = prefs.edit();
            if (enabled && enabled()) {
                edit.putString(BACKGROUND_PREFIX + owner, UUID.randomUUID().toString());
                edit.putString("nextDay." + owner, LocalDate.now().minusDays(1).toString());
            } else {
                edit.remove(BACKGROUND_PREFIX + owner).remove("nextDay." + owner);
            }
            edit.apply();
        }
    }

    LocalDate pendingDay(String epoch) {
        String day = prefs.getString("nextDay." + owner, null);
        return epoch.equals(backgroundEpoch()) && day != null ? LocalDate.parse(day) : null;
    }

    boolean advance(String epoch, LocalDate day, LocalDate nextDay) {
        synchronized (CONSENT_LOCK) {
            if (!day.equals(pendingDay(epoch))) return false;
            return prefs.edit().putString("nextDay." + owner, nextDay.toString()).commit();
        }
    }
}
