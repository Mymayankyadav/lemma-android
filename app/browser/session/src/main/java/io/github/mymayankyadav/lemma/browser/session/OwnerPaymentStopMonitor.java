package io.github.mymayankyadav.lemma.browser.session;

import io.github.mymayankyadav.lemma.gateway.CommandGateway;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Keeps the original owner's Stop epoch current even after the last AI window closes. */
final class OwnerPaymentStopMonitor implements AutoCloseable, BooleanSupplier {
    private static final long POLL_MS = 1_000;
    private static final long STALE_MS = 3_000;

    private final CommandGateway gateway;
    private final BooleanSupplier authority;
    private final LongSupplier elapsedMillis;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(run -> {
        var thread = new Thread(run, "lemma-owner-payment-stop");
        thread.setDaemon(true);
        return thread;
    });
    private ScheduledFuture<?> polling;
    private long lastPoll;

    OwnerPaymentStopMonitor(CommandGateway gateway, BooleanSupplier authority, LongSupplier elapsedMillis) {
        this.gateway = gateway;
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
            long age = elapsedMillis.getAsLong() - lastPoll;
            if (polling != null && !polling.isDone() && age >= 0 && age < STALE_MS && authority.getAsBoolean()) return true;
        } catch (RuntimeException unavailable) {
            // Lost local authority must also retire the poll.
        }
        close();
        return false;
    }

    private synchronized void poll() {
        if (!getAsBoolean()) return;
        boolean dispatched = false;
        try {
            gateway.checkStop();
            lastPoll = elapsedMillis.getAsLong();
            dispatched = true;
        } finally {
            if (!dispatched) close();
        }
    }

    @Override public synchronized void close() {
        if (polling != null) polling.cancel(false);
        worker.shutdown();
    }
}
