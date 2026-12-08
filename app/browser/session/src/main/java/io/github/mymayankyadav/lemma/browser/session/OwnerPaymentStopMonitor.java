package io.github.mymayankyadav.lemma.browser.session;

import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Rechecks the retained owner's authenticated session without issuing a Stop notification. */
final class OwnerPaymentStopMonitor implements AutoCloseable, BooleanSupplier {
    private static final long POLL_MS = 1_000;
    private static final long STALE_MS = 3_000;
    private static final long READ_TIMEOUT_MS = 2_000;

    private final Callable<Boolean> verifyCurrent;
    private final BooleanSupplier authority;
    private final LongSupplier elapsedMillis;
    private final ScheduledExecutorService worker = Executors.newScheduledThreadPool(2, run -> {
        var thread = new Thread(run, "lemma-owner-payment-stop");
        thread.setDaemon(true);
        return thread;
    });
    private ScheduledFuture<?> polling;
    private long lastPoll;
    private boolean verified;

    OwnerPaymentStopMonitor(Callable<Boolean> verifyCurrent,
            BooleanSupplier authority, LongSupplier elapsedMillis) {
        this.verifyCurrent = verifyCurrent;
        this.authority = authority;
        this.elapsedMillis = elapsedMillis;
        synchronized (this) {
            try {
                lastPoll = elapsedMillis.getAsLong();
                polling = worker.scheduleWithFixedDelay(this::poll, 0, POLL_MS, TimeUnit.MILLISECONDS);
            } catch (RuntimeException unavailable) {
                close();
            }
        }
    }

    @Override public synchronized boolean getAsBoolean() {
        if (worker.isShutdown()) return false;
        try {
            if (!authority.getAsBoolean()) {
                close();
                return false;
            }
            if (!verified) return false;
            long age = elapsedMillis.getAsLong() - lastPoll;
            if (polling != null && !polling.isDone() && age >= 0 && age < STALE_MS) return true;
        } catch (RuntimeException unavailable) {
            // Lost local authority or an invalid clock must also retire the retained payment.
        }
        failClosed();
        return false;
    }

    private void poll() {
        final ScheduledFuture<?> deadline;
        synchronized (this) {
            if (worker.isShutdown()) return;
            try {
                if (!authority.getAsBoolean()) {
                    close();
                    return;
                }
                deadline = worker.schedule(this::failClosed, READ_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (RuntimeException unavailable) {
                failClosed();
                return;
            }
        }
        boolean current = false;
        try {
            // Network I/O must not hold the monitor lock or delay its independent deadline.
            current = Boolean.TRUE.equals(verifyCurrent.call());
        } catch (Exception unavailable) {
            // Failed policy reads cannot retain authority for an owner checkout.
        } finally {
            deadline.cancel(false);
        }
        synchronized (this) {
            if (worker.isShutdown()) return;
            try {
                if (current && authority.getAsBoolean()) {
                    lastPoll = elapsedMillis.getAsLong();
                    verified = true;
                    return;
                }
            } catch (RuntimeException unavailable) {
                // A failed local check is treated the same as a failed Core read.
            }
            failClosed();
        }
    }

    private synchronized void failClosed() {
        if (worker.isShutdown()) return;
        // Missing proof also covers a newer browser session. Retire only this checkout;
        // actual account Stop continues through the gateway's authenticated Stop path.
        close();
    }

    @Override public synchronized void close() {
        if (polling != null) polling.cancel(false);
        verified = false;
        worker.shutdownNow();
    }
}
