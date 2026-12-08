package io.github.mymayankyadav.lemma.browser.session;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class OwnerPaymentSignalsTest {
    public static void main(String[] args) throws Exception {
        stopsOnlyTheCurrentSeat();
        stopsSessionWhenPaymentCleanupFails();
        expiresAgainstBothClocksAndCannotReopen();
        stopRevokesAnOtherwiseCurrentParkedPayment();
        System.out.println("OwnerPaymentSignalsTest passed");
    }

    private static void stopsOnlyTheCurrentSeat() throws Exception {
        var closed = new AtomicInteger();
        var stopped = new AtomicInteger();
        var otherStopped = new AtomicInteger();
        var activity = new Object();
        var otherActivity = new Object();

        var old = OwnerPaymentSignals.register(activity, closed::incrementAndGet);
        try (var current = OwnerPaymentSignals.register(activity, stopped::incrementAndGet);
                var other = OwnerPaymentSignals.register(otherActivity, otherStopped::incrementAndGet)) {
            old.close();
            OwnerPaymentSignals.stop(activity, () -> {});
            OwnerPaymentSignals.stop(activity, () -> {});
            if (closed.get() != 0 || stopped.get() != 1 || otherStopped.get() != 0) {
                throw new AssertionError("Stop must use only the current activity and retire its signal once");
            }
        }
        OwnerPaymentSignals.stop(otherActivity, () -> {});
        if (otherStopped.get() != 0) throw new AssertionError("A retired seat cannot report an owner cancellation");
    }

    private static void stopsSessionWhenPaymentCleanupFails() throws Exception {
        var activity = new Object();
        var calls = new ArrayList<String>();
        try (var payment = OwnerPaymentSignals.register(activity, () -> {
            calls.add("payment");
            throw new IllegalStateException("Fixture: payment cleanup failed");
        })) {
            OwnerPaymentSignals.stop(activity, () -> calls.add("session"));
            OwnerPaymentSignals.stop(activity, () -> calls.add("session"));
        }
        if (!calls.equals(List.of("payment", "session", "session"))) {
            throw new AssertionError("Payment cleanup failure skipped Stop or left the payment signal active");
        }
    }

    private static void expiresAgainstBothClocksAndCannotReopen() {
        var started = Instant.parse("2026-12-07T12:00:00Z");
        var expiresAt = started.plusSeconds(5);
        var wall = new AtomicReference<>(started);
        var elapsed = new AtomicLong(20_000);
        var wallGate = OwnerPaymentSignals.beforeDeadline(expiresAt, wall::get, elapsed::get, () -> true);
        var elapsedGate = OwnerPaymentSignals.beforeDeadline(expiresAt, wall::get, elapsed::get, () -> true);
        if (!wallGate.getAsBoolean() || !elapsedGate.getAsBoolean()) throw new AssertionError("A fresh checkout was refused");

        wall.set(expiresAt);
        if (wallGate.getAsBoolean()) throw new AssertionError("A tap at the signed deadline is expired");
        wall.set(started.minusSeconds(60));
        if (wallGate.getAsBoolean()) throw new AssertionError("Clock rollback restored an expired tap window");
        elapsed.set(25_000);
        if (elapsedGate.getAsBoolean()) throw new AssertionError("Clock rollback prolonged the native tap window");
    }

    private static void stopRevokesAnOtherwiseCurrentParkedPayment() {
        var now = Instant.parse("2026-12-07T12:00:00Z");
        var authority = new AtomicBoolean(true);
        var payment = OwnerPaymentSignals.beforeDeadline(now.plusSeconds(900), () -> now, () -> 20_000, authority::get);
        if (!payment.getAsBoolean()) throw new AssertionError("Parking itself ended the owner's authorization");
        authority.set(false);
        if (payment.getAsBoolean()) throw new AssertionError("Account Stop left a parked payment active");
        authority.set(true);
        if (payment.getAsBoolean()) throw new AssertionError("A later authorization revived an old parked checkout");
    }
}
