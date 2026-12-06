package io.github.mymayankyadav.lemma.gateway.keys;

import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Delivers a single terminal result even when cancellation races with a worker or prompt callback. */
final class ApprovalSigningRequest implements ApprovalSigner.Cancellation {
    private final Executor executor;
    private final AtomicReference<Consumer<ApprovalSigner.Result>> completion;
    private final AtomicBoolean cancelled = new AtomicBoolean();

    ApprovalSigningRequest(Executor executor, Consumer<ApprovalSigner.Result> completion) {
        this.executor = executor;
        this.completion = new AtomicReference<>(completion);
    }

    boolean isPending() { return completion.get() != null; }

    void finish(ApprovalSigner.Result result) {
        var callback = completion.getAndSet(null);
        if (callback != null) {
            executor.execute(() -> callback.accept(cancelled.get() ? ApprovalSigner.Refusal.DECLINED : result));
        }
    }

    @Override public void cancel() {
        cancelled.set(true);
        finish(ApprovalSigner.Refusal.DECLINED);
    }
}
