package io.github.mymayankyadav.lemma.gateway;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import io.github.mymayankyadav.lemma.gateway.keys.SignedDeviceResult;
import org.json.JSONObject;

/** First-party phone command boundary. Neither message transport confers authority to do work. */
public final class CommandGateway implements AutoCloseable {
    public enum Mode {
        WATCH("life.watch"), DRIVE("life.browser"), LOOKUP("life.lookup");

        public final String scope;
        Mode(String scope) { this.scope = scope; }
    }

    public enum Kind {
        ATTACH, NEXT, SNAPSHOT, TABS, HISTORY, ACT, TAB, LOOKUP
    }

    public enum Refusal {
        DEVICE, VERSION, EXPIRED, NONCE, SESSION, GRANT, POLICY, STOPPED, CLAIM, RESULT, UNAVAILABLE
    }

    public record Phone(UUID owner, UUID device, UUID key, UUID authSession) {}
    public record Permit(Mode mode, UUID session, UUID client, UUID grant, long epoch, Instant ends) {
        public Permit {
            Objects.requireNonNull(mode);
            Objects.requireNonNull(ends);
            if (epoch < 0 || (mode == Mode.LOOKUP
                    ? session != null || client == null || grant == null
                    : session == null || (grant != null && client == null))) {
                throw new IllegalArgumentException("Invalid command window");
            }
        }
    }

    /** Local approval captured when the owner begins the first-party window request. */
    public final class Authorization {
        private final Object generation;
        private final Object pendingGeneration;

        private final BooleanSupplier ownerIntent;

        private Authorization(Object generation, Object pendingGeneration, BooleanSupplier ownerIntent) {
            this.generation = generation;
            this.pendingGeneration = pendingGeneration;
            this.ownerIntent = ownerIntent;
        }

        boolean currentFor(CommandGateway gateway) {
            return gateway == CommandGateway.this && backend.signedIn(phone) && !closed
                    && generation == authorizationGeneration && pendingGeneration == pendingAuthorizationGeneration
                    && ownerIntent.getAsBoolean();
        }

        /** Called with the verified Core receipt for that same request. */
        public AuthorizedPermit complete(Permit permit) {
            Objects.requireNonNull(permit);
            synchronized (lock) {
                if (!currentFor(CommandGateway.this)) throw new IllegalStateException("Phone access is unavailable");
                var boundIntent = ownerIntent instanceof OwnerIntentFence.Ticket ticket ? ticket.bind() : ownerIntent;
                var approved = new AuthorizedPermit(generation, permit, boundIntent);
                if (!approved.current()) throw new IllegalStateException("Phone access is unavailable");
                return approved;
            }
        }
    }

    public final class AuthorizedPermit {
        private final Object generation;
        private final Permit permit;

        private final BooleanSupplier ownerIntent;

        private AuthorizedPermit(Object generation, Permit permit, BooleanSupplier ownerIntent) {
            this.generation = generation;
            this.permit = permit;
            this.ownerIntent = ownerIntent;
        }

        public Permit permit() { return permit; }

        public boolean current() {
            return ownerIntent.getAsBoolean() && backend.signedIn(phone) && permitCurrent(generation, permit);
        }

        boolean currentFor(CommandGateway gateway) {
            return gateway == CommandGateway.this && current();
        }
    }

    public record Policy(boolean enabled, long epoch) {}
    public record Session(UUID id, UUID device, UUID key, UUID client, Mode mode, long epoch,
            String state, Instant ends) {}
    public record Grant(UUID id, UUID client, String scope, long epoch, Instant begins, Instant ends,
            boolean revoked) {}
    public record Queued(UUID id, UUID owner, UUID device, UUID key, UUID session, UUID grant, long epoch,
            long version, int protocol, Kind kind, Instant issued, Instant expires, String nonce) {}
    public record Claimed(UUID id, UUID device, UUID session, int protocol, Kind kind, Instant issued,
            Instant expires, String nonce, JSONObject args) {}
    public record Authority(Policy policy, Session session, Grant grant) {}
    public record Work(Queued command, Claimed claim, Permit permit, BooleanSupplier active) {}
    public record Outcome(String status, JSONObject payload) {
        public static Outcome refused(String code) {
            return new Outcome("refused", json("code", code));
        }

        public static Outcome done(JSONObject payload) {
            return new Outcome("done", payload);
        }
    }

    public interface Backend {
        boolean signedIn(Phone phone);
        Policy policy(Phone phone) throws IOException;
        List<Queued> pending(Phone phone) throws IOException;
        Authority authority(Phone phone, Queued command, Permit local) throws IOException;
        Claimed claim(Phone phone, Queued command) throws IOException;
        void upload(Phone phone, SignedDeviceResult result) throws IOException;
        AutoCloseable subscribe(Phone phone, Runnable wake);
    }

    @FunctionalInterface
    public interface Signer {
        SignedDeviceResult sign(SignedDeviceResult.Context context, byte[] json) throws GeneralSecurityException;
    }

    public interface Recipient {
        CompletableFuture<Outcome> run(Work work);
        /** Called immediately on the thread that revoked the window. Must never wait for network I/O. */
        void stopped();
    }

    public interface Lease extends AutoCloseable {
        /** Revoke execution and allow only the current Drive ACT to finish reporting step outcomes. */
        void pause();
        @Override void close();
    }

    private enum WindowState { OPEN, PAUSED, CLOSED }

    public final class Window implements Lease {
        private final Permit permit;
        private final Object generation;
        private final Recipient recipient;
        private final BooleanSupplier ownerIntent;
        private volatile WindowState state = WindowState.OPEN;
        private ScheduledFuture<?> expiration;

        private Window(AuthorizedPermit approved, Recipient recipient) {
            this.permit = approved.permit;
            this.generation = approved.generation;
            this.recipient = recipient;
            this.ownerIntent = approved.ownerIntent;
        }

        public boolean active() {
            return permitCurrent() && state == WindowState.OPEN;
        }

        private boolean permitCurrent() {
            return ownerIntent.getAsBoolean() && CommandGateway.this.permitCurrent(generation, permit);
        }

        @Override
        public void pause() {
            endWindows(Collections.singletonList(this), true);
        }

        @Override
        public void close() {
            endWindows(Collections.singletonList(this));
        }
    }

    private static final int MAX_NONCES = 2048;
    private static final Duration MAX_TIMER_DELAY = Duration.ofMillis(Long.MAX_VALUE);
    private final Object lock = new Object();
    private final Phone phone;
    private final Backend backend;
    private final Signer signer;
    private final Clock clock;
    private final Consumer<Refusal> rejected;
    private final Runnable revokeOwnerIntents;
    private final List<Window> windows = new ArrayList<>();
    private final Map<String, Instant> used = new HashMap<>();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2), new ThreadPoolExecutor.DiscardPolicy());
    private final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "lemma-gateway-timer");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean dirty = new AtomicBoolean();
    private final AtomicBoolean draining = new AtomicBoolean();
    private final AtomicBoolean stopPending = new AtomicBoolean();
    private final AtomicBoolean checkingStop = new AtomicBoolean();
    private AutoCloseable subscription;
    private ScheduledFuture<?> authCheck;
    private Window inFlightAct;
    private volatile Object authorizationGeneration = new Object();
    private volatile Object pendingAuthorizationGeneration = new Object();
    private volatile long stoppedThrough = -1;
    private volatile boolean closed;

    public CommandGateway(Phone phone, Backend backend, Signer signer, Clock clock, Consumer<Refusal> rejected) {
        this(phone, backend, signer, clock, rejected, () -> {});
    }

    CommandGateway(Phone phone, Backend backend, Signer signer, Clock clock, Consumer<Refusal> rejected,
            Runnable revokeOwnerIntents) {
        this.phone = Objects.requireNonNull(phone);
        this.backend = Objects.requireNonNull(backend);
        this.signer = Objects.requireNonNull(signer);
        this.clock = Objects.requireNonNull(clock);
        this.rejected = Objects.requireNonNull(rejected);
        this.revokeOwnerIntents = Objects.requireNonNull(revokeOwnerIntents);
        timers.setRemoveOnCancelPolicy(true);
    }

    public Authorization beginAuthorization() { return beginAuthorization(() -> true); }

    /** Carries an owner tap captured before enrollment or a queued worker can begin. */
    public Authorization beginAuthorization(BooleanSupplier ownerIntent) {
        Objects.requireNonNull(ownerIntent);
        synchronized (lock) {
            if (closed || !ownerIntent.getAsBoolean()) throw new IllegalStateException("Phone access is unavailable");
            return new Authorization(authorizationGeneration, pendingAuthorizationGeneration, ownerIntent);
        }
    }

    /** Stop cancels every outstanding confirmation without revoking an already verified receipt. */
    void cancelPendingAuthorizations() {
        synchronized (lock) {
            pendingAuthorizationGeneration = new Object();
        }
    }

    public Window open(AuthorizedPermit approved, Recipient recipient) {
        Window window = new Window(Objects.requireNonNull(approved), Objects.requireNonNull(recipient));
        Permit permit = approved.permit();
        synchronized (lock) {
            if (!window.active() || !backend.signedIn(phone)) {
                throw new IllegalStateException("Phone access is unavailable");
            }
            if (windows.stream().anyMatch(existing -> existing.permit.mode() == Mode.LOOKUP
                    ? permit.mode() == Mode.LOOKUP : permit.mode() != Mode.LOOKUP)) {
                throw new IllegalStateException("A phone window is already open");
            }
            windows.add(window);
            try {
                if (subscription == null) subscription = Objects.requireNonNull(backend.subscribe(phone, this::wake));
            } catch (RuntimeException unavailable) {
                windows.remove(window);
                throw unavailable;
            }
            var remaining = Duration.between(clock.instant(), permit.ends());
            long delay = remaining.compareTo(MAX_TIMER_DELAY) < 0 ? remaining.toMillis() : Long.MAX_VALUE;
            window.expiration = timers.schedule(window::close, delay, TimeUnit.MILLISECONDS);
            if (authCheck == null) {
                authCheck = timers.scheduleWithFixedDelay(this::verifyWindows, 1, 1, TimeUnit.SECONDS);
            }
        }
        wake();
        return window;
    }

    /** Realtime and FCM both call this. A wake-up never supplies work or keeps the socket alive. */
    public void wake() {
        dirty.set(true);
        if (!closed && draining.compareAndSet(false, true)) worker.execute(this::drain);
    }

    public boolean hasWindows() {
        synchronized (lock) {
            return windows.stream().anyMatch(Window::active);
        }
    }

    /** Core Stop reports the new generation, which can be used for fresh approvals after re-enabling. */
    public void stopBefore(long newEpoch) {
        if (newEpoch < 0) return;
        List<Window> ending = new ArrayList<>();
        synchronized (lock) {
            stoppedThrough = Math.max(stoppedThrough, newEpoch - 1);
            for (Window window : windows) {
                if (window.permit.epoch() < newEpoch) ending.add(window);
            }
        }
        endWindows(ending);
    }

    /** Owner Stop or sign-out revokes local work before any server call. */
    public void stopLocal() {
        List<Window> ending;
        synchronized (lock) {
            authorizationGeneration = new Object();
            ending = new ArrayList<>(windows);
        }
        endWindows(ending);
    }

    /** Authenticated FCM delivery with no owner field is verified against Core before applying Stop. */
    public void checkStop() {
        cancelPendingAuthorizations();
        stopPending.set(true);
        if (!closed && checkingStop.compareAndSet(false, true)) {
            // Stop must not be queued behind a kit operation or an upload.
            Thread control = new Thread(this::verifyStops, "lemma-gateway-stop");
            control.setDaemon(true);
            control.start();
        }
    }

    private void verifyStops() {
        try {
            while (stopPending.getAndSet(false) && !closed) {
                ScheduledFuture<?> deadline;
                synchronized (lock) {
                    if (closed) return;
                    // A stalled Core read cannot hold a local window open after a Stop wake.
                    deadline = timers.schedule(this::closeOnUnverifiedStop, 2, TimeUnit.SECONDS);
                }
                Policy policy = null;
                try {
                    if (backend.signedIn(phone)) policy = backend.policy(phone);
                } catch (IOException | RuntimeException unavailable) {
                    // Fall back to closing the local windows if Core cannot confirm the owner's epoch.
                } finally {
                    deadline.cancel(false);
                }
                if (policy == null || policy.epoch() < 0) {
                    closeOnUnverifiedStop();
                } else {
                    stopBefore(policy.epoch());
                }
            }
        } finally {
            checkingStop.set(false);
            if (!closed && stopPending.get()) checkStop();
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            if (closed) return;
            closed = true;
        }
        stopLocal();
        worker.shutdownNow();
        timers.shutdownNow();
    }

    private void endWindows(List<Window> ending) {
        endWindows(ending, false);
    }

    private void endWindows(List<Window> ending, boolean pause) {
        var ended = new ArrayList<Window>();
        synchronized (lock) {
            for (var window : ending) {
                if (window.state == WindowState.OPEN) {
                    window.state = pause && inFlightAct == window ? WindowState.PAUSED : WindowState.CLOSED;
                    windows.remove(window);
                    window.expiration.cancel(false);
                    ended.add(window);
                } else if (!pause) {
                    window.state = WindowState.CLOSED;
                }
            }
            if (windows.isEmpty()) {
                if (authCheck != null) {
                    authCheck.cancel(false);
                    authCheck = null;
                }
                if (subscription != null) {
                    try {
                        subscription.close();
                    } catch (Exception ignore) {
                        // All local permits were already revoked.
                    }
                    subscription = null;
                }
            }
        }
        for (var window : ended) {
            try {
                window.recipient.stopped();
            } catch (RuntimeException ignore) {
                // A host callback cannot prevent the other hosts from observing Stop.
            }
        }
    }

    private void closeOnUnverifiedStop() {
        List<Window> ending;
        synchronized (lock) {
            if (!closed) revokeOwnerIntents.run();
            authorizationGeneration = new Object();
            ending = new ArrayList<>(windows);
            // A paused window is detached from Realtime and may still owe an ACT receipt.
            if (inFlightAct != null && !ending.contains(inFlightAct)) ending.add(inFlightAct);
        }
        endWindows(ending);
    }

    private void verifyWindows() {
        var current = windowSnapshot();
        if (current.isEmpty()) return;
        boolean signedIn;
        try {
            signedIn = backend.signedIn(phone);
        } catch (RuntimeException unavailable) {
            signedIn = false;
        }
        if (!signedIn) endWindows(current);
        else endWindows(current.stream().filter(window -> !window.active()).collect(Collectors.toList()));
    }

    private void drain() {
        try {
            while (dirty.getAndSet(false) && !closed) {
                List<Window> active = windowSnapshot();
                if (active.isEmpty()) continue;
                try {
                    if (!backend.signedIn(phone)) {
                        endWindows(active);
                        continue;
                    }
                    endWindows(active.stream().filter(window -> !window.active()).collect(Collectors.toList()));
                    if (active.stream().noneMatch(Window::active)) continue;
                    Policy policy = backend.policy(phone);
                    if (policy == null) {
                        rejected.accept(Refusal.POLICY);
                        continue;
                    }
                    if (!policy.enabled()) {
                        stopBefore(policy.epoch());
                        continue;
                    }
                    endWindows(active.stream().filter(window -> window.permit.epoch() != policy.epoch())
                            .collect(Collectors.toList()));
                    if (active.stream().noneMatch(Window::active)) continue;
                    for (Queued command : backend.pending(phone)) {
                        Window window = choose(command, active);
                        if (window == null) {
                            rejected.accept(Refusal.SESSION);
                        } else {
                            handle(window, command);
                        }
                    }
                } catch (IOException | RuntimeException unavailable) {
                    rejected.accept(Refusal.UNAVAILABLE);
                }
            }
        } finally {
            draining.set(false);
            if (dirty.get() && !closed) wake();
        }
    }

    private List<Window> windowSnapshot() {
        synchronized (lock) {
            return new ArrayList<>(windows);
        }
    }

    private Window choose(Queued command, List<Window> active) {
        for (Window window : active) {
            Permit permit = window.permit;
            if (command.kind() == Kind.LOOKUP ? permit.mode() == Mode.LOOKUP
                    : permit.mode() != Mode.LOOKUP && (command.kind() == Kind.ATTACH
                    || Objects.equals(command.session(), permit.session()))) return window;
        }
        return null;
    }

    private void handle(Window window, Queued command) throws IOException {
        Permit permit = window.permit;
        Refusal refusal = check(window, command);
        if (refusal != null) {
            rejected.accept(refusal);
            return;
        }
        Authority authority = backend.authority(phone, command, permit);
        refusal = checkAuthority(window, command, authority);
        if (refusal != null) {
            rejected.accept(refusal);
            return;
        }
        if (!live(window, command)) return;
        Claimed claim = backend.claim(phone, command);
        if (!matching(command, claim)) {
            rejected.accept(Refusal.CLAIM);
            return;
        }
        used.put("id/" + command.id(), command.expires());
        used.put("nonce/" + command.nonce(), command.expires());
        boolean act = command.kind() == Kind.ACT;
        if (!startResult(window, command, act)) {
            rejected.accept(Refusal.STOPPED);
            return;
        }
        try {
            finishResult(window, command, claim, act);
        } finally {
            if (act) {
                synchronized (lock) { inFlightAct = null; }
            }
        }
    }

    private boolean startResult(Window window, Queued command, boolean act) {
        synchronized (lock) {
            if (!live(window, command)) return false;
            if (act) inFlightAct = window;
            return true;
        }
    }

    private void finishResult(Window window, Queued command, Claimed claim, boolean act) throws IOException {
        Outcome outcome;
        CompletableFuture<Outcome> result = null;
        try {
            result = window.recipient.run(new Work(command, claim, window.permit, () -> live(window, command)));
            outcome = await(window, command, result, act);
        } catch (ExecutionException | RuntimeException failed) {
            outcome = Outcome.refused("offline");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            outcome = null;
        } finally {
            if (result != null && !result.isDone()) result.cancel(false);
        }
        if (outcome == null || !canFinish(window, command, act)) return;
        try {
            SignedDeviceResult.Context context = new SignedDeviceResult.Context(phone.owner(), phone.device(),
                    command.id(), command.session());
            byte[] bytes = ResultWire.encode(command, outcome, clock.instant());
            boolean steps = act && ResultWire.stepReceipt(claim, bytes);
            if (!canFinish(window, command, steps)) return;
            SignedDeviceResult signed = signer.sign(context, bytes);
            if (signed == null || !context.equals(signed.context()) || !Arrays.equals(bytes, signed.resultUtf8())) {
                rejected.accept(Refusal.RESULT);
                return;
            }
            upload(window, command, signed, steps);
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            rejected.accept(Refusal.RESULT);
        }
    }

    private void upload(Window window, Queued command, SignedDeviceResult receipt, boolean steps) throws IOException {
        for (int attempt = 0; attempt < 2 && canFinish(window, command, steps); attempt++) {
            try {
                backend.upload(phone, receipt);
                return;
            } catch (IOException unavailable) {
                if (attempt == 1 || unavailable instanceof CoreAccess.Unavailable response
                        && response.status < 500 && response.status != 408) throw unavailable;
                // Core accepts the same result and signature if the original response was lost.
            }
        }
    }

    private Outcome await(Window window, Queued command, CompletableFuture<Outcome> result, boolean act)
            throws InterruptedException, ExecutionException {
        while (canFinish(window, command, act)) {
            try {
                return result.get(100, TimeUnit.MILLISECONDS);
            } catch (TimeoutException waiting) {
                // Poll the local permit so Stop also works during an unfinished kit future.
            }
        }
        return null;
    }

    private Refusal check(Window window, Queued command) {
        if (!window.active() || window.permit.epoch() <= stoppedThrough || !backend.signedIn(phone)) {
            return Refusal.STOPPED;
        }
        if (!phone.owner().equals(command.owner()) || !phone.device().equals(command.device())
                || !phone.key().equals(command.key())) return Refusal.DEVICE;
        boolean v2 = command.kind() == Kind.LOOKUP || command.kind() == Kind.TAB;
        if (command.kind() == null || command.version() < 1 || command.protocol() != (v2 ? 2 : 1)) {
            return Refusal.VERSION;
        }
        Instant now = clock.instant();
        if (command.issued() == null || command.expires() == null || command.issued().isAfter(now)
                || !command.expires().isAfter(now) || !command.expires().isAfter(command.issued())
                || Duration.between(command.issued(), command.expires()).compareTo(Duration.ofMinutes(5)) > 0) {
            return Refusal.EXPIRED;
        }
        used.values().removeIf(expiry -> !expiry.isAfter(now));
        if (command.id() == null || !WireValues.opaque(command.nonce()) || used.size() >= 2 * MAX_NONCES
                || used.containsKey("id/" + command.id()) || used.containsKey("nonce/" + command.nonce())) {
            return Refusal.NONCE;
        }
        if (command.epoch() != window.permit.epoch()) return Refusal.POLICY;
        if (command.kind() == Kind.ATTACH ? command.session() != null : command.session() == null) {
            return Refusal.SESSION;
        }
        if (window.permit.mode() == Mode.WATCH && (command.kind() == Kind.ACT || command.kind() == Kind.TAB)) {
            return Refusal.SESSION;
        }
        return null;
    }

    private Refusal checkAuthority(Window window, Queued command, Authority authority) {
        Instant now = clock.instant();
        Permit permit = window.permit;
        if (authority == null || authority.policy() == null || !authority.policy().enabled()
                || authority.policy().epoch() != command.epoch()) return Refusal.POLICY;
        Session session = authority.session();
        UUID expectedSession = command.kind() == Kind.ATTACH ? permit.session() : command.session();
        if (session == null || !expectedSession.equals(session.id()) || session.mode() != permit.mode()
                || !phone.device().equals(session.device()) || !phone.key().equals(session.key())
                || session.epoch() != command.epoch() || !session.ends().isAfter(now)
                || !("active".equals(session.state()) || command.kind() == Kind.ATTACH
                    && "waiting_for_chat".equals(session.state()))) return Refusal.SESSION;
        Grant grant = authority.grant();
        if (grant == null || command.grant() == null || !command.grant().equals(grant.id()) || grant.revoked()
                || grant.epoch() != command.epoch() || !permit.mode().scope.equals(grant.scope())
                || grant.begins().isAfter(now) || !grant.ends().isAfter(now)
                || (session.client() == null ? command.kind() != Kind.ATTACH : !session.client().equals(grant.client()))
                || (permit.client() != null && !permit.client().equals(grant.client()))
                || (permit.grant() != null && !permit.grant().equals(grant.id()))) return Refusal.GRANT;
        return null;
    }

    private boolean live(Window window, Queued command) {
        return command.expires().isAfter(clock.instant()) && backend.signedIn(phone) && window.active();
    }

    private boolean permitCurrent(Object generation, Permit permit) {
        return !closed && permit.epoch() > stoppedThrough && clock.instant().isBefore(permit.ends())
                && generation == authorizationGeneration;
    }

    private boolean canFinish(Window window, Queued command, boolean allowPaused) {
        if (!command.expires().isAfter(clock.instant()) || !backend.signedIn(phone) || !window.permitCurrent()) {
            return false;
        }
        WindowState state = window.state;
        return state == WindowState.OPEN || allowPaused && state == WindowState.PAUSED;
    }

    private static boolean matching(Queued queued, Claimed claimed) {
        // The claim RPC emits whole-second timestamps while the table retains fractions.
        return claimed != null && queued.id().equals(claimed.id()) && queued.device().equals(claimed.device())
                && Objects.equals(queued.session(), claimed.session()) && queued.protocol() == claimed.protocol()
                && queued.kind() == claimed.kind() && claimed.issued() != null && claimed.expires() != null
                && queued.issued().getEpochSecond() == claimed.issued().getEpochSecond()
                && queued.expires().getEpochSecond() == claimed.expires().getEpochSecond()
                && queued.nonce().equals(claimed.nonce()) && claimed.args() != null;
    }

    static JSONObject json(String key, Object value) {
        return WireValues.put(new JSONObject(), key, value);
    }
}
