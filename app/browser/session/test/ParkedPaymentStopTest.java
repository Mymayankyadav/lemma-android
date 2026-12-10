package io.github.mymayankyadav.lemma.browser.session;

import io.github.mymayankyadav.lemma.gateway.CommandGateway;
import io.github.mymayankyadav.lemma.gateway.keys.SignedDeviceResult;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** Exercises the real Stop policy read while the owner keeps checkout and the AI window is closed. */
public final class ParkedPaymentStopTest {
    private static final Instant NOW = Instant.parse("2026-12-07T12:00:00Z");
    private static final CommandGateway.Policy ACTIVE = new CommandGateway.Policy(true, 7);

    public static void main(String[] args) throws Exception {
        checkoutWaitsForFirstProof();
        localStopAfterParking();
        unchangedPolicyKeepsNewAuthorization();
        endingParkedSessionPreservesNewAuthorization();
        remoteStopWithoutNotification(new CommandGateway.Policy(false, ACTIVE.epoch()));
        remoteStopWithoutNotification(new CommandGateway.Policy(true, ACTIVE.epoch() + 1));
        unavailablePolicyFailsClosed();
        stalledPolicyFailsClosed();
        closingTheSeatStopsPolling();
        System.out.println("A19_PARKED_PAYMENT_STOP_PASS");
    }

    private static void checkoutWaitsForFirstProof() throws Exception {
        var release = new CountDownLatch(1);
        try (var fixture = new Fixture()) {
            fixture.backend.stopPolicy = () -> awaitPolicyRead(release);
            try (var payment = fixture.parkAndMonitor()) {
                check(fixture.backend.polls.poll(2, TimeUnit.SECONDS) != null, "The first Core lookup never started");
                check(!payment.getAsBoolean(), "Checkout was allowed before the retained session was verified");
                release.countDown();
                awaitState(payment, true, "Checkout stayed disabled after the session was verified");
            }
        } finally {
            release.countDown();
        }
    }

    private static void localStopAfterParking() throws Exception {
        try (var fixture = new Fixture(); var payment = fixture.parkAndMonitor()) {
            awaitState(payment, true, "Closing the AI lease must preserve the owner's checkout after Core confirms it");
            fixture.gateway.stopLocal();
            check(!payment.getAsBoolean(), "Local Stop left the parked payment authorized");
        }
    }

    private static void unchangedPolicyKeepsNewAuthorization() throws Exception {
        try (var fixture = new Fixture(); var payment = fixture.parkAndMonitor()) {
            check(fixture.backend.polls.poll(2, TimeUnit.SECONDS) != null, "The parked permit never checked Core policy");
            var pending = fixture.gateway.beginAuthorization();
            check(fixture.backend.polls.poll(2, TimeUnit.SECONDS) != null, "The parked permit never refreshed its authority");
            awaitState(payment, true, "An unchanged enabled policy must preserve the parked checkout");
            fixture.checkParked();

            var authorized = pending.complete(newPermit());
            try (var lease = fixture.open(authorized)) {
                check(authorized.current() && fixture.gateway.hasWindows() && payment.getAsBoolean(),
                        "A routine parked checkout poll withdrew an independent owner authorization");
            }
        }
    }

    private static void endingParkedSessionPreservesNewAuthorization() throws Exception {
        try (var fixture = new Fixture(); var payment = fixture.parkAndMonitor()) {
            awaitState(payment, true, "The parked checkout never received its first Core proof");
            var bound = fixture.gateway.beginAuthorization().complete(newPermit());
            var pending = fixture.gateway.beginAuthorization();
            fixture.retainedSessionCurrent = false;
            awaitState(payment, false, "The ended session left its parked payment authorized");
            check(bound.current(), "Ending the parked checkout invalidated an independent permit");
            var authorized = pending.complete(newPermit());
            try (var lease = fixture.open(authorized)) {
                check(authorized.current() && fixture.gateway.hasWindows() && !payment.getAsBoolean(),
                        "Ending the parked checkout interfered with starting the newer browser session");
            }
        }
    }

    private static void remoteStopWithoutNotification(CommandGateway.Policy revoked) throws Exception {
        try (var fixture = new Fixture(); var payment = fixture.parkAndMonitor()) {
            awaitState(payment, true, "The parked owner did not start checking an active policy");
            fixture.backend.stopPolicy = () -> revoked;
            awaitState(payment, false, "A physical payment still had authority after Core Stop");
            fixture.checkParked();
        }
    }

    private static void unavailablePolicyFailsClosed() throws Exception {
        try (var fixture = new Fixture(); var payment = fixture.parkAndMonitor()) {
            awaitState(payment, true, "The parked checkout never received its first Core proof");
            fixture.backend.stopPolicy = () -> { throw new IOException("Offline fixture"); };
            awaitState(payment, false, "An unavailable policy left the parked payment authorized");
            fixture.checkParked();
        }
    }

    private static void stalledPolicyFailsClosed() throws Exception {
        var started = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var fixture = new Fixture(); var payment = fixture.parkAndMonitor()) {
            awaitState(payment, true, "The parked checkout never received its first Core proof");
            fixture.backend.stopPolicy = () -> {
                started.countDown();
                try {
                    return awaitPolicyRead(release);
                } finally {
                    interrupted.countDown();
                }
            };
            check(started.await(2, TimeUnit.SECONDS), "The delayed Core refresh did not start");
            check(interrupted.await(3, TimeUnit.SECONDS), "The watchdog did not retire the stalled refresh");
            check(!payment.getAsBoolean(), "A stalled Core refresh left the parked payment authorized");
            fixture.checkParked();
        } finally {
            release.countDown();
        }
    }

    private static CommandGateway.Policy awaitPolicyRead(CountDownLatch release) throws IOException {
        try {
            if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Fixture did not release the read");
            return ACTIVE;
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IOException("Fixture read interrupted", stopped);
        }
    }

    private static void closingTheSeatStopsPolling() throws Exception {
        try (var fixture = new Fixture(); var payment = fixture.parkAndMonitor()) {
            check(fixture.backend.polls.poll(2, TimeUnit.SECONDS) != null, "The payment monitor never polled");
            awaitState(payment, true, "The parked checkout never received its first Core proof");
            payment.close();
            check(fixture.approval.current() && !payment.getAsBoolean(), "Closing only the watcher did not withdraw payment authority");
            // A read may already have started when the host closed the monitor.
            if (fixture.backend.polls.poll(1_300, TimeUnit.MILLISECONDS) != null) {
                check(fixture.backend.polls.poll(1_300, TimeUnit.MILLISECONDS) == null, "The closed monitor continued polling");
            }
            fixture.checkParked();
        }
    }

    private static void awaitState(BooleanSupplier payment, boolean expected, String failure) throws InterruptedException {
        long deadline = Fixture.elapsed() + 4_000;
        while (payment.getAsBoolean() != expected && Fixture.elapsed() < deadline) Thread.sleep(10);
        check(payment.getAsBoolean() == expected && Fixture.elapsed() < deadline, failure);
    }

    private static CommandGateway.Permit newPermit() {
        return new CommandGateway.Permit(CommandGateway.Mode.DRIVE, UUID.randomUUID(), null, null,
                ACTIVE.epoch(), NOW.plusSeconds(900));
    }

    private static final class Fixture implements AutoCloseable {
        private final Backend backend = new Backend();
        private final CommandGateway gateway = new CommandGateway(
                new CommandGateway.Phone(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()),
                backend, (context, bytes) -> { throw new AssertionError("No signature is requested"); },
                Clock.fixed(NOW, ZoneOffset.UTC), ignored -> {});
        private final CommandGateway.Permit permit = newPermit();
        private final CommandGateway.AuthorizedPermit approval = gateway.beginAuthorization().complete(permit);
        private volatile boolean retainedSessionCurrent = true;

        private OwnerPaymentStopMonitor parkAndMonitor() throws InterruptedException {
            try (var lease = open(approval)) {
                check(backend.firstDrain.await(2, TimeUnit.SECONDS), "The original AI lease never checked its policy");
            }
            checkParked();
            check(approval.current(), "The original owner's permit did not survive the AI lease closure");
            var authority = OwnerPaymentSignals.beforeDeadline(permit.ends(), () -> NOW, Fixture::elapsed, approval::current);
            return new OwnerPaymentStopMonitor(() -> {
                var policy = backend.readParkedPolicy();
                return retainedSessionCurrent && policy.enabled() && policy.epoch() == permit.epoch();
            }, authority, Fixture::elapsed);
        }

        private CommandGateway.Lease open(CommandGateway.AuthorizedPermit authorized) {
            return gateway.open(authorized, new CommandGateway.Recipient() {
                public CompletableFuture<CommandGateway.Outcome> run(CommandGateway.Work work) { throw new AssertionError("No work is dispatched"); }
                public void stopped() {}
            });
        }

        private void checkParked() {
            check(!gateway.hasWindows() && !backend.subscribed && backend.subscriptions.get() == 1,
                    "Owner Stop polling reopened the command window or Realtime subscription");
        }

        private static long elapsed() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()); }

        @Override public void close() { gateway.close(); }
    }

    @FunctionalInterface
    private interface PolicyRead {
        CommandGateway.Policy read() throws IOException;
    }

    private static final class Backend implements CommandGateway.Backend {
        private final CountDownLatch firstDrain = new CountDownLatch(1);
        private final LinkedBlockingQueue<Boolean> polls = new LinkedBlockingQueue<>();
        private final AtomicInteger subscriptions = new AtomicInteger();
        private volatile boolean subscribed;
        private volatile PolicyRead stopPolicy = () -> ACTIVE;

        public boolean signedIn(CommandGateway.Phone ignored) { return true; }
        public CommandGateway.Policy policy(CommandGateway.Phone ignored) throws IOException {
            return subscribed ? ACTIVE : readParkedPolicy();
        }
        private CommandGateway.Policy readParkedPolicy() throws IOException {
            polls.add(true);
            return stopPolicy.read();
        }
        public List<CommandGateway.Queued> pending(CommandGateway.Phone ignored) {
            firstDrain.countDown();
            return Collections.emptyList();
        }
        public CommandGateway.Authority authority(CommandGateway.Phone ignored, CommandGateway.Queued queued, CommandGateway.Permit permit) { throw new AssertionError("No command is dispatched"); }
        public CommandGateway.Claimed claim(CommandGateway.Phone ignored, CommandGateway.Queued queued) { throw new AssertionError("No command is claimed"); }
        public Instant claimedAt(CommandGateway.Phone ignored, CommandGateway.Queued queued) { throw new AssertionError("No claim"); }
        public void upload(CommandGateway.Phone ignored, SignedDeviceResult result) { throw new AssertionError("No receipt is uploaded"); }
        public AutoCloseable subscribe(CommandGateway.Phone ignored, Runnable wake) {
            subscriptions.incrementAndGet();
            subscribed = true;
            return () -> subscribed = false;
        }
    }

    private static void check(boolean passed, String message) {
        if (!passed) throw new AssertionError(message);
    }
}
