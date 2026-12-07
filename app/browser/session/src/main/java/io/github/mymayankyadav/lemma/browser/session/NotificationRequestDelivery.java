package io.github.mymayankyadav.lemma.browser.session;

import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** UI-thread handoff from an authenticated request read to the visible owner review. */
public final class NotificationRequestDelivery<T> implements AutoCloseable {
    private final Function<UUID, ? extends CompletionStage<T>> read;
    private final BooleanSupplier visible;
    private final BiConsumer<T, Throwable> deliver;
    private final Executor ui;
    private Pending<T> pending;
    private boolean closed;

    private static final class Pending<T> {
        final UUID id;
        boolean reading, loaded;
        T value;
        Throwable failure;
        Pending(UUID id) { this.id = id; }
    }

    public NotificationRequestDelivery(Function<UUID, ? extends CompletionStage<T>> read,
                                       BooleanSupplier visible, BiConsumer<T, Throwable> deliver, Executor ui) {
        this.read = read;
        this.visible = visible;
        this.deliver = deliver;
        this.ui = ui;
    }

    public void request(UUID id) {
        if (closed) return;
        pending = id == null ? null : new Pending<>(id);
        visibilityChanged();
    }

    public void visibilityChanged() {
        Pending<T> current = pending;
        if (closed || current == null || !visible.getAsBoolean()) return;
        if (current.loaded) {
            pending = null;
            deliver.accept(current.value, current.failure);
        } else if (!current.reading) {
            current.reading = true;
            try {
                read.apply(current.id).whenComplete((value, failure) ->
                        ui.execute(() -> completed(current, value, failure)));
            } catch (RuntimeException failure) {
                completed(current, null, failure);
            }
        }
    }

    private void completed(Pending<T> current, T value, Throwable failure) {
        if (closed || pending != current) return;
        current.value = value;
        current.failure = failure;
        current.loaded = true;
        // Keep the exact reply while hidden; returning consumes it once, with no extra network read.
        visibilityChanged();
    }

    @Override public void close() {
        closed = true;
        pending = null;
    }
}
