package io.github.mymayankyadav.lemma.browser.mini;

import java.util.Objects;

/** A native menu tap can wait briefly for its own popup to return focus, but cannot change targets. */
final class MiniOwnerActionGate {
    enum Decision { NONE, WAIT, RUN, CANCEL }
    private String target;
    private long deadline;

    void arm(String target, long now) {
        this.target = Objects.requireNonNull(target);
        deadline = now + 2_000;
    }

    Decision poll(String current, boolean ownerReady, long now) {
        if (target == null) return Decision.NONE;
        if (!target.equals(current) || now >= deadline) {
            cancel();
            return Decision.CANCEL;
        }
        if (!ownerReady) return Decision.WAIT;
        cancel();
        return Decision.RUN;
    }

    void cancel() { target = null; }
}
