package io.github.mymayankyadav.lemma.browser.session;

import io.github.mymayankyadav.lemma.gateway.CommandGateway.Permit;
import java.time.Clock;
import java.util.Objects;
import java.util.UUID;

/** The current, owner-approved Watch or Drive permit. It never survives a process restart. */
public final class ApprovalStore {
    private final Clock clock;
    private Permit current;

    public ApprovalStore(Clock clock) {
        this.clock = Objects.requireNonNull(clock);
    }

    synchronized void save(Permit permit) {
        if (permit.session() == null || !clock.instant().isBefore(permit.ends())) {
            throw new IllegalArgumentException("Invalid browser approval");
        }
        current = permit;
    }

    synchronized boolean allows(Permit permit) {
        return permit.equals(current) && clock.instant().isBefore(permit.ends());
    }

    synchronized void revoke(UUID session) {
        if (current != null && current.session().equals(session)) current = null;
    }
}
