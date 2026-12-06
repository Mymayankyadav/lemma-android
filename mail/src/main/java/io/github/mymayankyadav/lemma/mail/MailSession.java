package io.github.mymayankyadav.lemma.mail;

import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Revokes live native mail views as soon as their Lemma session changes. */
public final class MailSession implements AutoCloseable {
    private static final Set<MailSession> VIEWS = new CopyOnWriteArraySet<>();

    private final BooleanSupplier current;
    private final Consumer<Runnable> dispatch;
    private final Runnable invalidate;
    private final AtomicBoolean revoked = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();

    private MailSession(BooleanSupplier current, Consumer<Runnable> dispatch, Runnable invalidate) {
        this.current = current;
        this.dispatch = dispatch;
        this.invalidate = invalidate;
    }

    static MailSession watch(BooleanSupplier current, Consumer<Runnable> dispatch, Runnable invalidate) {
        MailSession view = new MailSession(current, dispatch, invalidate);
        VIEWS.add(view);
        view.check();
        return view;
    }

    /** Called by the native session host after each saved, refreshed or cleared session. */
    public static void changed() {
        for (MailSession view : VIEWS) view.check();
    }

    boolean active() {
        return !closed.get() && !revoked.get();
    }

    private void check() {
        if (!active() || current.getAsBoolean() || !revoked.compareAndSet(false, true)) return;
        VIEWS.remove(this);
        // Record revocation before posting to the UI. A switch back to the old owner must not
        // resurrect its old inbox or a late worker response while this callback is queued.
        dispatch.accept(() -> {
            if (!closed.get()) invalidate.run();
        });
    }

    @Override public void close() {
        closed.set(true);
        VIEWS.remove(this);
    }
}
