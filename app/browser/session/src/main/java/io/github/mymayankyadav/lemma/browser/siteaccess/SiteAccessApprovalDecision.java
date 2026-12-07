package io.github.mymayankyadav.lemma.browser.siteaccess;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** One approval, owned by the sheet's UI thread. */
final class SiteAccessApprovalDecision<T> {
    static final long TAP_GUARD_MS = 400;
    static final long TIMEOUT_MS = 120_000;

    enum Failure { DECLINED, TIMEOUT, INVALID }

    private final LongSupplier now;
    private final Executor dispatch;
    private final BooleanSupplier focused;
    private final BooleanSupplier ownerPresent;
    private final Runnable update;
    private final BiConsumer<T, Failure> complete;
    private long shownAt = -1;
    private boolean authenticating;
    private boolean finished;
    private CompletableFuture<T> signing;
    private T awaitingFocus;

    SiteAccessApprovalDecision(LongSupplier now, Executor dispatch, BooleanSupplier focused,
            BooleanSupplier ownerPresent, Runnable update, BiConsumer<T, Failure> complete) {
        this.now = now;
        this.dispatch = dispatch;
        this.focused = focused;
        this.ownerPresent = ownerPresent;
        this.update = update;
        this.complete = complete;
    }

    void presented(long firstDraw) {
        if (finished || shownAt >= 0) return;
        shownAt = firstDraw;
        refresh();
    }

    long remainingMillis() {
        return shownAt < 0 ? TIMEOUT_MS : Math.max(0, TIMEOUT_MS - (now.getAsLong() - shownAt));
    }

    long nextUpdateMillis() {
        if (shownAt < 0 || finished) return 0;
        long elapsed = now.getAsLong() - shownAt;
        if (elapsed < TAP_GUARD_MS) return TAP_GUARD_MS - elapsed;
        long remaining = remainingMillis();
        return remaining == 0 ? 1 : (remaining - 1) % 1_000 + 1;
    }

    boolean canDecline() {
        return !finished && shownAt >= 0 && now.getAsLong() - shownAt >= TAP_GUARD_MS && remainingMillis() > 0;
    }

    boolean canApprove() { return canDecline() && !authenticating; }

    boolean isAuthenticating() { return authenticating; }

    void decline() {
        if (canDecline()) dismiss();
        else refresh();
    }

    void dismiss() {
        finish(null, remainingMillis() == 0 ? Failure.TIMEOUT : Failure.DECLINED);
    }

    void refresh() {
        if (finished) return;
        if (remainingMillis() == 0) {
            finish(null, Failure.TIMEOUT);
        } else if (awaitingFocus != null && focused.getAsBoolean()) {
            if (!ownerPresent.getAsBoolean() || remainingMillis() == 0) dismiss();
            else if (focused.getAsBoolean()) finish(awaitingFocus, null);
            else update.run();
        } else {
            update.run();
        }
    }

    void approve(Supplier<CompletableFuture<T>> passkey) {
        if (!canApprove()) {
            refresh();
            return;
        }
        if (!focused.getAsBoolean() || !ownerPresent.getAsBoolean()) {
            dismiss();
            return;
        }
        if (!canApprove() || !focused.getAsBoolean()) {
            refresh();
            return;
        }
        authenticating = true;
        update.run();
        if (finished || remainingMillis() == 0) {
            dismiss();
            return;
        }
        try {
            var request = passkey.get();
            if (finished) {
                cancel(request);
                return;
            }
            if (request == null) {
                invalid();
                return;
            }
            signing = request;
            request.whenComplete((approval, failure) -> dispatch.execute(() -> signed(request, approval, failure)));
        } catch (RuntimeException failure) {
            invalid();
        }
    }

    private void invalid() {
        finish(null, remainingMillis() == 0 ? Failure.TIMEOUT : Failure.INVALID);
    }

    private void signed(CompletableFuture<T> request, T approval, Throwable failure) {
        if (finished || signing != request) return;
        signing = null;
        if (remainingMillis() == 0) finish(null, Failure.TIMEOUT);
        else if (failure instanceof CancellationException) dismiss();
        else if (failure != null) finish(null, Failure.INVALID);
        else if (approval == null) dismiss();
        else {
            awaitingFocus = approval;
            refresh();
        }
    }

    private void finish(T approval, Failure failure) {
        if (finished) return;
        finished = true;
        authenticating = false;
        awaitingFocus = null;
        var request = signing;
        signing = null;
        cancel(request);
        complete.accept(approval, failure);
    }

    private static void cancel(CompletableFuture<?> request) {
        try {
            if (request != null) request.cancel(false);
        } catch (RuntimeException ignored) {
            // A late completion from the native prompt still has no active approval.
        }
    }
}
