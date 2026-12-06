package io.github.mymayankyadav.lemma.health;

import android.content.Context;
import android.content.SharedPreferences;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

final class HealthConsent {
    private static final String BACKGROUND_PREFIX = "background.";
    private static final String ENABLED_EPOCH_PREFIX = "enabledEpoch.";
    private static final String ACKNOWLEDGED_ZONE_PREFIX = "acknowledgedZone.";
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
                forgetAcknowledgedDays(edit);
            }
            edit.apply();
        }
    }

    void setBackground(boolean enabled) {
        synchronized (CONSENT_LOCK) {
            SharedPreferences.Editor edit = prefs.edit();
            forgetAcknowledgedDays(edit);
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
        return advance(epoch, day, nextDay, null);
    }

    boolean advance(String epoch, LocalDate day, LocalDate nextDay, ZoneId acknowledgedZone) {
        synchronized (CONSENT_LOCK) {
            if (!day.equals(pendingDay(epoch))) return false;
            SharedPreferences.Editor edit = prefs.edit().putString("nextDay." + owner, nextDay.toString());
            if (acknowledgedZone != null) {
                edit.putString(acknowledgedZonePrefix() + day, acknowledgedZone.getId());
            }
            return edit.commit();
        }
    }

    /** Only acknowledged dates are revisited, using the same local-day boundaries as their first write. */
    Map<LocalDate, ZoneId> acknowledgedDays(String epoch, LocalDate utcToday) {
        synchronized (CONSENT_LOCK) {
            if (epoch == null || !epoch.equals(backgroundEpoch())) return Map.of();
            LocalDate firstDay = HealthHost.firstUploadDay(utcToday);
            String prefix = acknowledgedZonePrefix();
            Map<LocalDate, ZoneId> days = new TreeMap<>(Collections.reverseOrder());
            SharedPreferences.Editor expired = prefs.edit();
            boolean removed = false;
            for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
                if (!entry.getKey().startsWith(prefix)) continue;
                LocalDate day = LocalDate.parse(entry.getKey().substring(prefix.length()));
                if (day.isBefore(firstDay)) {
                    expired.remove(entry.getKey());
                    removed = true;
                } else if (!day.isAfter(utcToday)) {
                    days.put(day, ZoneId.of((String) entry.getValue()));
                }
            }
            if (removed) expired.apply();
            return Collections.unmodifiableMap(days);
        }
    }

    private String acknowledgedZonePrefix() {
        return ACKNOWLEDGED_ZONE_PREFIX + owner.length() + ":" + owner + ":";
    }

    private void forgetAcknowledgedDays(SharedPreferences.Editor edit) {
        String prefix = acknowledgedZonePrefix();
        for (String key : prefs.getAll().keySet()) {
            if (key.startsWith(prefix)) edit.remove(key);
        }
    }
}
