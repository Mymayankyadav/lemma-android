package io.github.mymayankyadav.lemma;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Stores only the issue categories and reconciliation revision for each owner. */
final class MoneyIntakeCoverage {
    static final class Marker {
        final int issues;
        final String revision;

        Marker(int issues, String revision) {
            this.issues = issues;
            this.revision = revision;
        }

        boolean has(int issue) { return (issues & issue) != 0; }
    }

    interface Store {
        Marker read(String owner);
        boolean write(String owner, Marker marker);
    }

    static final Marker COMPLETE = new Marker(0, null);
    private final Map<String, Marker> pending = new HashMap<>();

    Marker get(Store store, String owner) {
        Marker unsaved = pending.get(owner);
        if (unsaved != null) return unsaved;
        try {
            Marker saved = store.read(owner);
            return saved == null ? COMPLETE : saved;
        } catch (RuntimeException unavailable) {
            Marker unreadable = new Marker(MoneyIntakeQueue.STORAGE_ERROR, UUID.randomUUID().toString());
            pending.put(owner, unreadable);
            return unreadable;
        }
    }

    boolean mark(Store store, String owner, int issue, boolean newGap) {
        Marker before = get(store, owner);
        if (!newGap && before.has(issue)) return false;
        Marker after = new Marker(before.issues | issue, UUID.randomUUID().toString());
        if (write(store, owner, after)) pending.remove(owner);
        else pending.put(owner, after);
        return true;
    }

    boolean reconcile(Store store, String owner, String revision) {
        Marker reviewed = get(store, owner);
        return revision != null && revision.equals(reviewed.revision) && forget(store, owner);
    }

    boolean forget(Store store, String owner) {
        Marker before = get(store, owner);
        if (!write(store, owner, null)) {
            // SharedPreferences can change its in-memory view even when the durable commit fails.
            pending.put(owner, before);
            return false;
        }
        pending.remove(owner);
        return true;
    }

    private boolean write(Store store, String owner, Marker marker) {
        try { return store.write(owner, marker); }
        catch (RuntimeException unavailable) { return false; }
    }
}
