package io.github.mymayankyadav.lemma.browser.session;

import io.github.mymayankyadav.lemma.gateway.CommandGateway;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.AccessRequest;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Lease;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Outcome;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Permit;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work;
import io.github.mymayankyadav.lemma.gateway.WireValues;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/** Owns the supervised window on the activity thread. Losing visibility revokes it before any I/O. */
public final class BrowserSessionHost implements AutoCloseable {
    private static final java.util.List<String> PRESETS = java.util.Arrays.asList("research", "shopping", "errands", "custom");

    public enum Pause {
        BACKGROUND("left_browser"), MINIMISED("left_browser"), LOCKED("locked"), TAKE_OVER("owner_touch"), EXPIRED("expired"), COMMAND_ENDED("idle");

        public final String wire;
        Pause(String wire) { this.wire = wire; }
    }

    public record Setup(Mode mode, UUID request, UUID client, String task, String preset, boolean history) {
        public Setup {
            if (mode == null || mode == Mode.LOOKUP || task == null || task.trim().isEmpty()
                    || task.codePointCount(0, task.length()) > 200 || !PRESETS.contains(preset)
                    || (request == null) != (client == null)) throw new IllegalArgumentException("Invalid setup");
            task = task.trim();
        }
    }

    public record Attach(String code, String reference, Instant expires) {
        public Attach {
            if (!WireValues.opaque(code) || !WireValues.opaque(reference) || expires == null) {
                throw new IllegalArgumentException("Invalid attachment");
            }
        }

        public String line() { return "Use Lemma's browser_read to attach with code " + code + "."; }

        public URI claudeLink() {
            try {
                return new URI("https", "claude.ai", "/new", "q=" + line(), null);
            } catch (URISyntaxException invalid) {
                throw new IllegalStateException("Invalid Claude attach link", invalid);
            }
        }
    }

    public record Started(Permit permit, Attach attach) {}

    public static final class UpdateRequired extends RuntimeException {
        public UpdateRequired(Throwable cause) { super(cause); }
    }

    public interface Gateway {
        CompletionStage<Started> start(Setup setup);
        CompletionStage<Started> resume(Started paused);
        CompletionStage<UUID> approveAttach(UUID session, String reference, UUID request, UUID client);
        Lease connect(Permit permit, CommandGateway.Recipient kit);
        void pause(UUID session, Pause reason);
        default void sessionEnded(UUID session) {}
        default void bindSiteAccessOwner(BooleanSupplier present) {}
        default boolean siteAccessAuthenticating() { return false; }
        default boolean siteAccessObscuresPage() { return false; }
        default void cancelPending() {}
        /** Stops the account's active windows locally before issuing Core Stop. */
        void stop();
    }

    public interface Surface {
        boolean visibleAndUnlocked();
        void prepare(Setup selection);
        void active(Mode mode);
        void keepScreenOn(boolean on);
        void attach(Attach line);
        void attachApproval(boolean approved);
        void paused(Pause reason);
        void idle();
        void unavailable(boolean canResume);
        default void needsUpdate(boolean canResume) { unavailable(canResume); }
        default void attachNeedsUpdate() { attachApproval(false); }
        default void reviewAttach(AccessRequest request) {}
    }

    @FunctionalInterface
    public interface Kit {
        CompletableFuture<Outcome> execute(Work work);

        default void offered(Permit permit, Attach line) {}

        /** A surface can require an additional owner gesture for a previously trusted chat. */
        default CompletableFuture<Boolean> confirmKnownAttach(Work work) { return null; }

        default boolean mayAttach(Work work) { return true; }

        default void attachAccepted(Work work) {}

        default void pause() {}

        default void end() { pause(); }
    }

    @FunctionalInterface
    public interface Timer {
        AutoCloseable after(long milliseconds, Runnable callback);
    }

    private final Gateway gateway;
    private final Surface surface;
    private final Kit kit;
    private final ApprovalStore approvals;
    private final Clock clock;
    private final Executor ui;
    private final Timer timer;
    private long attempt;
    private Started running;
    private Started paused;
    private AccessRequest pendingAttachRequest;
    private Lease subscription;
    private AutoCloseable expiry;
    private AutoCloseable hideAttach;
    private boolean closed;
    private boolean attachConsumed;
    private CompletableFuture<UUID> attachApproval;
    private UUID approvedAttachGrant;
    private boolean starting;
    private boolean resuming;
    private boolean stopping;
    private boolean historyAllowed;

    public BrowserSessionHost(Gateway gateway, Surface surface, Kit kit, ApprovalStore approvals,
            Clock clock, Executor ui, Timer timer) {
        this.gateway = Objects.requireNonNull(gateway);
        this.surface = Objects.requireNonNull(surface);
        this.kit = Objects.requireNonNull(kit);
        this.approvals = Objects.requireNonNull(approvals);
        this.clock = Objects.requireNonNull(clock);
        this.ui = Objects.requireNonNull(ui);
        this.timer = Objects.requireNonNull(timer);
    }

    /** Only the Start button calls this method. Receiving a request does not approve it. */
    public void start(Setup selection) {
        if (closed || starting || resuming || running != null || !surface.visibleAndUnlocked()) return;
        cancelExpiry();
        paused = null;
        long request = ++attempt;
        starting = true;
        surface.prepare(selection);
        try {
            gateway.start(selection).whenComplete((started, error) -> ui.execute(() -> {
                if (request != attempt || closed || !surface.visibleAndUnlocked()) {
                    if (request == attempt) {
                        starting = false;
                        surface.idle();
                    }
                    if (started != null && started.permit() != null) {
                        notifyPause(started.permit().session(), Pause.BACKGROUND);
                    }
                    return;
                }
                starting = false;
                if (error != null || !matches(started, selection)) {
                    if (started != null && started.permit() != null) {
                        notifyPause(started.permit().session(), Pause.BACKGROUND);
                    }
                    showFailure(error, false);
                    return;
                }
                attachConsumed = false;
                approvedAttachGrant = null;
                historyAllowed = selection.history();
                activate(started);
            }));
        } catch (RuntimeException unavailable) {
            starting = false;
            showFailure(unavailable, false);
        }
    }

    private boolean matches(Started started, Setup selection) {
        if (started == null || started.permit() == null) return false;
        Permit permit = started.permit();
        Instant now = clock.instant();
        Attach line = started.attach();
        return permit.mode() == selection.mode() && permit.session() != null
                && now.isBefore(permit.ends()) && !permit.ends().isAfter(now.plusSeconds(900))
                && (selection.request() != null
                    ? selection.client().equals(permit.client()) && permit.grant() != null && line == null
                    : permit.client() == null && line != null && now.isBefore(line.expires())
                        && !line.expires().isAfter(now.plusSeconds(300))
                        && !line.expires().isAfter(permit.ends()));
    }

    private void activate(Started started) {
        running = started;
        Permit permit = started.permit();
        try {
            approvals.save(permit);
            Lease opened = gateway.connect(permit, new CommandGateway.Recipient() {
                @Override public CompletableFuture<Outcome> run(Work work) {
                    var result = new CompletableFuture<Outcome>();
                    ui.execute(() -> {
                        if (result.isDone() || !mayRoute(started, work)) {
                            result.complete(Outcome.refused("owner_required"));
                            return;
                        }
                        if (work.command().kind() == CommandGateway.Kind.ATTACH) {
                            attachAfterApproval(started, work, result);
                            return;
                        }
                        if (work.command().kind() == CommandGateway.Kind.HISTORY && !historyAllowed) {
                            result.complete(Outcome.refused("denied"));
                            return;
                        }
                        try {
                            // Keep this predicate live for every later native effect of an admitted command.
                            var guarded = new Work(work.command(), work.claim(), work.permit(), () ->
                                    work.active().getAsBoolean() && !gateway.siteAccessObscuresPage());
                            var answer = kit.execute(guarded);
                            result.whenComplete((ignored, failure) -> {
                                if (result.isCancelled()) ui.execute(() -> {
                                    if (running == started) pause(Pause.COMMAND_ENDED);
                                    answer.cancel(false);
                                });
                            });
                            answer.whenComplete((value, error) -> ui.execute(() -> {
                                if (result.isDone()) return;
                                if (work.command().kind() != CommandGateway.Kind.ACT && !mayRoute(started, work)) {
                                    result.complete(Outcome.refused("owner_required"));
                                } else if (error == null) result.complete(value);
                                else result.completeExceptionally(error);
                            }));
                        } catch (RuntimeException unavailable) {
                            result.complete(Outcome.refused("offline"));
                        }
                    });
                    return result;
                }

                @Override public void stopped() {
                    ui.execute(() -> {
                        if (running == started && !stopping) {
                            pendingAttachRequest = null;
                            detach(started, false, true);
                            gateway.sessionEnded(started.permit().session());
                            surface.paused(Pause.EXPIRED);
                        }
                    });
                }
            });
            if (running != started) {
                release(opened);
                return;
            }
            subscription = Objects.requireNonNull(opened);
            cancelExpiry();
            expiry = after(permit.ends(), () -> pause(Pause.EXPIRED));
            surface.active(permit.mode());
            surface.keepScreenOn(permit.mode() == Mode.DRIVE);
            if (!attachConsumed && started.attach() != null && clock.instant().isBefore(started.attach().expires())) {
                surface.attach(started.attach());
                kit.offered(permit, started.attach());
                hideAttach = after(started.attach().expires(), () -> surface.attach(null));
            }
            if (pendingAttachRequest != null && mayApproveAttach(pendingAttachRequest)) {
                surface.reviewAttach(pendingAttachRequest);
            }
        } catch (RuntimeException unavailable) {
            pause(Pause.BACKGROUND);
            surface.unavailable(paused != null && clock.instant().isBefore(permit.ends()));
        }
    }

    private boolean mayRoute(Started started, Work work) {
        return running == started && surface.visibleAndUnlocked() && !gateway.siteAccessObscuresPage()
                && started.permit().equals(work.permit())
                && approvals.allows(started.permit()) && work.active().getAsBoolean();
    }

    private void attachAfterApproval(Started started, Work work, CompletableFuture<Outcome> result) {
        var pending = attachApproval;
        if (pending == null) {
            confirmAttach(started, work, result);
            return;
        }
        // Core can enqueue the command as soon as it commits the grant, before replying to the phone.
        pending.whenComplete((grant, failure) -> {
            if (result.isDone()) return;
            if (failure != null || grant == null || !mayRoute(started, work)) {
                result.complete(Outcome.refused("owner_required"));
            } else {
                confirmAttach(started, work, result);
            }
        });
    }

    private void confirmAttach(Started started, Work work, CompletableFuture<Outcome> result) {
        Outcome refusal = checkAttach(started, work);
        if (refusal != null) {
            result.complete(refusal);
            return;
        }
        var confirmation = approvedAttachGrant == null ? kit.confirmKnownAttach(work) : null;
        if (confirmation == null) {
            result.complete(acceptAttach(started, work));
            return;
        }
        confirmation.whenComplete((accepted, failure) -> ui.execute(() -> {
            if (result.isDone()) return;
            if (failure != null || !Boolean.TRUE.equals(accepted) || !mayRoute(started, work)) {
                result.complete(Outcome.refused("owner_required"));
                return;
            }
            var changed = checkAttach(started, work);
            result.complete(changed == null ? acceptAttach(started, work) : changed);
        }));
    }

    private Outcome checkAttach(Started started, Work work) {
        if (!kit.mayAttach(work)) return Outcome.refused("owner_required");
        Attach line = started.attach();
        var args = work.claim().args();
        if (attachConsumed || line == null || !clock.instant().isBefore(line.expires()) || args.length() != 1
                || !line.reference().equals(args.opt("attach_ref"))) return Outcome.refused("expired");
        if (approvedAttachGrant != null && !approvedAttachGrant.equals(work.command().grant())) {
            return Outcome.refused("denied");
        }
        return null;
    }

    private Outcome acceptAttach(Started started, Work work) {
        attachConsumed = true;
        surface.attach(null);
        var payload = new org.json.JSONObject();
        WireValues.put(payload, "kind", "session");
        WireValues.put(payload, "session_id", started.permit().session().toString());
        kit.attachAccepted(work);
        return Outcome.done(payload);
    }

    private AutoCloseable after(Instant deadline, Runnable callback) {
        long left = Duration.between(clock.instant(), deadline).toMillis();
        return timer.after(Math.max(0, left), callback);
    }

    UUID pendingSession() {
        Started session = running != null ? running : paused;
        return session == null ? null : session.permit().session();
    }

    public void pause(Pause reason) {
        attempt++;
        boolean ended = reason == Pause.EXPIRED;
        Started prior = ended && running == null ? paused : running;
        boolean interruptedStart = starting;
        if (starting || resuming) gateway.cancelPending();
        starting = false;
        resuming = false;
        if (prior == null) {
            if (interruptedStart) surface.idle();
            return;
        }
        boolean drainActions = reason == Pause.BACKGROUND || reason == Pause.MINIMISED
                || reason == Pause.LOCKED || reason == Pause.TAKE_OVER;
        paused = ended ? null : prior;
        if (ended) pendingAttachRequest = null;
        detach(prior, drainActions, ended);
        surface.paused(reason);
        notifyPause(prior.permit().session(), reason);
    }

    private void notifyPause(UUID session, Pause reason) {
        try {
            gateway.pause(session, reason);
        } catch (RuntimeException unavailable) {
            // The local permit is already closed when Core cannot be reached.
        }
    }

    public void stop() {
        if (stopping) return;
        stopping = true;
        Started previous = running == null ? paused : running;
        attempt++;
        starting = false;
        resuming = false;
        paused = null;
        pendingAttachRequest = null;
        try {
            // The account-wide revocation must see the browser lease before it is released.
            gateway.stop();
        } catch (RuntimeException unavailable) {
            // Core delivery does not control local cleanup.
        } finally {
            try {
                if (previous != null) detach(previous, false, true);
            } finally {
                stopping = false;
                surface.idle();
            }
        }
    }

    @Override public void close() {
        closed = true;
        pause(Pause.EXPIRED);
    }

    public boolean mayShare(Attach attach) {
        return attach != null && !attachConsumed && running != null && running.attach() == attach
                && surface.visibleAndUnlocked() && clock.instant().isBefore(attach.expires())
                && approvals.allows(running.permit());
    }

    /** Retain the authenticated notification through focus loss and explicit owner resume. */
    public boolean requestAttach(AccessRequest request) {
        var session = running != null ? running : paused;
        if (closed || session == null || session.attach() == null || attachConsumed || approvedAttachGrant != null
                || !"attach".equals(request.flow()) || request.mode() != session.permit().mode()
                || !session.permit().session().equals(request.session())
                || !clock.instant().isBefore(request.expires()) || !clock.instant().isBefore(session.attach().expires())) {
            return false;
        }
        pendingAttachRequest = request;
        if (mayApproveAttach(request)) surface.reviewAttach(request);
        return true;
    }

    public boolean mayApproveAttach(AccessRequest request) {
        Started current = running;
        if (closed || attachApproval != null || approvedAttachGrant != null || current == null || current.attach() == null) {
            return false;
        }
        return "attach".equals(request.flow()) && current.permit().session().equals(request.session())
                && current.permit().mode() == request.mode() && clock.instant().isBefore(request.expires())
                && mayShare(current.attach());
    }

    /** Confirms an unfamiliar chat against the original attach session, without starting a new session. */
    public void approveAttach(AccessRequest request) {
        if (!mayApproveAttach(request)) return;
        pendingAttachRequest = null;
        Started current = running;
        var pending = new CompletableFuture<UUID>();
        attachApproval = pending;
        try {
            gateway.approveAttach(current.permit().session(), current.attach().reference(), request.id(), request.client())
                    .whenComplete((grant, failure) -> ui.execute(() -> {
                        if (running != current || attachApproval != pending) return;
                        finishAttachApproval(pending, failure == null && mayShare(current.attach()) ? grant : null, failure);
                    }));
        } catch (RuntimeException unavailable) {
            finishAttachApproval(pending, null, unavailable);
        }
    }

    private void finishAttachApproval(CompletableFuture<UUID> pending, UUID grant, Throwable failure) {
        attachApproval = null;
        approvedAttachGrant = grant;
        pending.complete(grant);
        if (updateRequired(failure)) surface.attachNeedsUpdate();
        else surface.attachApproval(grant != null);
    }

    public void resume() {
        Started previous = paused;
        if (closed || starting || resuming || running != null || previous == null || !surface.visibleAndUnlocked()) {
            return;
        }
        if (!clock.instant().isBefore(previous.permit().ends())) {
            pause(Pause.EXPIRED);
            return;
        }
        long request = ++attempt;
        resuming = true;
        try {
            gateway.resume(previous).whenComplete((started, error) -> ui.execute(() -> {
                if (request != attempt || closed || !surface.visibleAndUnlocked()) {
                    if (request == attempt) resuming = false;
                    boolean reused = running != null && running.permit().session().equals(previous.permit().session())
                            || resuming && paused == previous;
                    if (started != null && !reused) notifyPause(previous.permit().session(), Pause.BACKGROUND);
                    return;
                }
                resuming = false;
                if (error != null || started == null || !previous.permit().equals(started.permit())
                        || !Objects.equals(previous.attach(), started.attach())
                        || !clock.instant().isBefore(started.permit().ends())) {
                    if (started != null) notifyPause(previous.permit().session(), Pause.BACKGROUND);
                    showFailure(error, clock.instant().isBefore(previous.permit().ends()));
                    return;
                }
                paused = null;
                activate(started);
            }));
        } catch (RuntimeException unavailable) {
            resuming = false;
            showFailure(unavailable, clock.instant().isBefore(previous.permit().ends()));
        }
    }

    private void showFailure(Throwable error, boolean canResume) {
        if (updateRequired(error)) surface.needsUpdate(canResume);
        else surface.unavailable(canResume);
    }

    static boolean updateRequired(Throwable error) {
        while (error instanceof CompletionException && error.getCause() != null) error = error.getCause();
        return error instanceof UpdateRequired;
    }

    private void detach(Started previous, boolean drainActions, boolean endSeat) {
        running = null;
        var pending = attachApproval;
        attachApproval = null;
        if (pending != null) pending.complete(null);
        approvals.revoke(previous.permit().session());
        Lease lease = subscription;
        subscription = null;
        if (lease != null && drainActions) {
            try {
                // Revoke command authority before the Kit reports the already applied steps.
                lease.pause();
            } catch (RuntimeException unavailable) {
                release(lease);
            }
        } else {
            release(lease);
        }
        if (endSeat) cancelExpiry();
        release(hideAttach);
        hideAttach = null;
        surface.attach(null);
        surface.keepScreenOn(false);
        if (endSeat) kit.end();
        else kit.pause();
    }

    private void cancelExpiry() {
        release(expiry);
        expiry = null;
    }

    private static void release(AutoCloseable handle) {
        if (handle == null) return;
        try {
            handle.close();
        } catch (Exception ignored) {
            // Local approval has already been revoked.
        }
    }
}
