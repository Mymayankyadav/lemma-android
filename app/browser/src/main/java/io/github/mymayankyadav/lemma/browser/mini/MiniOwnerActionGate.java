package io.github.mymayankyadav.lemma.browser.mini;

import java.util.Objects;

/** Keeps a native menu tap bound to its target while the owner-facing page becomes ready. */
final class MiniOwnerActionGate {
    enum Decision { NONE, WAIT, RUN, CANCEL }
    private Object target;
    private long deadline;

    void arm(Object target, long now) { arm(target, now, 2_000); }

    void arm(Object target, long now, long timeout) {
        this.target = Objects.requireNonNull(target);
        deadline = now + timeout;
    }

    Decision poll(Object current, boolean ownerReady, long now) {
        return poll(current, ownerReady, true, now);
    }

    Decision poll(Object current, boolean ownerReady, boolean pageReady, long now) {
        if (target == null) return Decision.NONE;
        if (!target.equals(current) || now >= deadline) {
            cancel();
            return Decision.CANCEL;
        }
        if (!ownerReady || !pageReady) return Decision.WAIT;
        cancel();
        return Decision.RUN;
    }

    void cancel() { target = null; }
}
