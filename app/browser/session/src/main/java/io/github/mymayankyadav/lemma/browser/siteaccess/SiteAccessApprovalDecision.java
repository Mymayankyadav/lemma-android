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
    private final long answerBy;
    private long shownAt = -1;
    private boolean authenticating;
    private boolean finished;
    private CompletableFuture<T> signing;
    private T awaitingFocus;

    SiteAccessApprovalDecision(LongSupplier now, Executor dispatch, BooleanSupplier focused,
            BooleanSupplier ownerPresent, Runnable update, BiConsumer<T, Failure> complete) {
        this(now, dispatch, focused, ownerPresent, update, complete, Long.MAX_VALUE);
    }

    SiteAccessApprovalDecision(LongSupplier now, Executor dispatch, BooleanSupplier focused,
            BooleanSupplier ownerPresent, Runnable update, BiConsumer<T, Failure> complete, long answerBy) {
        this.now = now;
        this.dispatch = dispatch;
        this.focused = focused;
        this.ownerPresent = ownerPresent;
        this.update = update;
        this.complete = complete;
        this.answerBy = answerBy;
    }

    void presented(long firstDraw) {
        if (finished || shownAt >= 0) return;
        shownAt = firstDraw;
        refresh();
    }

    long remainingMillis() {
        long instant = now.getAsLong();
        long window = shownAt < 0 ? TIMEOUT_MS : TIMEOUT_MS - (instant - shownAt);
        return Math.max(0, Math.min(window, answerBy - instant));
    }

    long nextUpdateMillis() {
        if (finished || (shownAt < 0 && answerBy == Long.MAX_VALUE)) return 0;
        long remaining = remainingMillis();
        if (remaining == 0) return 1;
        if (shownAt < 0) return (remaining - 1) % 1_000 + 1;
        long elapsed = now.getAsLong() - shownAt;
        if (elapsed < TAP_GUARD_MS) return Math.min(TAP_GUARD_MS - elapsed, remaining);
        return (remaining - 1) % 1_000 + 1;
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
