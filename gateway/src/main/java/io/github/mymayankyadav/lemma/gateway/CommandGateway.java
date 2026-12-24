package io.github.mymayankyadav.lemma.gateway;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import io.github.mymayankyadav.lemma.gateway.keys.SignedDeviceResult;
import org.json.JSONException;
import org.json.JSONObject;

/** First-party phone command boundary. Neither message transport confers authority to do work. */
public final class CommandGateway implements AutoCloseable {
    public enum Mode {
        WATCH("life.watch"), DRIVE("life.browser"), LOOKUP("life.lookup");

        public final String scope;
        Mode(String scope) { this.scope = scope; }
    }

    public enum Kind {
        ATTACH, NEXT, SNAPSHOT, TABS, HISTORY, ACT, TAB, LOOKUP, SCREENSHOT,
        SITE_ACCESS_LIST, SITE_ACCESS_REVOKE, SITE_ACCESS_REQUEST;

        public boolean siteAccess() {
            return this == SITE_ACCESS_LIST || this == SITE_ACCESS_REVOKE || this == SITE_ACCESS_REQUEST;
        }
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
    public record SiteAccessWork(Queued command, Claimed claim, BooleanSupplier current) {}
    public static final class Outcome {
        private final String status;
        private final JSONObject payload;
        private final Work completedFill;
        private final String frozenPayload;
        private final String imageBase64;

        public Outcome(String status, JSONObject payload) {
            this(status, payload, null);
        }

        private Outcome(String status, JSONObject payload, Work completedFill) {
            this(status, payload, completedFill, null);
        }

        private Outcome(String status, JSONObject payload, Work completedFill, String imageBase64) {
            this.imageBase64 = imageBase64;
            this.status = status;
            this.completedFill = completedFill;
            this.frozenPayload = completedFill == null ? null : payload.toString();
            this.payload = completedFill == null ? payload : null;
        }

        /** Called by the native ACT receipt after it joined each filled step to its verified A18 proof. */
        public static Outcome auditedFill(Work work, String status, JSONObject payload) {
            if (work.command().kind() != Kind.ACT || !work.active().getAsBoolean()) return refused("offline");
            return new Outcome(status, payload, work);
        }

        public String status() { return status; }
        public JSONObject payload() {
            if (frozenPayload == null) return payload;
            try {
                return new JSONObject(frozenPayload);
            } catch (JSONException malformed) {
                throw new IllegalStateException("Invalid audited receipt", malformed);
            }
        }

        public static Outcome refused(String code) {
            return new Outcome("refused", json("code", code));
        }

        /** A masked screenshot is bound to one active Drive read. Only ResultWire may emit the image. */
        public static Outcome screenshot(Work work, JSONObject envelope) {
            if (work.command().kind() != Kind.SCREENSHOT || work.command().protocol() != 3
                    || work.permit().mode() != Mode.DRIVE || !work.active().getAsBoolean()) return refused("denied");
            try {
                JSONObject payload = envelope.getJSONObject("payload");
                JSONObject image = payload.getJSONObject("image");
                String data = WireValues.text(envelope, "image_base64");
                long size = WireValues.integer(image, "bytes");
                if (envelope.length() != 2 || !"screenshot".equals(payload.opt("kind"))
                        || !"image/jpeg".equals(image.opt("mime")) || image.length() != 2
                        || size < 4 || size > 1_000_000 || data.length() != 4 * ((size + 2) / 3)) {
                    return refused("invalid_request");
                }
                byte[] jpeg = java.util.Base64.getDecoder().decode(data);
                if (jpeg.length != size || jpeg[0] != (byte) 0xff || jpeg[1] != (byte) 0xd8
                        || jpeg[jpeg.length - 2] != (byte) 0xff || jpeg[jpeg.length - 1] != (byte) 0xd9) {
                    return refused("invalid_request");
                }
                return new Outcome("done", payload, null, data);
            } catch (JSONException | IllegalArgumentException invalid) {
                return refused("invalid_request");
            }
        }

        String imageBase64() { return imageBase64; }

        public static Outcome done(JSONObject payload) {
            return new Outcome("done", payload);
        }
    }

    public interface Backend {
        boolean signedIn(Phone phone);
        Policy policy(Phone phone) throws IOException;
        List<Queued> pending(Phone phone) throws IOException;
        default List<Queued> pendingSiteAccess(Phone phone) throws IOException { return pending(phone); }
        default Queued pendingSiteAccess(Phone phone, UUID id) throws IOException {
            for (Queued command : pendingSiteAccess(phone)) {
                if (id.equals(command.id())) return command;
            }
            return null;
        }
        Authority authority(Phone phone, Queued command, Permit local) throws IOException;
        Claimed claim(Phone phone, Queued command) throws IOException;
        /** Returns null when Core no longer exposes an active claim for this command. */
        Instant claimedAt(Phone phone, Queued command) throws IOException;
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

    @FunctionalInterface
    public interface SiteAccessRecipient {
        CompletableFuture<Void> run(SiteAccessWork work);
    }

    record SiteInventoryReceipt(UUID id, long version) {}

    @FunctionalInterface
    interface SiteInventoryQueue { SiteInventoryReceipt queue() throws IOException; }

    final class SiteAccessReceiver implements AutoCloseable {
        private final UUID session;
        private final SiteAccessRecipient recipient;

        private SiteAccessReceiver(UUID session, SiteAccessRecipient recipient) {
            this.session = session;
            this.recipient = recipient;
        }

        private boolean registered() {
            return session == null ? this == siteAccess : this == siteAccessRequests;
        }

        @Override
        public void close() {
            synchronized (lock) {
                if (this == siteAccess) siteAccess = null;
                if (this == siteAccessRequests) siteAccessRequests = null;
                closeSubscriptionIfIdle();
            }
        }
    }

    public interface Lease extends AutoCloseable {
        /** Revoke execution and allow only the current Drive ACT to finish reporting step outcomes. */
        void pause();
        @Override void close();
    }

    private static final long CLOCK_RETRY_MILLIS = 250;

    // Only claims whose recipient has never run can wait for a clock read.
    private record AwaitingClock(Queued command, Claimed claim, long failedAtNanos) {}

    private enum WindowState { OPEN, PAUSED, CLOSED }

    public final class Window implements Lease {
        private final Permit permit;
        private final Object generation;
        private final Recipient recipient;
        private final BooleanSupplier ownerIntent;
        private volatile AwaitingClock awaitingClock;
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
    interface FillVerifier {
        boolean verifies(UUID enrollment, String keyId, byte[] frame, byte[] signature);
    }

    private final FillVerifier fillVerifier;
    private final Signer signer;
    private final Clock clock;
    private final Consumer<Refusal> rejected;
    private final Runnable revokeOwnerIntents;
    private final List<Window> windows = new ArrayList<>();
    private final Map<String, Instant> used = new HashMap<>();
    private final Object siteClaims = new Object();
    private final Map<String, Instant> usedSiteAccess = new HashMap<>();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2), new ThreadPoolExecutor.DiscardPolicy());
    private final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "lemma-gateway-timer");
        thread.setDaemon(true);
        return thread;
    });
    // Claim and nonce bookkeeping stays on the drain thread. Only one lookup result can be outstanding.
    private final ExecutorService lookupWorker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean lookupRunning = new AtomicBoolean();
    private final AtomicBoolean dirty = new AtomicBoolean();
    private final AtomicBoolean draining = new AtomicBoolean();
    private final AtomicBoolean stopPending = new AtomicBoolean();
    private final AtomicBoolean checkingStop = new AtomicBoolean();
    private final ExecutorService siteWorker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "lemma-gateway-site-access");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean siteDirty = new AtomicBoolean();
    private final AtomicBoolean siteDraining = new AtomicBoolean();
    private final AtomicInteger siteRevocations = new AtomicInteger();
    private final AtomicBoolean siteRequestInFlight = new AtomicBoolean();
    private volatile SiteAccessReceiver siteAccess;
    private volatile SiteAccessReceiver siteAccessRequests;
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
        this(phone, backend, signer, clock, rejected, revokeOwnerIntents, (id, key, frame, signature) -> false);
    }

    CommandGateway(Phone phone, Backend backend, Signer signer, Clock clock, Consumer<Refusal> rejected,
            Runnable revokeOwnerIntents, FillVerifier fillVerifier) {
        this.fillVerifier = Objects.requireNonNull(fillVerifier);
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
                    ? existing.permit.grant().equals(permit.grant()) && permit.mode() == Mode.LOOKUP
                    : permit.mode() != Mode.LOOKUP)) {
                throw new IllegalStateException("A phone window is already open");
            }
            windows.add(window);
            try {
                subscribe();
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

    /** Enable the sessionless inventory and revoke receiver for this enrolled owner. */
    public AutoCloseable installSiteAccess(SiteAccessRecipient recipient) {
        return registerSiteAccess(null, recipient);
    }

    /** Only the current Drive window can claim a protocol-2 request for this session. */
    public AutoCloseable openSiteAccessRequest(UUID session, SiteAccessRecipient recipient) {
        return registerSiteAccess(Objects.requireNonNull(session), recipient);
    }

    private SiteAccessReceiver registerSiteAccess(UUID session, SiteAccessRecipient recipient) {
        var receiver = new SiteAccessReceiver(session, Objects.requireNonNull(recipient));
        synchronized (lock) {
            if (closed || !backend.signedIn(phone) || (session != null && siteAccess == null)) {
                throw new IllegalStateException("Phone access is unavailable");
            }
            if (session == null ? siteAccess != null : siteAccessRequests != null) {
                throw new IllegalStateException("Site access receiver already installed");
            }
            subscribe();
            if (session == null) siteAccess = receiver;
            else siteAccessRequests = receiver;
        }
        wakeSiteAccess();
        return receiver;
    }

    private void subscribe() {
        if (subscription == null) subscription = Objects.requireNonNull(backend.subscribe(phone, this::wake));
    }

    private void closeSubscriptionIfIdle() {
        if (!windows.isEmpty() || siteAccess != null || siteAccessRequests != null || subscription == null) return;
        try {
            subscription.close();
        } catch (Exception ignore) {
            // The receivers have already been detached.
        }
        subscription = null;
    }

    /** Realtime and FCM both call this. A wake-up never supplies work or keeps the socket alive. */
    public void wake() {
        wakeSiteAccess();
        wakeWindows();
    }

    private void wakeWindows() {
        if (!hasWindows()) return;
        dirty.set(true);
        if (!closed && draining.compareAndSet(false, true)) worker.execute(this::drain);
    }

    void wakeSiteAccess() {
        if (closed || (siteAccess == null && siteAccessRequests == null)) return;
        siteDirty.set(true);
        if (siteDraining.compareAndSet(false, true)) {
            try {
                siteWorker.execute(this::drainSiteAccess);
            } catch (java.util.concurrent.RejectedExecutionException stopped) {
                siteDraining.set(false);
            }
        }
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
            siteAccess = null;
            siteAccessRequests = null;
        }
        stopLocal();
        worker.shutdownNow();
        lookupWorker.shutdownNow();
        siteWorker.shutdownNow();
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
                    window.awaitingClock = null;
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
            }
            closeSubscriptionIfIdle();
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
        else {
            endWindows(current.stream().filter(window -> !window.active()).collect(Collectors.toList()));
            if (current.stream().anyMatch(window -> window.awaitingClock != null)) wakeWindows();
        }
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
                    for (Window window : active) resumeClockRead(window);
                    for (Queued command : backend.pending(phone)) {
                        if (command.kind() != null && command.kind().siteAccess()) continue;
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

    private void drainSiteAccess() {
        try {
            while (siteDirty.getAndSet(false) && !closed) {
                try {
                    if (!backend.signedIn(phone)) return;
                    Policy policy = backend.policy(phone);
                    if (policy == null || !policy.enabled()) continue;
                    var pending = new ArrayList<>(backend.pendingSiteAccess(phone));
                    pending.sort(Comparator.comparing(command -> command.kind() != Kind.SITE_ACCESS_REVOKE));
                    for (Queued command : pending) deliverSiteAccess(command, policy);
                } catch (IOException | RuntimeException unavailable) {
                    rejected.accept(Refusal.UNAVAILABLE);
                }
            }
        } finally {
            siteDraining.set(false);
            if (siteDirty.get()) wakeSiteAccess();
        }
    }

    private void deliverSiteAccess(Queued command, Policy policy) throws IOException {
        Kind kind = command.kind();
        if (kind == null || !kind.siteAccess()) return;
        boolean request = kind == Kind.SITE_ACCESS_REQUEST;
        boolean revoke = kind == Kind.SITE_ACCESS_REVOKE;
        var receiver = request ? siteAccessRequests : siteAccess;
        if (receiver == null || !Objects.equals(receiver.session, command.session())) return;
        if ((!revoke && siteRevocations.get() > 0) || (request && siteRequestInFlight.get())) return;

        SiteAccessWork work;
        synchronized (siteClaims) {
            work = claimSiteAccess(receiver, command, policy);
            if (work == null) return;
            if (revoke) siteRevocations.incrementAndGet();
            if (request) siteRequestInFlight.set(true);
        }

        try {
            if (!work.current().getAsBoolean()) {
                siteAccessFinished(request, revoke);
                return;
            }
            receiver.recipient.run(work).whenComplete((unused, failure) -> {
                siteAccessFinished(request, revoke);
                if (failure != null) rejected.accept(Refusal.RESULT);
            });
        } catch (RuntimeException unavailable) {
            siteAccessFinished(request, revoke);
            rejected.accept(Refusal.UNAVAILABLE);
        }
    }

    private void siteAccessFinished(boolean request, boolean revoke) {
        if (request) siteRequestInFlight.set(false);
        if (revoke) {
            siteRevocations.decrementAndGet();
            wakeWindows();
        }
        if (request || revoke) wakeSiteAccess();
    }

    /** Queue and claim an exact snapshot for the caller that already holds its local store lock. */
    SiteAccessWork claimSiteAccessInventory(SiteInventoryQueue queue) throws IOException {
        synchronized (siteClaims) {
            var receiver = siteAccess;
            if (receiver == null || closed || !backend.signedIn(phone)) throw new IOException("Site access is unavailable");
            Policy policy = backend.policy(phone);
            if (policy == null || !policy.enabled()) throw new IOException("Site access is unavailable");
            if (siteRevocations.get() != 0 || backend.pendingSiteAccess(phone).stream().anyMatch(command ->
                    command.kind() == Kind.SITE_ACCESS_REVOKE && command.epoch() == policy.epoch()
                    && command.expires().isAfter(clock.instant()))) {
                wakeSiteAccess();
                throw new IOException("A site revocation is pending");
            }
            var receipt = queue.queue();
            Queued command = backend.pendingSiteAccess(phone, receipt.id());
            var work = command == null || command.version() != receipt.version() || command.kind() != Kind.SITE_ACCESS_LIST ? null
                    : claimSiteAccess(receiver, command, policy);
            if (work == null) throw new IOException("The site inventory claim is unavailable");
            return work;
        }
    }

    private SiteAccessWork claimSiteAccess(SiteAccessReceiver receiver, Queued command, Policy policy) throws IOException {
        boolean request = command.kind() == Kind.SITE_ACCESS_REQUEST;
        if (!policy.enabled() || policy.epoch() != command.epoch()
                || request != (command.session() != null) || request != (command.grant() != null)) return null;
        Refusal refusal = checkQueued(command, request ? 2 : 1, usedSiteAccess);
        if (refusal != null) {
            rejected.accept(refusal);
            return null;
        }

        var window = request ? siteRequestWindow(command) : null;
        if (request && (window == null || checkAuthority(window, command,
                backend.authority(phone, command, window.permit)) != null)) return null;
        BooleanSupplier current = () -> receiver.registered() && !closed && backend.signedIn(phone)
                && command.epoch() > stoppedThrough && command.expires().isAfter(clock.instant())
                && (!request || (window.active() && window.permit.epoch() == command.epoch()));
        if (!current.getAsBoolean()) return null;
        Claimed claim = backend.claim(phone, command);
        if (!matching(command, claim) || !matchesSiteAccessArgs(claim)) {
            rejected.accept(Refusal.CLAIM);
            return null;
        }
        remember(command, usedSiteAccess);
        return new SiteAccessWork(command, claim, current);
    }

    private Window siteRequestWindow(Queued command) {
        synchronized (lock) {
            for (Window window : windows) {
                if (window.permit.mode() == Mode.DRIVE && command.session().equals(window.permit.session())
                        && window.permit.epoch() == command.epoch() && window.active()) return window;
            }
            return null;
        }
    }

    private static boolean matchesSiteAccessArgs(Claimed claim) {
        try {
            return switch (claim.kind()) {
                case SITE_ACCESS_LIST -> claim.args().length() == 0;
                case SITE_ACCESS_REVOKE -> {
                    WireValues.uuid(claim.args(), "operation_id");
                    yield claim.args().length() == 3 && claim.args().optJSONObject("target") != null
                            && claim.args().opt("revoked_from") instanceof String;
                }
                case SITE_ACCESS_REQUEST -> {
                    WireValues.uuid(claim.args(), "request_id");
                    yield true;
                }
                default -> false;
            };
        } catch (JSONException | IllegalArgumentException malformed) {
            return false;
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
            if (command.kind() == Kind.LOOKUP ? permit.mode() == Mode.LOOKUP && permit.grant().equals(command.grant())
                    : permit.mode() != Mode.LOOKUP && (command.kind() == Kind.ATTACH
                    || Objects.equals(command.session(), permit.session()))) return window;
        }
        return null;
    }

    private void resumeClockRead(Window window) throws IOException {
        var waiting = window.awaitingClock;
        if (waiting == null) return;
        if (!live(window, waiting.command())) {
            window.awaitingClock = null;
            return;
        }
        if (System.nanoTime() - waiting.failedAtNanos() < TimeUnit.MILLISECONDS.toNanos(CLOCK_RETRY_MILLIS)
                || (waiting.command().kind() == Kind.LOOKUP && lookupRunning.get())) return;
        window.awaitingClock = null;
        dispatchClaim(window, waiting.command(), waiting.claim(), true);
    }

    private void handle(Window window, Queued command) throws IOException {
        if (window.awaitingClock != null) return;
        Permit permit = window.permit;
        Refusal refusal = check(window, command);
        if (refusal != null) {
            rejected.accept(refusal);
            return;
        }
        boolean lookup = command.kind() == Kind.LOOKUP;
        if (lookup && lookupRunning.get()) return;
        Authority authority = backend.authority(phone, command, permit);
        refusal = checkAuthority(window, command, authority);
        if (refusal != null) {
            rejected.accept(refusal);
            return;
        }
        if (!live(window, command)) return;
        Claimed claim = backend.claim(phone, command);
        // An ACT row has no args until the claim RPC. Verify the entire Watch batch before dispatch.
        boolean watchAct = permit.mode() == Mode.WATCH && command.kind() == Kind.ACT;
        if (watchAct && claim != null && (!permit.session().equals(claim.session())
                || claim.args() == null)) {
            rejected.accept(Refusal.SESSION);
            return;
        }
        if (!matching(command, claim)) {
            rejected.accept(Refusal.CLAIM);
            return;
        }
        remember(command, used);
        if (watchAct && !BrowserViewSteps.validArgs(claim.args())) {
            rejected.accept(Refusal.SESSION);
            return;
        }
        dispatchClaim(window, command, claim, false);
    }

    private void dispatchClaim(Window window, Queued command, Claimed claim, boolean recovering) throws IOException {
        boolean act = command.kind() == Kind.ACT;
        if (!startResult(window, command, act)) {
            rejected.accept(Refusal.STOPPED);
            return;
        }
        if (command.kind() == Kind.LOOKUP) {
            lookupRunning.set(true);
            lookupWorker.execute(() -> {
                try {
                    if (live(window, command)) finishResult(window, command, claim, false, recovering);
                } catch (IOException | RuntimeException unavailable) {
                    rejected.accept(Refusal.UNAVAILABLE);
                } finally {
                    lookupRunning.set(false);
                    wakeWindows();
                }
            });
            return;
        }
        try {
            finishResult(window, command, claim, act, recovering);
        } finally {
            if (act) {
                synchronized (lock) { inFlightAct = null; }
            }
        }
    }

    private boolean startResult(Window window, Queued command, boolean act) {
        synchronized (lock) {
            if (!live(window, command)) return false;
            if (act && window.permit.mode() == Mode.DRIVE) inFlightAct = window;
            return true;
        }
    }

    private void finishResult(Window window, Queued command, Claimed claim, boolean act, boolean recovering) throws IOException {
        // Fetch the claim clock before the recipient can change the page. Core bounds the signed
        // time by its claim and upload clocks. Transit time must not put the result in the future.
        Instant claimedAt;
        try {
            if (recovering) {
                Refusal refusal = checkAuthority(window, command, backend.authority(phone, command, window.permit));
                if (refusal != null) {
                    rejected.accept(refusal);
                    return;
                }
            }
            claimedAt = backend.claimedAt(phone, command);
        } catch (IOException unavailable) {
            if (!retryableClockRead(unavailable)) throw unavailable;
            // Core's pending feed no longer includes this command. Keep its exact, unused claim
            // on this lease; the periodic window check also wakes the drain without another push.
            synchronized (lock) {
                if (live(window, command)) {
                    window.awaitingClock = new AwaitingClock(command, claim, System.nanoTime());
                    timers.schedule(this::wakeWindows, CLOCK_RETRY_MILLIS, TimeUnit.MILLISECONDS);
                }
            }
            return;
        }
        if (claimedAt == null || claimedAt.isBefore(command.issued()) || !claimedAt.isBefore(command.expires())) {
            rejected.accept(Refusal.RESULT);
            return;
        }
        boolean watchAct = act && window.permit.mode() == Mode.WATCH;
        if (!live(window, command)) return;
        long started = System.nanoTime();
        var work = new Work(command, claim, window.permit, () -> live(window, command));
        Outcome outcome;
        CompletableFuture<Outcome> result = null;
        try {
            result = window.recipient.run(work);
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
            Instant completedAt = claimedAt.plusNanos(System.nanoTime() - started);
            if (act && !watchAct) {
                // Keep the precise audit intact. The claim clock is a conservative lower bound:
                // time spent receiving the claim or recovering its clock can make it lag Core.
                Instant auditSecond = ResultWire.latestAuditSecond(outcome);
                if (auditSecond.isAfter(completedAt)) {
                    if (!auditSecond.isBefore(command.expires())) return;
                    completedAt = auditSecond;
                }
            }
            byte[] bytes = ResultWire.encode(command, outcome, completedAt);
            if (watchAct && !ResultWire.viewReceipt(claim, bytes)) {
                rejected.accept(Refusal.RESULT);
                return;
            }
            boolean steps = act && !watchAct && ResultWire.stepReceipt(claim, bytes);
            boolean fill = outcome.completedFill == work && ResultWire.fillReceipt(claim, bytes, fillVerifier);
            if (!canFinish(window, command, steps)) return;
            SignedDeviceResult signed = signer.sign(context, bytes);
            if (signed == null || !context.equals(signed.context()) || !Arrays.equals(bytes, signed.resultUtf8())) {
                rejected.accept(Refusal.RESULT);
                return;
            }
            // AB34 allows only an exact, already signed native fill to finish after parking.
            boolean allowPausedReceipt = steps || fill;
            boolean aheadOfCoreEstimate = completedAt.isAfter(claimedAt.plusNanos(System.nanoTime() - started));
            try {
                // Core may already accept the audit. Waiting first can lose a near-expiry receipt.
                upload(window, command, signed, allowPausedReceipt);
            } catch (CoreAccess.Unavailable conflict) {
                if (conflict.status != 409 || !aheadOfCoreEstimate) throw conflict;
                Instant coreEstimate = claimedAt.plusNanos(System.nanoTime() - started);
                while (coreEstimate.isBefore(completedAt)) {
                    if (!canFinish(window, command, allowPausedReceipt)) return;
                    TimeUnit.NANOSECONDS.sleep(Math.min(Duration.between(coreEstimate, completedAt).toNanos(),
                            TimeUnit.MILLISECONDS.toNanos(100)));
                    coreEstimate = claimedAt.plusNanos(System.nanoTime() - started);
                }
                // Retry only these identical signed bytes, even if the first 409 arrived late.
                // The normal terminal-conflict path and every Stop/privacy fence still apply.
                upload(window, command, signed, allowPausedReceipt);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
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
                if (attempt == 1 || !retryable(unavailable)) throw unavailable;
                // Core accepts the same result and signature if the original response was lost.
            }
        }
    }

    private static boolean retryableClockRead(IOException failure) {
        return retryable(failure) || failure instanceof CoreAccess.Unavailable response && response.status == 429;
    }

    private static boolean retryable(IOException failure) {
        return !(failure instanceof CoreAccess.Unavailable response) || response.status >= 500 || response.status == 408;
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
        boolean v2 = command.kind() == Kind.LOOKUP || command.kind() == Kind.TAB;
        boolean v3 = command.protocol() == 3 && (command.kind() == Kind.SNAPSHOT
                || command.kind() == Kind.ACT || command.kind() == Kind.SCREENSHOT);
        if (command.kind() == Kind.SCREENSHOT && !v3) return Refusal.VERSION;
        if (v3 && window.permit.mode() != Mode.DRIVE) return Refusal.SESSION;
        Refusal refusal = checkQueued(command, v3 ? 3 : v2 ? 2 : 1, used);
        if (refusal != null) return refusal;
        if (command.epoch() != window.permit.epoch()) return Refusal.POLICY;
        if (command.kind() == Kind.ATTACH ? command.session() != null : command.session() == null) {
            return Refusal.SESSION;
        }
        if (window.permit.mode() == Mode.WATCH && command.kind() == Kind.TAB) {
            return Refusal.SESSION;
        }
        return null;
    }

    private Refusal checkQueued(Queued command, int protocol, Map<String, Instant> nonces) {
        if (!phone.owner().equals(command.owner()) || !phone.device().equals(command.device())
                || !phone.key().equals(command.key())) return Refusal.DEVICE;
        if (command.kind() == null || command.version() < 1 || command.protocol() != protocol) {
            return Refusal.VERSION;
        }
        Instant now = clock.instant();
        if (command.issued() == null || command.expires() == null || command.issued().isAfter(now)
                || !command.expires().isAfter(now) || !command.expires().isAfter(command.issued())
                || Duration.between(command.issued(), command.expires()).compareTo(Duration.ofMinutes(5)) > 0) {
            return Refusal.EXPIRED;
        }
        nonces.values().removeIf(expiry -> !expiry.isAfter(now));
        if (command.id() == null || !WireValues.opaque(command.nonce()) || nonces.size() >= 2 * MAX_NONCES
                || nonces.containsKey("id/" + command.id()) || nonces.containsKey(nonceKey(command))) {
            return Refusal.NONCE;
        }
        return null;
    }

    private static void remember(Queued command, Map<String, Instant> nonces) {
        nonces.put("id/" + command.id(), command.expires());
        nonces.put(nonceKey(command), command.expires());
    }

    private static String nonceKey(Queued command) {
        // Core can redeliver an unconfirmed operation under the new epoch after Stop.
        return command.kind().siteAccess() ? "nonce/" + command.epoch() + "/" + command.nonce() : "nonce/" + command.nonce();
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
