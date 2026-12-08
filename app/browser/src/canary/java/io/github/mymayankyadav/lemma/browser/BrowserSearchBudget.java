package io.github.mymayankyadav.lemma.browser;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/** One elapsed-time deadline covers queueing, IO and delivery. */
final class BrowserSearchBudget {
    private final LongSupplier clock;
    private final long deadline;
    private final AtomicBoolean finished = new AtomicBoolean();

    BrowserSearchBudget(LongSupplier clock, int milliseconds) {
        this.clock = clock;
        deadline = clock.getAsLong() + milliseconds;
    }

    long deadline() { return deadline; }

    int remainingMillis() { return (int) Math.max(0, deadline - clock.getAsLong()); }

    boolean canWork() { return !finished.get() && remainingMillis() > 0; }

    boolean finish() { return finished.compareAndSet(false, true); }
}
