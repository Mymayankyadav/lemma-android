package io.github.mymayankyadav.lemma.browser.siteaccess;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Owns the lifetime of a site-access request, its approval and the local revocation fence. */
public final class SiteAccessCoordinator {
    public enum Level {
        READ_ONLY("read-only", "reference"), EVERYDAY("everyday", "general"), TRANSACTION("transaction", "transaction");

        public final String wireName;
        final String group;

        Level(String wireName, String group) {
            this.wireName = wireName;
            this.group = group;
        }
    }

    public enum Duration {
        SESSION("session"), UNTIL_REVOKED("until-revoked"), INSTALLED("installed");

        public final String wireName;

        Duration(String wireName) { this.wireName = wireName; }
    }

    public enum Source {
        STEP("step"), CHAT("chat"), PHONE("phone"), WEB("web"), IPAD("ipad");

        public final String wireName;

        Source(String wireName) { this.wireName = wireName; }
    }

    public enum Refusal {
        DECLINED("declined"), TIMEOUT("timeout"), NEVER_ASK("never-ask"), INVALID("invalid");

        public final String wireName;

        Refusal(String wireName) { this.wireName = wireName; }
    }

    public enum Event { REQUEST, GRANT, REFUSAL, REVOCATION }
    public enum SiteSource { INSTALLED, GRANTED }

    public enum SiteStatus {
        ACTIVE("active"), REVOKING("revoking");

        public final String wireName;

        SiteStatus(String wireName) { this.wireName = wireName; }
    }

    public record Request(String id, String origin, Level level, String reason, Source source) {}
    public record Selection(Level level, Duration duration) {}
    public record Result(Selection selection, String grantId, Refusal refusal) {
        public boolean granted() { return grantId != null; }
    }

    public record ApprovalResult(Selection selection, SignedSiteGrant grant, Refusal refusal) {}
    public record InstalledSite(String origin, Level level) {}
    public record SiteEntry(String origin, SiteSource source, Level level, Duration duration,
            Instant since, String grantId, SiteStatus status) {}

    /** Exactly one selector is set. The source is supplied by the authenticated caller. */
    public record Revocation(String grantId, String installedOrigin) {}
    public record RevokeResult(boolean revoked, Revocation selector) {}
    public record AuditRow(Event event, String sessionId, String origin, Level level, Duration duration,
            Instant time, Source source, Refusal refusal) {}

    public record Session(String id, Instant expires, BooleanSupplier current) {
        public Session {
            Objects.requireNonNull(id);
            Objects.requireNonNull(expires);
            Objects.requireNonNull(current);
        }
    }

    public interface Policy {
        String defaultsRevision();
        List<InstalledSite> installedSites();
        boolean requestable(String origin);
    }

    public interface Approval {
        CompletableFuture<ApprovalResult> show(String origin, String reason, BooleanSupplier current,
                Function<Selection, CompletableFuture<SignedSiteGrant>> sign);
        void dismiss();
    }

    @FunctionalInterface
    public interface Signer {
        CompletableFuture<SignedSiteGrant> sign(SiteGrant statement);
    }

    public interface Gateway {
        void mirrorGrant(String requestId, String sessionId, SignedSiteGrant grant, BooleanSupplier current) throws Exception;
        void mirrorRevocation(Revocation selector, Source source) throws Exception;
        void blockInstalledSite(String origin);
        boolean installedSiteBlocked(String origin);
    }

    @FunctionalInterface
    public interface Audit {
        void record(AuditRow row);
    }

    private record RequestKey(String session, String id) {}
    private record Account(String owner, String phone) {}
    private record RevokeFence(Set<String> grantIds, Set<String> origins, Map<String, SiteGrant> grantReceipts) {}
    private record ApprovalWindow(Signer signer, Approval approval, Executor ui) {
        private ApprovalWindow {
            Objects.requireNonNull(signer);
            Objects.requireNonNull(approval);
            Objects.requireNonNull(ui);
        }
    }

    private static final Map<Account, RevokeFence> REVOCATIONS = new ConcurrentHashMap<>();

    private static final class Pending {
        final RequestKey key;
        final String origin;
        final Level level;
        final Source source;
        final Session session;
        final CompletableFuture<Result> result = new CompletableFuture<>();
        SiteGrant statement;
        boolean canceled;

        Pending(RequestKey key, Request request, Session session) {
            this.key = key;
            origin = request.origin;
            level = request.level;
            source = request.source;
            this.session = session;
        }
    }

    private final String ownerId;
    private final String phoneId;
    private final Policy policy;
    private final SiteGrantStore store;
    private final ApprovalWindow approvalWindow;
    private final Gateway gateway;
    private final Audit audit;
    private final Clock clock;
    private final Executor worker;
    private final Map<String, InstalledSite> installed = new HashMap<>();
    private final Map<RequestKey, Pending> requests = new HashMap<>();
    private final Set<String> revokingIds;
    private final Set<String> revokingOrigins;
    private final Map<String, SiteGrant> revokingGrants;
    private Pending visible;

    public SiteAccessCoordinator(String ownerId, String phoneId, Policy policy, SiteGrantStore store, Signer signer,
            Approval approval, Gateway gateway, Audit audit, Clock clock, Executor ui, Executor worker) {
        this(ownerId, phoneId, policy, store, new ApprovalWindow(signer, approval, ui), gateway, audit, clock, worker);
    }

    /** Settings can read and tighten installed policy with an authenticated account and no browser window. */
    public static SiteAccessCoordinator forSettings(String ownerId, String phoneId, Policy policy, SiteGrantStore store,
            Gateway gateway, Audit audit, Clock clock, Executor worker) {
        return new SiteAccessCoordinator(ownerId, phoneId, policy, store, null, gateway, audit, clock, worker);
    }

    private SiteAccessCoordinator(String ownerId, String phoneId, Policy policy, SiteGrantStore store,
            ApprovalWindow approvalWindow, Gateway gateway, Audit audit, Clock clock, Executor worker) {
        this.ownerId = Objects.requireNonNull(ownerId);
        this.phoneId = Objects.requireNonNull(phoneId);
        this.policy = Objects.requireNonNull(policy);
        this.store = Objects.requireNonNull(store);
        this.approvalWindow = approvalWindow;
        this.gateway = Objects.requireNonNull(gateway);
        this.audit = Objects.requireNonNull(audit);
        this.clock = Objects.requireNonNull(clock);
        this.worker = Objects.requireNonNull(worker);
        var fences = REVOCATIONS.computeIfAbsent(new Account(ownerId, phoneId), ignored ->
                new RevokeFence(ConcurrentHashMap.newKeySet(), ConcurrentHashMap.newKeySet(), new ConcurrentHashMap<>()));
        revokingIds = fences.grantIds;
        revokingOrigins = fences.origins;
        revokingGrants = fences.grantReceipts;
        for (var site : policy.installedSites()) installed.put(site.origin, site);
    }

    /** Repeated IDs share their result and never trigger another sheet. */
    public synchronized CompletableFuture<Result> request(Request request, Session session) {
        Objects.requireNonNull(request);
        String origin = SiteGrant.isCanonicalOrigin(request.origin) ? request.origin : null;
        String sessionId = session == null ? null : session.id;
        var key = new RequestKey(sessionId, request.id);
        var previous = requests.get(key);
        boolean validRequest = origin != null && SiteGrant.validId(request.id) && grantable(request.level)
                && (request.source == Source.CHAT || request.source == Source.STEP) && validReason(request.reason);
        if (validRequest && previous != null && Objects.equals(previous.origin, origin) && previous.level == request.level
                && previous.source == request.source) return previous.result.thenApply(result -> result);
        try {
            record(Event.REQUEST, sessionId, origin, request.level, Duration.SESSION, request.source, null);
            if (previous != null || !validRequest) {
                return refused(sessionId, origin, request.level, request.source, Refusal.INVALID);
            }
            if (!policy.requestable(origin)) {
                return rememberRefusal(key, request, session, Refusal.NEVER_ASK);
            }
            if (approvalWindow == null || !current(session) || visible != null || installed.containsKey(origin)
                    || hasGrant(origin, session)) {
                return rememberRefusal(key, request, session, Refusal.INVALID);
            }
            var pending = new Pending(key, request, session);
            requests.put(key, pending);
            visible = pending;
            try {
                approvalWindow.ui.execute(() -> show(pending, request.reason));
            } catch (RuntimeException unavailable) {
                refuse(pending, null, Refusal.INVALID);
            }
            return pending.result.thenApply(result -> result);
        } catch (RuntimeException unavailable) {
            return failed(unavailable);
        }
    }

    private CompletableFuture<Result> rememberRefusal(RequestKey key, Request request, Session session, Refusal reason) {
        if (session == null) return refused(null, request.origin, request.level, request.source, reason);
        var pending = new Pending(key, request, session);
        record(Event.REFUSAL, session.id, request.origin, request.level, Duration.SESSION, request.source, reason);
        pending.result.complete(new Result(null, null, reason));
        requests.put(key, pending);
        return pending.result.thenApply(result -> result);
    }

    private CompletableFuture<Result> refused(String session, String origin, Level level, Source source, Refusal refusal) {
        record(Event.REFUSAL, session, origin, level, Duration.SESSION, source, refusal);
        return CompletableFuture.completedFuture(new Result(null, null, refusal));
    }

    private void show(Pending pending, String reason) {
        if (!live(pending)) {
            refuse(pending, null, Refusal.DECLINED);
            return;
        }
        try {
            approvalWindow.approval.show(pending.origin, reason, () -> live(pending), selection -> sign(pending, selection))
                    .whenComplete((answer, failure) -> {
                        if (failure != null || answer == null) {
                            refuse(pending, null, Refusal.INVALID);
                        } else if (answer.refusal != null || answer.grant == null) {
                            refuse(pending, answer.selection, answer.refusal == null ? Refusal.INVALID : answer.refusal);
                        } else {
                            try {
                                worker.execute(() -> commit(pending, answer));
                            } catch (RuntimeException unavailable) {
                                refuse(pending, answer.selection, Refusal.INVALID);
                            }
                        }
                    });
        } catch (RuntimeException unavailable) {
            refuse(pending, null, Refusal.INVALID);
        }
    }

    private synchronized CompletableFuture<SignedSiteGrant> sign(Pending pending, Selection selection) {
        if (!live(pending) || pending.statement != null || !validSelection(selection) || !policy.requestable(pending.origin)) {
            return CompletableFuture.completedFuture(null);
        }
        long now = clock.instant().getEpochSecond();
        boolean sessionOnly = selection.duration == Duration.SESSION;
        long expires = sessionOnly ? Math.min(pending.session.expires.getEpochSecond(),
                now + SiteGrant.MAX_SESSION_LIFETIME_SECONDS) : SiteGrant.UNTIL_REVOKED_EXPIRES_AT_EPOCH_SECOND;
        if (expires <= now) return CompletableFuture.completedFuture(null);
        pending.statement = new SiteGrant(UUID.randomUUID().toString(), ownerId, phoneId, pending.origin,
                selection.level.group, selection.duration.wireName, sessionOnly ? pending.session.id : null,
                now, expires, policy.defaultsRevision());
        return approvalWindow.signer.sign(pending.statement);
    }

    private void commit(Pending pending, ApprovalResult answer) {
        var proof = answer.grant;
        var selected = answer.selection;
        var statement = proof.statement();
        boolean stagingAttempted = false;
        boolean mirrorAttempted = false;
        try {
            synchronized (this) {
                if (!validApproval(pending, selected, statement)) {
                    refuse(pending, selected, Refusal.INVALID);
                    return;
                }
                stagingAttempted = true;
                if (!store.putPending(proof, pending.session.id, policy.defaultsRevision(), clock.instant().getEpochSecond())) {
                    refuse(pending, selected, Refusal.INVALID);
                    return;
                }
                if (!live(pending) || revokingIds.contains(statement.grantId())
                        || !policy.defaultsRevision().equals(statement.defaultsRevision())) {
                    throw new IllegalStateException("Site approval ended before the mirror");
                }
                record(Event.GRANT, pending.session.id, pending.origin, selected.level, selected.duration,
                        pending.source, null);
                // Core stores the final DeviceResult, so the phone must already be able to honor it.
                if (!validApproval(pending, selected, statement)
                        || !store.activate(proof, pending.session.id, policy.defaultsRevision(), clock.instant().getEpochSecond())) {
                    throw new IllegalStateException("Cannot activate the approved site grant");
                }
            }
            mirrorAttempted = true;
            gateway.mirrorGrant(pending.key.id, pending.session.id, proof, () -> {
                synchronized (this) {
                    var saved = snapshot(pending.session);
                    return live(pending) && !saved.revokedGrantIds().contains(statement.grantId())
                            && saved.grants().contains(proof);
                }
            });
            synchronized (this) {
                // No fallible activation write may follow Core's immutable final answer.
                finish(pending, new Result(selected, statement.grantId(), null));
                return;
            }
        } catch (Exception unavailable) {
            // Continue through the common rollback before reporting the refusal.
        }
        if (stagingAttempted) fenceUnconfirmedGrant(statement.grantId());
        if (mirrorAttempted) {
            try {
                gateway.mirrorRevocation(new Revocation(statement.grantId(), null), Source.PHONE);
            } catch (Exception unavailable) {
                // The phone cannot use the proof. The gateway can retry its remote cleanup.
            }
        }
        refuse(pending, selected, Refusal.INVALID);
    }

    private void fenceUnconfirmedGrant(String grantId) {
        revokingIds.add(grantId);
        try {
            if (store.revoke(grantId)) revokingIds.remove(grantId);
        } catch (RuntimeException unavailable) {
            // The in-memory fence stays in force until storage is available.
        }
    }

    private boolean validApproval(Pending pending, Selection selection, SiteGrant statement) {
        if (!live(pending) || statement == null || !statement.equals(pending.statement) || !validSelection(selection)
                || !selection.level.group.equals(statement.group()) || !selection.duration.wireName.equals(statement.duration())
                || !policy.defaultsRevision().equals(statement.defaultsRevision()) || !policy.requestable(pending.origin)
                || revokingIds.contains(statement.grantId())) return false;
        var snapshot = snapshot(pending.session);
        return !snapshot.revokedGrantIds().contains(statement.grantId()) && !hasGrant(pending.origin, snapshot);
    }

    private synchronized boolean live(Pending pending) {
        return visible == pending && !pending.canceled && current(pending.session);
    }

    private boolean current(Session session) {
        try {
            return session != null && clock.instant().isBefore(session.expires) && session.current.getAsBoolean();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private synchronized void refuse(Pending pending, Selection selection, Refusal refusal) {
        if (pending.result.isDone()) return;
        try {
            record(Event.REFUSAL, pending.session.id, pending.origin,
                    selection == null ? pending.level : selection.level,
                    selection == null ? Duration.SESSION : selection.duration, pending.source, refusal);
            finish(pending, new Result(null, null, refusal));
        } catch (RuntimeException unavailable) {
            if (visible == pending) visible = null;
            pending.result.completeExceptionally(unavailable);
        }
    }

    private void finish(Pending pending, Result result) {
        if (visible == pending) visible = null;
        pending.result.complete(result);
    }

    /** Keystore state and in-flight revocations are read for each evaluation. */
    public synchronized SiteGrantStore.Snapshot snapshot(Session session) {
        var saved = store.snapshot(session == null ? null : session.id, policy.defaultsRevision(),
                clock.instant().getEpochSecond());
        var revoked = new HashSet<>(saved.revokedGrantIds());
        revoked.addAll(revokingIds);
        return new SiteGrantStore.Snapshot(saved.grants(), revoked);
    }

    private boolean hasGrant(String origin, Session session) {
        return hasGrant(origin, snapshot(session));
    }

    private static boolean hasGrant(String origin, SiteGrantStore.Snapshot snapshot) {
        return snapshot.grants().stream().map(SignedSiteGrant::statement)
                .anyMatch(grant -> grant.origin().equals(origin) && !snapshot.revokedGrantIds().contains(grant.grantId()));
    }

    public synchronized boolean installedSiteBlocked(String origin) {
        return installed.containsKey(origin) && (revokingOrigins.contains(origin) || gateway.installedSiteBlocked(origin));
    }

    public synchronized List<SiteEntry> list(Session session) {
        var sites = new HashMap<String, SiteEntry>();
        for (var site : installed.values()) {
            SiteStatus status = revokingOrigins.contains(site.origin) ? SiteStatus.REVOKING : SiteStatus.ACTIVE;
            if (status == SiteStatus.ACTIVE && gateway.installedSiteBlocked(site.origin)) continue;
            sites.put(site.origin, new SiteEntry(site.origin, SiteSource.INSTALLED, site.level, Duration.INSTALLED,
                    null, null, status));
        }
        var snapshot = snapshot(session);
        for (var proof : snapshot.grants()) {
            var grant = proof.statement();
            boolean revoking = revokingIds.contains(grant.grantId());
            if (revoking || !snapshot.revokedGrantIds().contains(grant.grantId())) {
                sites.putIfAbsent(grant.origin(), entry(grant, revoking ? SiteStatus.REVOKING : SiteStatus.ACTIVE));
            }
        }
        for (SiteGrant grant : revokingGrants.values()) {
            if (revokingIds.contains(grant.grantId())
                    && (grant.sessionId() == null || (session != null && grant.sessionId().equals(session.id)))) {
                sites.putIfAbsent(grant.origin(), entry(grant, SiteStatus.REVOKING));
            }
        }
        var sorted = new ArrayList<>(sites.values());
        sorted.sort(java.util.Comparator.comparing(SiteEntry::origin));
        return Collections.unmodifiableList(sorted);
    }

    private static SiteEntry entry(SiteGrant grant, SiteStatus status) {
        return new SiteEntry(grant.origin(), SiteSource.GRANTED,
                grant.group().equals(Level.READ_ONLY.group) ? Level.READ_ONLY : Level.EVERYDAY,
                grant.duration().equals(Duration.SESSION.wireName) ? Duration.SESSION : Duration.UNTIL_REVOKED,
                Instant.ofEpochSecond(grant.issuedAtEpochSecond()), grant.grantId(), status);
    }

    /** Establish the local fence at receipt, before handing off the durable write or gateway work. */
    public synchronized CompletableFuture<RevokeResult> revoke(Revocation selector, Source source, Session session) {
        return revoke(selector, source, session, false);
    }

    /** Core already tightened this authenticated operation; the command receiver sends its signed acknowledgment. */
    public synchronized CompletableFuture<RevokeResult> revokeFromCommand(Revocation selector, Source source, Session session) {
        return revoke(selector, source, session, true);
    }

    private CompletableFuture<RevokeResult> revoke(Revocation selector, Source source, Session session, boolean fromCommand) {
        Objects.requireNonNull(selector);
        if ((source != Source.PHONE && source != Source.WEB && source != Source.IPAD)
                || (selector.grantId == null) == (selector.installedOrigin == null)
                || (selector.grantId != null && !SiteGrant.validId(selector.grantId))
                || (selector.installedOrigin != null && !installed.containsKey(selector.installedOrigin))) {
            return CompletableFuture.completedFuture(new RevokeResult(false, selector));
        }
        if (selector.grantId != null) revokingIds.add(selector.grantId);
        else revokingOrigins.add(selector.installedOrigin);
        var result = new CompletableFuture<RevokeResult>();
        try {
            worker.execute(() -> applyRevoke(selector, source, session, fromCommand, result));
        } catch (RuntimeException unavailable) {
            result.completeExceptionally(unavailable);
        }
        return result;
    }

    private void applyRevoke(Revocation selector, Source source, Session session, boolean fromCommand,
            CompletableFuture<RevokeResult> result) {
        try {
            synchronized (this) {
                String origin = selector.installedOrigin;
                Level level = null;
                Duration duration = null;
                if (selector.grantId != null) {
                    var receipt = store.revokeWithReceipt(selector.grantId);
                    if (!receipt.accepted()) throw new IllegalStateException("Cannot save site revocation");
                    var saved = receipt.statement();
                    if (saved != null) {
                        revokingGrants.put(selector.grantId, saved);
                        var entry = entry(saved, SiteStatus.REVOKING);
                        origin = entry.origin;
                        level = entry.level;
                        duration = entry.duration;
                    }
                } else {
                    level = installed.get(origin).level;
                    duration = Duration.INSTALLED;
                    gateway.blockInstalledSite(origin);
                }
                record(Event.REVOCATION, session == null ? null : session.id, origin, level, duration, source, null);
            }
            if (!fromCommand) gateway.mirrorRevocation(selector, source);
            synchronized (this) {
                if (selector.grantId != null) {
                    revokingIds.remove(selector.grantId);
                    revokingGrants.remove(selector.grantId);
                } else {
                    revokingOrigins.remove(selector.installedOrigin);
                }
            }
            result.complete(new RevokeResult(true, selector));
        } catch (Exception unavailable) {
            result.completeExceptionally(unavailable);
        }
    }

    public synchronized void cancelPending() {
        var pending = visible;
        if (pending == null) return;
        pending.canceled = true;
        refuse(pending, null, Refusal.DECLINED);
        approvalWindow.ui.execute(approvalWindow.approval::dismiss);
    }

    public synchronized void endSession(Session session) {
        if (session == null) return;
        if (visible != null && visible.session.id.equals(session.id)) cancelPending();
        requests.keySet().removeIf(key -> session.id.equals(key.session));
        store.endSession(session.id);
    }

    private void record(Event event, String session, String origin, Level level, Duration duration, Source source,
            Refusal refusal) {
        audit.record(new AuditRow(event, session, origin, level, duration, clock.instant(), source, refusal));
    }

    private static boolean validReason(String reason) {
        return reason != null && !reason.isEmpty() && reason.length() <= 560
                && reason.codePointCount(0, reason.length()) <= 280;
    }

    private static boolean grantable(Level level) {
        return level == Level.READ_ONLY || level == Level.EVERYDAY;
    }

    private static boolean validSelection(Selection selection) {
        return selection != null && grantable(selection.level)
                && (selection.duration == Duration.SESSION || selection.duration == Duration.UNTIL_REVOKED);
    }

    private static <T> CompletableFuture<T> failed(Throwable error) {
        var future = new CompletableFuture<T>();
        future.completeExceptionally(error);
        return future;
    }
}
