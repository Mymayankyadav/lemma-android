package io.github.mymayankyadav.lemma.browser.session;

import java.time.Duration;
import java.time.Instant;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Bounds the supervised surface's native payment handoff to its permit and owner controls. */
final class OwnerPaymentSignals {
    private static final WeakHashMap<Object, Runnable> callbacks = new WeakHashMap<>();

    private OwnerPaymentSignals() {}

    static BooleanSupplier beforeDeadline(Instant ends, Supplier<Instant> now, LongSupplier elapsedMillis,
            BooleanSupplier authority) {
        long elapsedEnd = elapsedMillis.getAsLong() + Math.max(0, Duration.between(now.get(), ends).toMillis());
        return new BooleanSupplier() {
            private boolean expired;

            @Override public synchronized boolean getAsBoolean() {
                expired = expired || !authority.getAsBoolean()
                        || elapsedMillis.getAsLong() >= elapsedEnd || !now.get().isBefore(ends);
                return !expired;
            }
        };
    }

    static synchronized AutoCloseable register(Object activity, Runnable stop) {
        callbacks.put(activity, stop);
        return () -> unregister(activity, stop);
    }

    private static synchronized void unregister(Object activity, Runnable stop) {
        callbacks.remove(activity, stop);
    }

    static void stop(Object activity, Runnable stopSession) {
        Runnable current;
        synchronized (OwnerPaymentSignals.class) {
            current = callbacks.remove(activity);
        }
        try {
            if (current != null) current.run();
        } catch (RuntimeException unavailable) {
            // The signal is retired. A failed payment cleanup must still let the owner stop Life.
        } finally {
            stopSession.run();
        }
    }
}
