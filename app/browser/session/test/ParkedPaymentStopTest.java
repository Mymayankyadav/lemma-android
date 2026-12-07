package io.github.mymayankyadav.lemma.browser.session;

import io.github.mymayankyadav.lemma.gateway.CommandGateway;
import io.github.mymayankyadav.lemma.gateway.keys.SignedDeviceResult;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Exercises the real authorization's Stop epoch after its command lease has been released. */
public final class ParkedPaymentStopTest {
    public static void main(String[] args) {
        for (boolean remote : new boolean[]{false, true}) verify(remote);
        System.out.println("A19_PARKED_PAYMENT_STOP_PASS");
    }

    private static void verify(boolean remote) {
        var now = Instant.parse("2026-12-07T12:00:00Z");
        var phone = new CommandGateway.Phone(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var backend = new CommandGateway.Backend() {
            public boolean signedIn(CommandGateway.Phone ignored) { return true; }
            public CommandGateway.Policy policy(CommandGateway.Phone ignored) { return new CommandGateway.Policy(true, 7); }
            public List<CommandGateway.Queued> pending(CommandGateway.Phone ignored) { return Collections.emptyList(); }
            public CommandGateway.Authority authority(CommandGateway.Phone ignored, CommandGateway.Queued queued, CommandGateway.Permit permit) { throw new AssertionError("No command is dispatched"); }
            public CommandGateway.Claimed claim(CommandGateway.Phone ignored, CommandGateway.Queued queued) { throw new AssertionError("No command is claimed"); }
            public void upload(CommandGateway.Phone ignored, SignedDeviceResult result) { throw new AssertionError("No receipt is uploaded"); }
            public AutoCloseable subscribe(CommandGateway.Phone ignored, Runnable wake) { return () -> {}; }
        };
        try (var gateway = new CommandGateway(phone, backend, (context, bytes) -> { throw new AssertionError("No signature is requested"); },
                Clock.fixed(now, ZoneOffset.UTC), ignored -> {})) {
            var permit = new CommandGateway.Permit(CommandGateway.Mode.DRIVE, UUID.randomUUID(), null, null, 7, now.plusSeconds(900));
            var approval = gateway.beginAuthorization().complete(permit);
            var lease = gateway.open(approval, new CommandGateway.Recipient() {
                public CompletableFuture<CommandGateway.Outcome> run(CommandGateway.Work work) { throw new AssertionError("No work is dispatched"); }
                public void stopped() {}
            });
            var payment = OwnerPaymentSignals.beforeDeadline(permit.ends(), () -> now, () -> 20_000, approval::current);
            lease.close();
            if (!payment.getAsBoolean()) throw new AssertionError("Closing the AI lease must preserve the owner handover");
            if (remote) gateway.stopBefore(8); else gateway.stopLocal();
            if (payment.getAsBoolean()) throw new AssertionError("An account Stop must end the parked owner's payment authority");
        }
    }
}
