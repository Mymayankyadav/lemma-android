package io.github.mymayankyadav.lemma.health;

import android.content.Context;
import android.content.SharedPreferences;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

final class HealthConsent {
    private static final String BACKGROUND_PREFIX = "background.";
    private static final String ENABLED_EPOCH_PREFIX = "enabledEpoch.";
    private static final String ACKNOWLEDGED_ZONE_PREFIX = "acknowledgedZone.";
    private static final String DAY_ZONE_PREFIX = "dayZone.";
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
                forgetDayZones(edit);
            }
            edit.apply();
        }
    }

    void setBackground(boolean enabled) {
        synchronized (CONSENT_LOCK) {
            SharedPreferences.Editor edit = prefs.edit();
            // Keep the boundaries of older acknowledged writes when upgrading preferences that
            // predate reservations. Background opt-out must not reinterpret a later manual retry.
            String acknowledgedPrefix = acknowledgedZonePrefix();
            for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
                if (!entry.getKey().startsWith(acknowledgedPrefix)) continue;
                String key = dayZonePrefix() + entry.getKey().substring(acknowledgedPrefix.length());
                if (prefs.getString(key, null) == null) edit.putString(key, (String) entry.getValue());
            }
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
        synchronized (CONSENT_LOCK) {
            String day = prefs.getString("nextDay." + owner, null);
            return epoch != null && epoch.equals(backgroundEpoch()) && day != null ? LocalDate.parse(day) : null;
        }
    }

    ZoneId dayZone(String epoch, LocalDate day, Clock clock) {
        synchronized (CONSENT_LOCK) {
            if (epoch == null || !epoch.equals(enabledEpoch())) return null;
            return reserveDayZone(day, clock);
        }
    }

    ZoneId backgroundDayZone(String epoch, LocalDate day, Clock clock) {
        synchronized (CONSENT_LOCK) {
            if (epoch == null || !epoch.equals(backgroundEpoch())) return null;
            return reserveDayZone(day, clock);
        }
    }

    boolean backgroundDayComplete(String epoch, LocalDate day, Clock clock) {
        synchronized (CONSENT_LOCK) {
            if (epoch == null || !epoch.equals(backgroundEpoch()) || day == null) return false;
            ZoneId saved = savedDayZone(day);
            return day.isBefore(LocalDate.now(clock.withZone(saved == null ? clock.getZone() : saved)));
        }
    }

    /** Persist the boundary before any read/write, including a write whose receipt might be lost. */
    private ZoneId reserveDayZone(LocalDate day, Clock clock) {
        LocalDate utcToday = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        LocalDate firstDay = HealthHost.firstUploadDay(utcToday);
        if (day.isBefore(firstDay) || day.isAfter(utcToday)) return null;
        ZoneId saved = savedDayZone(day);
        ZoneId zone = saved == null ? clock.getZone() : saved;
        if (!day.isBefore(LocalDate.now(clock.withZone(zone)))
                || !day.atStartOfDay(zone).toInstant().isBefore(day.plusDays(1).atStartOfDay(zone).toInstant())) {
            return zone;
        }
        SharedPreferences.Editor edit = prefs.edit();
        pruneDayZones(edit, firstDay);
        // Commit even an existing in-memory value: an earlier failed commit may have exposed it
        // without persisting it. No upload may proceed until this reservation is durable.
        return edit.putString(dayZonePrefix() + day, zone.getId()).commit() ? zone : null;
    }

    private ZoneId savedDayZone(LocalDate day) {
        String zone = prefs.getString(dayZonePrefix() + day, null);
        if (zone == null) zone = prefs.getString(acknowledgedZonePrefix() + day, null);
        return zone == null ? null : ZoneId.of(zone);
    }

    boolean advance(String epoch, LocalDate day, LocalDate nextDay) {
        return advance(epoch, day, nextDay, null);
    }

    boolean advance(String epoch, LocalDate day, LocalDate nextDay, ZoneId acknowledgedZone) {
        synchronized (CONSENT_LOCK) {
            if (!day.equals(pendingDay(epoch))) return false;
            SharedPreferences.Editor edit = prefs.edit().putString("nextDay." + owner, nextDay.toString());
            if (acknowledgedZone != null) {
                ZoneId saved = savedDayZone(day);
                if (saved != null && !saved.equals(acknowledgedZone)) return false;
                edit.putString(acknowledgedZonePrefix() + day, acknowledgedZone.getId());
                edit.putString(dayZonePrefix() + day, acknowledgedZone.getId());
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
            boolean removed = pruneDayZones(expired, firstDay);
            for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
                if (!entry.getKey().startsWith(prefix)) continue;
                LocalDate day = LocalDate.parse(entry.getKey().substring(prefix.length()));
                if (day.isBefore(firstDay)) {
                    continue;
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

    private String dayZonePrefix() {
        return DAY_ZONE_PREFIX + owner.length() + ":" + owner + ":";
    }

    private boolean pruneDayZones(SharedPreferences.Editor edit, LocalDate firstDay) {
        String acknowledged = acknowledgedZonePrefix();
        String reserved = dayZonePrefix();
        boolean removed = false;
        for (String key : prefs.getAll().keySet()) {
            String prefix = key.startsWith(acknowledged) ? acknowledged : key.startsWith(reserved) ? reserved : null;
            if (prefix != null && LocalDate.parse(key.substring(prefix.length())).isBefore(firstDay)) {
                edit.remove(key);
                removed = true;
            }
        }
        return removed;
    }

    private void forgetAcknowledgedDays(SharedPreferences.Editor edit) {
        String prefix = acknowledgedZonePrefix();
        for (String key : prefs.getAll().keySet()) {
            if (key.startsWith(prefix)) edit.remove(key);
        }
    }

    private void forgetDayZones(SharedPreferences.Editor edit) {
        String prefix = dayZonePrefix();
        for (String key : prefs.getAll().keySet()) {
            if (key.startsWith(prefix)) edit.remove(key);
        }
    }
}
