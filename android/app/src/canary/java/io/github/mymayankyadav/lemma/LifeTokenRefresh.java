package io.github.mymayankyadav.lemma;

import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Reconcile the named Firebase installation even when only its own token rotates. */
final class LifeTokenRefresh {
    private final ScheduledExecutorService io;
    private final Consumer<Runnable> readAndRegister;
    private boolean running;
    private boolean pending;

    LifeTokenRefresh(ScheduledExecutorService io, Consumer<Runnable> readAndRegister) {
        this.io = io;
        this.readAndRegister = readAndRegister;
    }

    void start(Duration interval) {
        // Process creation reconciles immediately. A surviving process keeps checking independently
        // of the default Firebase app, which is the only one that receives onNewToken.
        io.scheduleWithFixedDelay(this::request, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    synchronized void request() {
        if (running) {
            pending = true;
            return;
        }
        running = true;
        io.execute(() -> {
            try {
                readAndRegister.accept(this::finished);
            } catch (RuntimeException unavailable) {
                finished();
            }
        });
    }

    private synchronized void finished() {
        running = false;
        if (pending) {
            pending = false;
            request();
        }
    }
}
