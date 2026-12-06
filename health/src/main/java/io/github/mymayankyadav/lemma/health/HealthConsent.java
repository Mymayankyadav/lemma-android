package io.github.mymayankyadav.lemma.health;

import android.content.Context;
import android.content.SharedPreferences;
import java.time.LocalDate;
import java.util.UUID;

final class HealthConsent {
    private static final String BACKGROUND_PREFIX = "background.";
    private static final Object CONSENT_LOCK = new Object();

    private final SharedPreferences prefs;
    private final String owner;

    HealthConsent(Context context, String owner) {
        this(context.getSharedPreferences("lemma.health.consent", Context.MODE_PRIVATE), owner);
    }

    HealthConsent(SharedPreferences prefs, String owner) {
        this.prefs = prefs;
        this.owner = owner;
    }

    boolean enabled() {
        return prefs.getBoolean("enabled." + owner, false);
    }

    boolean background() {
        return backgroundEpoch() != null;
    }

    boolean hasAnyBackgroundOptIn() {
        return prefs.getAll().keySet().stream().anyMatch(key -> key.startsWith(BACKGROUND_PREFIX));
    }

    String backgroundEpoch() {
        return enabled() ? prefs.getString(BACKGROUND_PREFIX + owner, null) : null;
    }

    void setEnabled(boolean enabled) {
        synchronized (CONSENT_LOCK) {
            SharedPreferences.Editor edit = prefs.edit().putBoolean("enabled." + owner, enabled);
            if (!enabled) edit.remove(BACKGROUND_PREFIX + owner).remove("nextDay." + owner);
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

    boolean acknowledge(String epoch, LocalDate day) {
        synchronized (CONSENT_LOCK) {
            if (!day.equals(pendingDay(epoch))) return false;
            return prefs.edit().putString("nextDay." + owner, day.plusDays(1).toString()).commit();
        }
    }
}
