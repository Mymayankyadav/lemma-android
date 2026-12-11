package io.github.mymayankyadav.lemma.gateway;

import java.io.IOException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** A lease belongs to one enrolled connection and one acknowledged private channel join. */
final class SiteAccessLeaseClient implements SiteAccessLease, AutoCloseable {
    static final long MAX_AGE_MS = 60_000;
    static final long REFRESH_MS = 40_000;
    private static final long RETRY_MS = 1_000;

    interface Fetch { Snapshot read(long startedElapsedMs) throws IOException; }

    private record Published(Snapshot snapshot, Object enrollment, long sessionVersion, long expiresAtMillis) {}

    private final Fetch fetch;
    private final LongSupplier elapsed;
    private final LongSupplier wallMillis;
    private final LongSupplier sessionVersion;
    private final Supplier<Object> enrollment;
    private final ScheduledExecutorService worker;
    private volatile Published published;
    // The monitor protects channel transitions and scheduling only. The RPC always runs outside it.
    private Channel channel;
    private boolean joined;
    private long joinedSession;
    private long expiresAtMillis;
    private long lastEpoch;
    private long highestEpoch;
    private long generation;
    private long retryDelay = RETRY_MS;
    private ScheduledFuture<?> pending;
    private boolean closed;

    SiteAccessLeaseClient(Fetch fetch, LongSupplier elapsed, LongSupplier wallMillis, LongSupplier sessionVersion,
            Supplier<Object> enrollment, ScheduledExecutorService worker) {
        this.fetch = fetch;
        this.elapsed = elapsed;
        this.wallMillis = wallMillis;
        this.sessionVersion = sessionVersion;
        this.enrollment = enrollment;
        this.worker = worker;
    }

    @Override public Snapshot current() {
        var lease = published;
        if (lease == null) return null;
        long age = elapsed.getAsLong() - lease.snapshot().fetchedElapsedMs();
        if (age < 0 || age > MAX_AGE_MS || wallMillis.getAsLong() >= lease.expiresAtMillis()
                || lease.sessionVersion() != sessionVersion.getAsLong() || lease.enrollment() != enrollment.get()) {
            return null;
        }
        return published == lease ? lease.snapshot() : null;
    }

    synchronized Channel openChannel() {
        leave();
        channel = new Channel();
        return channel;
    }

    /** Each socket gets its own handle. A late event from a retired socket cannot undo a newer join. */
    final class Channel implements AutoCloseable {
        long sessionVersion() { return SiteAccessLeaseClient.this.sessionVersion.getAsLong(); }

        void joined(long version, long expires) {
            synchronized (SiteAccessLeaseClient.this) {
                if (channel != this || closed) return;
                leave();
                if ((version & 1) != 0 || version != sessionVersion() || expires <= wallMillis.getAsLong()) return;
                joined = true;
                joinedSession = version;
                expiresAtMillis = expires;
                schedule(0);
            }
        }

        boolean epoch(long value) {
            synchronized (SiteAccessLeaseClient.this) {
                if (channel != this || !joined) return false;
                if (value < 1 || value < highestEpoch) {
                    leave();
                    return false;
                }
                invalidate();
                lastEpoch = value;
                highestEpoch = value;
                schedule(0);
                return true;
            }
        }

        void left() {
            synchronized (SiteAccessLeaseClient.this) {
                if (channel == this) leave();
            }
        }

        @Override public void close() {
            synchronized (SiteAccessLeaseClient.this) {
                if (channel != this) return;
                leave();
                channel = null;
            }
        }
    }

    private void invalidate() {
        published = null;
        generation++;
        retryDelay = RETRY_MS;
        if (pending != null) pending.cancel(false);
        pending = null;
    }

    private void leave() {
        invalidate();
        joined = false;
        lastEpoch = 0;
    }

    private void schedule(long delay) {
        long expected = generation;
        pending = worker.schedule(() -> refresh(expected), delay, TimeUnit.MILLISECONDS);
    }

    private void refresh(long expected) {
        Object identity;
        long started;
        synchronized (this) {
            if (expected != generation || !joined) return;
            if (!authenticated()) { leave(); return; }
            identity = enrollment.get();
            if (identity == null) {
                retry();
                return;
            }
            started = elapsed.getAsLong();
        }
        Snapshot reply;
        try {
            reply = fetch.read(started);
        } catch (IOException | RuntimeException unavailable) {
            reply = null;
        }
        synchronized (this) {
            if (expected != generation || !joined) return;
            if (!authenticated()) { leave(); return; }
            long age = elapsed.getAsLong() - started;
            if (reply == null || enrollment.get() != identity || age < 0 || age > MAX_AGE_MS
                    || reply.epoch() < highestEpoch || (lastEpoch != 0 && reply.epoch() != lastEpoch)) {
                retry();
                return;
            }
            highestEpoch = reply.epoch();
            retryDelay = RETRY_MS;
            published = new Published(reply, identity, joinedSession, expiresAtMillis);
            schedule(Math.max(0, REFRESH_MS - age));
        }
    }

    // A missing RPC or offline Core should not make an idle enrolled phone post every second.
    private void retry() {
        published = null;
        schedule(retryDelay);
        retryDelay = Math.min(2 * retryDelay, REFRESH_MS);
    }

    private boolean authenticated() {
        return joinedSession == sessionVersion.getAsLong() && wallMillis.getAsLong() < expiresAtMillis;
    }

    @Override public synchronized void close() {
        closed = true;
        channel = null;
        leave();
        worker.shutdownNow();
    }
}
