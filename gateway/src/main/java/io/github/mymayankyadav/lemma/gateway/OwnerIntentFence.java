package io.github.mymayankyadav.lemma.gateway;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Process-local consent generation, present even before the first phone enrollment. */
public final class OwnerIntentFence {
    private record Generation(Object bound) {}

    private final AtomicReference<Generation> generation =
            new AtomicReference<>(new Generation(new Object()));

    final class Ticket implements BooleanSupplier {
        private final Generation captured;
        private final BooleanSupplier sessionCurrent;

        private Ticket(Generation captured, BooleanSupplier sessionCurrent) {
            this.captured = captured;
            this.sessionCurrent = sessionCurrent;
        }

        Ticket forSession(BooleanSupplier sessionCurrent) {
            return new Ticket(captured, sessionCurrent);
        }

        @Override
        public boolean getAsBoolean() {
            return sessionCurrent.getAsBoolean() && generation.get() == captured;
        }

        /** A verified receipt binds this approval to Core's epoch. The original tap stays pending. */
        BooleanSupplier bind() {
            if (!sessionCurrent.getAsBoolean() || generation.get() != captured) {
                throw new IllegalStateException("Owner consent was stopped");
            }
            return () -> sessionCurrent.getAsBoolean() && generation.get().bound() == captured.bound();
        }
    }

    Ticket captureTicket() { return new Ticket(generation.get(), () -> true); }

    public BooleanSupplier capture() { return captureTicket(); }

    /** The ticket has already been captured on the UI thread. No I/O starts after its Stop. */
    public static <T> CompletableFuture<T> submit(BooleanSupplier ticket, Executor worker, Callable<T> operation) {
        return CompletableFuture.supplyAsync(() -> {
            if (!ticket.getAsBoolean()) throw new IllegalStateException("Owner consent was stopped");
            try { return operation.call(); }
            catch (Exception failure) { throw new CompletionException(failure); }
        }, worker);
    }
    void revokePending() {
        generation.updateAndGet(previous -> new Generation(previous.bound()));
    }

    public void revoke() {
        generation.set(new Generation(new Object()));
    }
}
