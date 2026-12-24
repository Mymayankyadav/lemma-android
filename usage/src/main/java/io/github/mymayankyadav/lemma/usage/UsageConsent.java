package io.github.mymayankyadav.lemma.usage;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

final class UsageConsent {
    private static final String ENABLED_PREFIX = "enabled.";
    private static final String COLLECTION_OWNER = "collectionOwner";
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

    static boolean setCollectionOwner(SharedPreferences prefs, String owner, LocalDate today) {
        synchronized (CONSENT_LOCK) {
            String previous = prefs.getString(COLLECTION_OWNER, null);
            if (Objects.equals(previous, owner)) return false;
            SharedPreferences.Editor edit = prefs.edit();
            if (previous != null) {
                UsageConsent oldConsent = new UsageConsent(prefs, previous);
                String epoch = oldConsent.epoch();
                if (epoch != null) {
                    oldConsent.removePending(edit, epoch);
                    edit.putString(ENABLED_PREFIX + previous, UUID.randomUUID().toString());
                }
                edit.remove("nextDay." + previous).remove("firstDay." + previous);
            }
            if (owner == null) {
                edit.remove(COLLECTION_OWNER);
            } else {
                edit.putString(COLLECTION_OWNER, owner);
                if (prefs.getString(ENABLED_PREFIX + owner, null) != null
                        && prefs.getString("nextDay." + owner, null) == null) {
                    edit.putString("nextDay." + owner, today.toString())
                        .putString("firstDay." + owner, today.toString());
                }
            }
            edit.apply();
            return true;
        }
    }

    String epoch() {
        return prefs.getString(ENABLED_PREFIX + owner, null);
    }

    void setEnabled(boolean enabled, LocalDate today) {
        synchronized (CONSENT_LOCK) {
            SharedPreferences.Editor edit = prefs.edit();
            String previous = epoch();
            if (previous != null) removePending(edit, previous);
            if (enabled) {
                edit.putString(ENABLED_PREFIX + owner, UUID.randomUUID().toString());
                // Opt-out clears aggregate history and its fingerprints. A new consent period
                // must not rewrite older Core dates from incomplete history it can no longer verify.
                edit.putString("nextDay." + owner, today.toString());
                edit.putString("firstDay." + owner, today.toString());
            } else {
                edit.remove(ENABLED_PREFIX + owner).remove("nextDay." + owner).remove("firstDay." + owner);
            }
            edit.apply();
        }
    }

    UsageSync.PendingDays pendingDays(String epoch, Set<String> listed) {
        return new PendingDays(epoch, listed);
    }

    Set<String> apps() {
        return new HashSet<>(prefs.getStringSet("apps." + owner, Collections.emptySet()));
    }

    void setApps(Set<String> apps) {
        synchronized (CONSENT_LOCK) {
            prefs.edit().putStringSet("apps." + owner, new HashSet<>(apps)).apply();
        }
    }

    /** Read one atomic, owner-bound snapshot. An unsent correction supersedes its acknowledgement. */
    AppTotals totals(String app, LocalDate start, LocalDate end, ZoneId zone) {
        synchronized (CONSENT_LOCK) {
            String epoch = epoch();
            if (epoch == null || !owner.equals(prefs.getString(COLLECTION_OWNER, null)) ||
                    !apps().contains(app) || end.isAfter(LocalDate.now(zone))) return null;
            return AppTotals.read(epoch, app, start, end, day -> {
                String key = epoch + "." + day;
                if (!zone.getId().equals(prefs.getString("zone." + key, null))) return null;
                String pending = prefs.getString("pending." + key, null);
                return pending != null ? pending : prefs.getString("acknowledged." + key, null);
            });
        }
    }

    private Set<String> pendingKeys(String epoch) {
        String prefix = "pending." + epoch + ".";
        String acknowledged = "acknowledged." + epoch + ".";
        String history = "history." + epoch + ".";
        return prefs.getAll().keySet().stream()
            .filter(key -> key.startsWith(prefix) || key.startsWith(acknowledged) || key.startsWith(history)
                || key.startsWith("zone." + epoch + "."))
            .collect(Collectors.toSet());
    }

    private void removePending(SharedPreferences.Editor edit, String epoch) {
        pendingKeys(epoch).forEach(edit::remove);
    }

    private final class PendingDays implements UsageSync.PendingDays {
        private final String epoch;
        private final Set<String> listed;
        private final String prefix;
        private final String acknowledgedPrefix;
        private final String historyPrefix;

        PendingDays(String epoch, Set<String> listed) {
            this.epoch = epoch;
            this.listed = new HashSet<>(listed);
            this.prefix = "pending." + epoch + ".";
            this.acknowledgedPrefix = "acknowledged." + epoch + ".";
            this.historyPrefix = "history." + epoch + ".";
        }

        @Override public LocalDate firstDay() {
            synchronized (CONSENT_LOCK) {
                LocalDate next = nextDay();
                if (next == null) return null;
                String first = prefs.getString("firstDay." + owner, null);
                return first == null ? next : LocalDate.parse(first);
            }
        }

        @Override public LocalDate nextDay() {
            synchronized (CONSENT_LOCK) {
                String day = prefs.getString("nextDay." + owner, null);
                return owner.equals(prefs.getString(COLLECTION_OWNER, null)) && epoch.equals(epoch())
                    && listed.equals(apps()) && day != null ? LocalDate.parse(day) : null;
            }
        }

        @Override public List<UsageHost.Row> rows(LocalDate day) throws IOException {
            String encoded = prefs.getString(prefix + day, null);
            if (encoded == null) return null;
            if (encoded.isEmpty()) return List.of();
            List<UsageHost.Row> rows = new ArrayList<>();
            try {
                for (String line : encoded.split("\n")) {
                    String[] columns = line.split("\t", -1);
                    if (columns.length != 3) throw new IOException("Invalid stored screen-time row");
                    rows.add(new UsageHost.Row(UsageHost.Dimension.valueOf(columns[0]), columns[1],
                        Integer.parseInt(columns[2])));
                }
            } catch (IllegalArgumentException malformed) {
                throw new IOException("Invalid stored screen-time row", malformed);
            }
            return rows;
        }

        @Override public boolean save(LocalDate day, List<UsageHost.Row> rows, String historyFingerprint) {
            return save(day, rows, historyFingerprint, ZoneId.systemDefault());
        }

        @Override public boolean save(LocalDate day, List<UsageHost.Row> rows, String historyFingerprint, ZoneId zone) {
            String encoded = encode(rows);
            synchronized (CONSENT_LOCK) {
                LocalDate first = firstDay();
                if (first == null || day.isBefore(first)) return false;
                // Android can return an empty iterator when its Usage Stats service fails. An
                // unknown capture must never replace Core data, even after local consent is reset.
                if (historyFingerprint == null) return true;
                String pending = prefs.getString(prefix + day, null);
                String acknowledged = prefs.getString(acknowledgedPrefix + day, null);
                // Nonempty queries can still be partial after raw-event expiry or uninstallation.
                // Keep known totals unless their original pre-end input and category mapping are unchanged.
                // A missing digest on an older saved snapshot is deliberately treated as unknown.
                if ((pending != null || acknowledged != null)
                        && !historyFingerprint.equals(prefs.getString(historyPrefix + day, null))) return true;
                // An existing pending row may have reached Core without an acknowledgement. Retry it
                // even if a refresh returns to the last acknowledged value; Core's state is uncertain.
                String zoneKey = "zone." + epoch + "." + day;
                if (pending == null && encoded.equals(acknowledged)) {
                    return zone.getId().equals(prefs.getString(zoneKey, null)) ||
                        prefs.edit().putString(zoneKey, zone.getId()).commit();
                }
                return prefs.edit().putString(prefix + day, encoded)
                    .putString(historyPrefix + day, historyFingerprint).putString(zoneKey, zone.getId()).commit();
            }
        }

        @Override public boolean acknowledge(LocalDate expected, LocalDate day, List<UsageHost.Row> written) {
            synchronized (CONSENT_LOCK) {
                LocalDate first = firstDay();
                if (!expected.equals(nextDay()) || first == null || day.isBefore(first)) return false;
                SharedPreferences.Editor edit = prefs.edit().remove(prefix + day);
                if (written != null) edit.putString(acknowledgedPrefix + day, encode(written));
                if (!day.isBefore(expected)) edit.putString("nextDay." + owner, day.plusDays(1).toString());
                return edit.commit();
            }
        }

        private String encode(List<UsageHost.Row> rows) {
            return rows.stream().map(row -> row.dimension().name() + "\t" + row.key() + "\t" + row.minutes())
                .collect(Collectors.joining("\n"));
        }

        @Override public boolean pruneBefore(LocalDate oldest) {
            synchronized (CONSENT_LOCK) {
                if (nextDay() == null) return false;
                Set<String> obsolete = pendingKeys(epoch).stream()
                    .filter(key -> LocalDate.parse(key.substring(key.lastIndexOf('.') + 1)).isBefore(oldest))
                    .collect(Collectors.toSet());
                if (obsolete.isEmpty()) return true;
                SharedPreferences.Editor edit = prefs.edit();
                obsolete.forEach(edit::remove);
                return edit.commit();
            }
        }

        @Override public boolean discard(LocalDate today) {
            synchronized (CONSENT_LOCK) {
                LocalDate next = nextDay();
                if (next == null) return false;
                Set<String> keys = pendingKeys(epoch);
                if (keys.isEmpty()) return true;
                SharedPreferences.Editor edit = prefs.edit();
                keys.forEach(edit::remove);
                if (next.isBefore(today)) edit.putString("nextDay." + owner, today.toString());
                return edit.putString("firstDay." + owner, today.toString())
                    .putString(ENABLED_PREFIX + owner, UUID.randomUUID().toString()).commit();
            }
        }
    }
}
