package io.github.mymayankyadav.lemma.gateway;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/** Process-local consent generation, present even before the first phone enrollment. */
public final class OwnerIntentFence {
    private final AtomicLong generation = new AtomicLong();
    public BooleanSupplier capture() {
        long observed = generation.get();
        return () -> generation.get() == observed;
    }
    /** The ticket has already been captured on the UI thread. No I/O starts after its Stop. */
    public static <T> CompletableFuture<T> submit(BooleanSupplier ticket, Executor worker, Callable<T> operation) {
        return CompletableFuture.supplyAsync(() -> {
            if (!ticket.getAsBoolean()) throw new IllegalStateException("Owner consent was stopped");
            try { return operation.call(); }
            catch (Exception failure) { throw new CompletionException(failure); }
        }, worker);
    }
    public void revoke() { generation.incrementAndGet(); }
}
