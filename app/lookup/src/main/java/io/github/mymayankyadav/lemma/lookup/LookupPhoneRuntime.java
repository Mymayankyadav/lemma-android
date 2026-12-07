package io.github.mymayankyadav.lemma.lookup;

import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.AccessRequest;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.Connection;
import io.github.mymayankyadav.lemma.gateway.CommandGateway;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Authorization;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.AuthorizedPermit;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode;
import java.io.IOException;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/** Couples a notification review to the enrolled first-party connection that read it. */
public final class LookupPhoneRuntime implements LookupService.Runtime {
    interface PhoneConnection {
        CommandGateway commands();
        boolean current();
        List<AccessRequest> requests() throws IOException;
        AuthorizedPermit approve(Authorization authorization, AccessRequest request) throws IOException;
        boolean stopLocal();
        void notifyCoreOfStop() throws IOException;
    }

    private record EnrolledPhone(AndroidLifeGateway gateway, Connection connection) implements PhoneConnection {
        @Override public CommandGateway commands() { return connection.commands(); }
        @Override public boolean current() { return gateway.current(connection); }
        @Override public List<AccessRequest> requests() throws IOException { return gateway.requests(connection); }
        @Override public AuthorizedPermit approve(Authorization authorization, AccessRequest request) throws IOException {
            return gateway.approveLookup(connection, authorization, request);
        }
        @Override public boolean stopLocal() { return gateway.stopLocal(connection); }
        @Override public void notifyCoreOfStop() throws IOException { gateway.notifyCoreOfStop(connection); }
    }

    private final Callable<PhoneConnection> connect;
    private final Executor io;
    private final Clock clock;

    public static void install(AndroidLifeGateway gateway, Executor io) {
        Objects.requireNonNull(gateway);
        LookupService.install(new LookupPhoneRuntime(() -> new EnrolledPhone(gateway, gateway.connect()),
                io, Clock.systemUTC()));
    }

    LookupPhoneRuntime(Callable<PhoneConnection> connect, Executor io, Clock clock) {
        this.connect = Objects.requireNonNull(connect);
        this.io = Objects.requireNonNull(io);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override public CompletionStage<LookupService.Review> pending(UUID requestId) {
        return background(() -> {
            var phone = connect.call();
            var request = phone.requests().stream()
                    .filter(row -> row.mode() == Mode.LOOKUP && row.id().equals(requestId))
                    .findFirst().orElse(null);
            if (request == null || !current(phone, request)) return null;
            return new LookupService.Review(request, () -> current(phone, request), () -> confirm(phone, request));
        });
    }

    private CompletionStage<LookupService.Authorized> confirm(PhoneConnection phone, AccessRequest request) {
        if (!current(phone, request)) return CompletableFuture.completedFuture(null);
        // Capture the local Stop generation at the owner's tap, before scheduling a network mutation.
        var authorization = phone.commands().beginAuthorization();
        return background(() -> {
            if (!current(phone, request)) return null;
            var approved = phone.approve(authorization, request);
            if (approved == null || !phone.current() || !approved.current()) return null;
            return lookupWindow(phone, request, approved);
        });
    }

    private LookupService.Authorized lookupWindow(PhoneConnection phone, AccessRequest request,
            AuthorizedPermit approved) {
        var stillHeld = new AtomicBoolean(true);
        // The installed contract pin cannot run v2 recipes. A6 still delivers the signed unsupported result.
        var approval = new LookupWindow.Approval(approved.permit(), request.minutes(), Set.of());
        return new LookupService.Authorized(request.id(), approval, (permit, recipient) -> {
            if (!stillHeld.get() || !phone.current() || !approved.permit().equals(permit)) {
                throw new IllegalStateException("Lookup approval is unavailable");
            }
            return phone.commands().open(approved, recipient);
        }, null, false, () -> stillHeld.get() && phone.current() && approved.current(),
                () -> stop(phone), () -> stillHeld.set(false));
    }

    private boolean current(PhoneConnection phone, AccessRequest request) {
        return phone.current() && clock.instant().isBefore(request.expires());
    }

    private void stop(PhoneConnection phone) {
        if (!phone.stopLocal()) return;
        background(() -> {
            phone.notifyCoreOfStop();
            return null;
        });
    }

    private <T> CompletableFuture<T> background(Callable<T> work) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return work.call();
            } catch (Exception unavailable) {
                throw new CompletionException(unavailable);
            }
        }, io);
    }
}
