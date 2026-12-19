package io.github.mymayankyadav.lemma.gateway;

import io.github.mymayankyadav.lemma.browser.journey.JourneyAuthority;
import java.io.IOException;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.json.JSONObject;

/** The only authority offered to the browser comes from the current first-party settings row. */
public final class CanaryJourneyOwner {
    static final long CONFIRM_MS = 60_000;
    private static final long WINDOW_MS = 15 * 60_000;
    private final CoreAccess core;
    private final LongSupplier version, wall, elapsed;
    private final BooleanSupplier kit, files;
    private final Executor worker, main;
    private final Function<JourneyAuthority, AutoCloseable> bind;
    private long generation;
    private boolean fetching;
    private volatile Authority installed;
    private AutoCloseable registration;

    public CanaryJourneyOwner(CoreAccess core, LongSupplier version, LongSupplier wall, LongSupplier elapsed,
            BooleanSupplier kit, BooleanSupplier files, Executor worker, Executor main,
            Function<JourneyAuthority, AutoCloseable> bind) {
        this.core = core;
        this.version = version;
        this.wall = wall;
        this.elapsed = elapsed;
        this.kit = kit;
        this.files = files;
        this.worker = worker;
        this.main = main;
        this.bind = bind;
    }

    private final class Authority implements JourneyAuthority {
        private final String owner, session;
        private final long stamp, wallExpiry, deadline;
        private final boolean workflows, goals, viewer, views, tutor;
        private volatile long confirmedUntil;

        Authority(CoreAccess.Credentials account, long stamp, long start, boolean workflows, boolean goals,
                boolean views, boolean tutor) {
            this.stamp = stamp;
            owner = account.owner().toString();
            session = account.sessionId().toString();
            wallExpiry = account.expiresAtMillis() - 30_000;
            deadline = start + Math.min(WINDOW_MS, wallExpiry - wall.getAsLong());
            this.workflows = workflows;
            this.goals = goals;
            this.views = views;
            this.tutor = tutor;
            viewer = workflows && files.getAsBoolean();
            confirmedUntil = start + CONFIRM_MS;
        }

        private boolean fresh() {
            long now = elapsed.getAsLong();
            return now >= 0 && now < deadline && now < confirmedUntil && wall.getAsLong() < wallExpiry &&
                    stamp == version.getAsLong() && (stamp & 1L) == 0 && kit.getAsBoolean();
        }

        boolean renew(Authority next) {
            if (!fresh() || !owner.equals(next.owner) || !session.equals(next.session) ||
                    workflows != next.workflows || goals != next.goals || viewer != next.viewer ||
                    views != next.views || tutor != next.tutor || stamp != next.stamp || wallExpiry != next.wallExpiry) return false;
            confirmedUntil = next.confirmedUntil;
            return true;
        }

        @Override public boolean current(String id, String sessionId) {
            return installed == this && owner.equals(id) && session.equals(sessionId) && fresh();
        }
        @Override public boolean approvedKit() { return kit.getAsBoolean(); }
        @Override public boolean workflows() { return workflows && current(owner, session); }
        @Override public boolean habitGoals() { return goals && current(owner, session); }
        @Override public boolean customViews() { return views && current(owner, session); }
        @Override public boolean tutorWidgets() { return tutor && current(owner, session); }
        @Override public boolean localFilesAvailable() { return viewer && workflows(); }
        @Override public long expiresAtElapsed() { return deadline; }
    }

    /** All network and package-manager work is off the UI thread. No page supplies an identity or flags. */
    private Authority read(long stamp, long start) throws IOException {
        var credentials = core.current();
        if (credentials == null || stamp != version.getAsLong()) return null;
        var rows = core.array(credentials, "/rest/v1/settings?select=user_id,flags&user_id=eq." +
                credentials.owner() + "&limit=2");
        JSONObject row = rows.length() == 1 ? rows.optJSONObject(0) : null;
        if (row == null || !credentials.owner().toString().equals(row.opt("user_id"))) return null;
        JSONObject flags = row.optJSONObject("flags");
        if (flags == null) return null;
        boolean workflows = Boolean.TRUE.equals(flags.opt("workflows"));
        boolean goals = Boolean.TRUE.equals(flags.opt("habitGoals"));
        return workflows || goals ? new Authority(credentials, stamp, start, workflows, goals,
                Boolean.TRUE.equals(flags.opt("customViews")), Boolean.TRUE.equals(flags.opt("tutorWidgets"))) : null;
    }

    public synchronized void refresh() {
        long stamp = version.getAsLong();
        if (!kit.getAsBoolean() || (stamp & 1L) != 0) { sessionChanged(); return; }
        if (fetching) return;
        long request = ++generation;
        long start = elapsed.getAsLong();
        fetching = true;
        worker.execute(() -> {
            Authority reply;
            try { reply = read(stamp, start); }
            catch (IOException | RuntimeException unavailable) { reply = null; }
            Authority snapshot = reply;
            main.execute(() -> publish(request, snapshot));
        });
    }

    private synchronized void publish(long request, Authority next) {
        if (request != generation) return;
        fetching = false;
        if (next == null || !next.fresh()) { clear(); return; }
        if (installed != null && installed.renew(next)) return;
        clear();
        installed = next;
        try {
            registration = bind.apply(next);
            if (registration == null || !next.fresh()) clear();
        } catch (RuntimeException unavailable) { clear(); }
    }

    /** Invalidate every pending callback before the next account can enter the foreground. */
    public synchronized void sessionChanged() {
        generation++;
        fetching = false;
        clear();
    }

    private void clear() {
        installed = null;
        AutoCloseable previous = registration;
        registration = null;
        if (previous != null) {
            try { previous.close(); }
            catch (Exception unavailable) { /* A closed authority always fails current(). */ }
        }
    }
}
