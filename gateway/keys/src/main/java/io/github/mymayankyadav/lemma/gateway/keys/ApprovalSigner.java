package io.github.mymayankyadav.lemma.gateway.keys;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;

/** Signs an approval only after the owner authorizes its individual prompt. */
public interface ApprovalSigner {
    @FunctionalInterface
    interface Cancellation {
        void cancel();
    }

    sealed interface Result permits Signed, Refusal {}

    record Signed(String keyId, byte[] signatureDer) implements Result {
        public Signed { signatureDer = signatureDer.clone(); }
        @Override public byte[] signatureDer() { return signatureDer.clone(); }
    }

    enum Refusal implements Result { DECLINED, REENROLLMENT_REQUIRED }

    /** Call on the main thread. Completion is asynchronous and occurs once, on the main thread. */
    Cancellation sign(ApprovalFrame frame, Consumer<Result> completion);

    /** Call on the main thread. Return this future to B25 so cancellation reaches the native prompt. */
    default <T> CompletableFuture<T> signAsync(ApprovalFrame frame, Function<Result, T> mapResult) {
        Objects.requireNonNull(mapResult, "mapResult");
        var future = new CompletableFuture<T>();
        var attempt = sign(frame, result -> {
            if (future.isDone()) return;
            try {
                future.complete(mapResult.apply(result));
            } catch (RuntimeException error) {
                future.completeExceptionally(error);
            }
        });
        future.whenComplete((result, error) -> {
            if (future.isCancelled()) attempt.cancel();
        });
        return future;
    }
}
