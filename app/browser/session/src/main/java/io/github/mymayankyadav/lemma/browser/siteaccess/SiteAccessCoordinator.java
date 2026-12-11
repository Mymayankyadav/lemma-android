package io.github.mymayankyadav.lemma.browser.siteaccess;

import java.time.Clock;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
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

    public enum Event { REQUEST, GRANT, REFUSAL, REVOCATION, PROVENANCE_READ, PROVENANCE_UPLOAD, PROVENANCE_DENIED }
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
        default CompletableFuture<ApprovalResult> show(String origin, String reason, Instant answerBy,
                BooleanSupplier current, Function<Selection, CompletableFuture<SignedSiteGrant>> sign) {
            return show(origin, reason, current, sign);
        }
        void dismiss();
    }

    @FunctionalInterface
    public interface Signer {
        CompletableFuture<SignedSiteGrant> sign(SiteGrant statement);
    }

    public interface Gateway {
        /** A local STEP has no MCP request envelope and returns null; its proof uses signed inventory sync. */
        SiteGrantStore.GrantResult prepareGrant(String requestId, String sessionId, SignedSiteGrant grant,
                BooleanSupplier current) throws Exception;
        /** True only for the exact result's acknowledgment; false requests a fresh signed inventory. */
        boolean mirrorGrant(SiteGrantStore.Delivery delivery, BooleanSupplier current) throws Exception;
        void synchronizeGrants(SiteGrantStore.Snapshot grants, List<SiteEntry> installed,
                BooleanSupplier current) throws Exception;
        void mirrorRevocation(Revocation selector, Source source) throws Exception;
        void blockInstalledSite(String origin);
        boolean installedSiteBlocked(String origin);
    }

    @FunctionalInterface
    public interface Audit {
        void record(AuditRow row);
        default void recordGrantOnce(String grantId, AuditRow row) { record(row); }
        default void recordRevocationOnce(String operationId, String entryId, AuditRow row) { record(row); }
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
    private static final Map<Account, Object> DELIVERIES = new ConcurrentHashMap<>();

    private static final class Pending {
        final RequestKey key;
        final String origin;
        final Level level;
        final Source source;
        final Session session;
        final Instant answerBy;
        final CompletableFuture<Result> result = new CompletableFuture<>();
        SiteGrant statement;
        boolean canceled;

        Pending(RequestKey key, Request request, Session session, Instant answerBy) {
            this.key = key;
            origin = request.origin;
            level = request.level;
            source = request.source;
            this.session = session;
            this.answerBy = answerBy;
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
    private final Object deliveryLock;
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
        deliveryLock = DELIVERIES.computeIfAbsent(new Account(ownerId, phoneId), ignored -> new Object());
        var fences = REVOCATIONS.computeIfAbsent(new Account(ownerId, phoneId), ignored ->
                new RevokeFence(ConcurrentHashMap.newKeySet(), ConcurrentHashMap.newKeySet(), new ConcurrentHashMap<>()));
        revokingIds = fences.grantIds;
        revokingOrigins = fences.origins;
        revokingGrants = fences.grantReceipts;
        for (var site : policy.installedSites()) installed.put(site.origin, site);
    }

    /** Repeated IDs share their result and never trigger another sheet. */
    public CompletableFuture<Result> request(Request request, Session session) {
        return request(request, session, null);
    }

    public CompletableFuture<Result> request(Request request, Session session, Instant answerBy) {
        Objects.requireNonNull(request);
        String origin = SiteGrant.isCanonicalOrigin(request.origin) ? request.origin : null;
        String sessionId = session == null ? null : session.id;
        var key = new RequestKey(sessionId, request.id);
        try {
            SiteGrantStore.Delivery recovery;
            Pending pending;
            synchronized (this) {
                var previous = requests.get(key);
                boolean validRequest = origin != null && SiteGrant.validId(request.id) && grantable(request.level)
                        && (request.source == Source.CHAT || request.source == Source.STEP) && validReason(request.reason);
                if (validRequest && previous != null && Objects.equals(previous.origin, origin) && previous.level == request.level
                        && previous.source == request.source) return previous.result.thenApply(result -> result);
                record(Event.REQUEST, sessionId, origin, request.level, Duration.SESSION, request.source, null);
                if (previous != null || !validRequest) {
                    return refused(sessionId, origin, request.level, request.source, Refusal.INVALID);
                }
                if (!policy.requestable(origin)) {
                    return rememberRefusal(key, request, session, Refusal.NEVER_ASK);
                }
                if (approvalWindow == null || !current(session) || visible != null || installed.containsKey(origin)
                        || revokingOrigins.contains(origin) || hasGrant(origin, session)) {
                    return rememberRefusal(key, request, session, Refusal.INVALID);
                }
                if (answerBy != null && !clock.instant().isBefore(answerBy)) {
                    return rememberRefusal(key, request, session, Refusal.TIMEOUT);
                }
                recovery = request.source == Source.STEP ? sealedStepApproval(origin, session) : null;
                pending = new Pending(key, request, session, answerBy);
                requests.put(key, pending);
                if (recovery == null) {
                    visible = pending;
                    try {
                        approvalWindow.ui.execute(() -> show(pending, request.reason));
                    } catch (RuntimeException unavailable) {
                        refuse(pending, null, Refusal.INVALID);
                    }
                    return pending.result.thenApply(result -> result);
                }
            }
            // Local steps have fresh IDs. Finish the existing owner decision on the worker.
            try {
                worker.execute(() -> recoverStep(pending, recovery));
            } catch (RuntimeException unavailable) {
                pending.result.completeExceptionally(unavailable);
            }
            return pending.result.thenApply(result -> result);
        } catch (RuntimeException unavailable) {
            return failed(unavailable);
        }
    }

    private void recoverStep(Pending pending, SiteGrantStore.Delivery delivery) {
        synchronized (deliveryLock) {
            try {
                if (!current(pending.session)) throw new IllegalStateException("Drive session ended");
                publishGrant(delivery, pending.session);
                if (!current(pending.session) || !activeInventory(pending.session).grants().contains(delivery.proof())) {
                    throw new IllegalStateException("The recovered site grant is no longer active");
                }
                var row = grantAuditRow(delivery);
                pending.result.complete(new Result(new Selection(row.level, row.duration), delivery.proof().statement().grantId(), null));
            } catch (Exception unavailable) {
                pending.result.completeExceptionally(unavailable);
            }
        }
    }

    private SiteGrantStore.Delivery sealedStepApproval(String origin, Session session) {
        for (var delivery : store.pendingDeliveries()) {
            var grant = delivery.proof().statement();
            if (delivery.source().equals(Source.STEP.wireName) && grant.origin().equals(origin)
                    && (grant.sessionId() == null || grant.sessionId().equals(session.id))
                    && !revokingIds.contains(grant.grantId())
                    && store.canJournal(delivery, policy.defaultsRevision(), clock.instant().getEpochSecond())) return delivery;
        }
        return null;
    }

    private CompletableFuture<Result> rememberRefusal(RequestKey key, Request request, Session session, Refusal reason) {
        if (session == null) return refused(null, request.origin, request.level, request.source, reason);
        var pending = new Pending(key, request, session, null);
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
            approvalWindow.approval.show(pending.origin, reason, pending.answerBy, () -> live(pending),
                    selection -> sign(pending, selection))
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
        boolean staged = false;
        boolean prepared = false;
        synchronized (deliveryLock) {
            try {
                synchronized (this) {
                    if (!validApproval(pending, selected, statement)) {
                        refuse(pending, selected, Refusal.INVALID);
                        return;
                    }
                    staged = true;
                    if (!store.putPending(proof, pending.session.id, policy.defaultsRevision(), clock.instant().getEpochSecond()))
                        throw new IllegalStateException("Cannot stage site grant");
                }
                // Seal the exact signed result before writing the journal, without publishing it.
                var envelope = gateway.prepareGrant(pending.key.id, pending.session.id, proof, () -> live(pending));
                var delivery = new SiteGrantStore.Delivery(pending.key.id, pending.session.id, pending.source.wireName,
                        clock.instant().toEpochMilli(), proof, envelope);
                synchronized (this) {
                    if (!validApproval(pending, selected, statement)
                            || !store.prepareDelivery(proof, pending.session.id, policy.defaultsRevision(),
                                    clock.instant().getEpochSecond(), delivery))
                        throw new IllegalStateException("Cannot prepare the approved site grant");
                    prepared = true;
                    if (visible == pending) visible = null;
                }
                publishGrant(delivery, pending.session);
                synchronized (this) { finish(pending, new Result(selected, statement.grantId(), null)); }
            } catch (Exception unavailable) {
                if (prepared || (staged && !fenceUnconfirmedGrant(statement.grantId()))) {
                    // The next synchronization can recover an unresolved owner decision from the sealed intent.
                    synchronized (this) {
                        if (visible == pending) visible = null;
                        pending.result.completeExceptionally(unavailable);
                    }
                } else {
                    refuse(pending, selected, Refusal.INVALID);
                }
            }
        }
    }

    private void publishGrant(SiteGrantStore.Delivery delivery, Session session) throws Exception {
        if (!journalGrant(delivery)) throw new IllegalStateException("The approved site grant is no longer available");
        try {
            deliverPending(session, false, () -> true);
        } catch (Exception unavailable) {
            if (delivery.source().equals(Source.STEP.wireName)) {
                // Local steps have no Core command to redeliver. Retry the durable outbox once on the worker.
                worker.execute(() -> {
                    synchronized (deliveryLock) {
                        if (!current(session)) return;
                        try { deliverPending(session, false, () -> current(session)); }
                        catch (Exception stillUnavailable) { /* Keep the sealed delivery for the next sync. */ }
                    }
                });
            }
            throw unavailable;
        }
    }

    /** Recovery also publishes a fresh complete inventory, so Core can list/revoke every local grant. */
    public CompletableFuture<Void> synchronize(Session session) {
        var result = new CompletableFuture<Void>();
        try {
            worker.execute(() -> {
                try {
                    synchronized (deliveryLock) { deliverPending(session, true, () -> true); }
                    result.complete(null);
                } catch (Exception unavailable) { result.completeExceptionally(unavailable); }
            });
        } catch (RuntimeException unavailable) { result.completeExceptionally(unavailable); }
        return result;
    }

    private void deliverPending(Session session, boolean fullInventory, BooleanSupplier current) throws Exception {
        recoverRevocationAudits();
        var deliveries = store.pendingDeliveries();
        var reconciled = new ArrayList<SiteGrantStore.Delivery>();
        for (var delivery : deliveries) {
            var proof = delivery.proof();
            var grant = proof.statement();
            BooleanSupplier active = () -> {
                var saved = snapshot(session);
                return current.getAsBoolean() && saved.grants().contains(proof) && !saved.revokedGrantIds().contains(grant.grantId());
            };
            if (journalGrant(delivery) && delivery.result() != null && active.getAsBoolean()
                    && gateway.mirrorGrant(delivery, active)) {
                acknowledge(delivery);
            } else {
                // Never replay a revoked/ended proof. An expired command needs Core's signed inventory route.
                fullInventory = true;
                reconciled.add(delivery);
            }
        }
        if (fullInventory) {
            var grants = activeInventory(session);
            var sites = list(session).stream().filter(site -> site.source == SiteSource.INSTALLED
                    && site.status == SiteStatus.ACTIVE).collect(java.util.stream.Collectors.toList());
            gateway.synchronizeGrants(grants, sites, () -> current.getAsBoolean() && grants.equals(activeInventory(session))
                    && sites.equals(list(session).stream().filter(site -> site.source == SiteSource.INSTALLED
                            && site.status == SiteStatus.ACTIVE).collect(java.util.stream.Collectors.toList())));
            for (var delivery : reconciled) acknowledge(delivery);
        }
    }

    private boolean journalGrant(SiteGrantStore.Delivery delivery) {
        if (store.hasGrantAudit(delivery)) return true;
        var grant = delivery.proof().statement();
        if (revokingIds.contains(grant.grantId()) || revokingOrigins.contains(grant.origin())
                || !store.canJournal(delivery, policy.defaultsRevision(), clock.instant().getEpochSecond())) return false;
        audit.recordGrantOnce(grant.grantId(), grantAuditRow(delivery));
        // The journal row is the activation point. The sealed intent already contains everything needed for delivery.
        if (!store.hasGrantAudit(delivery)) throw new IllegalStateException("Cannot verify the site-grant journal row");
        return true;
    }

    static AuditRow grantAuditRow(SiteGrantStore.Delivery delivery) {
        var grant = delivery.proof().statement();
        var choice = entry(grant, SiteStatus.ACTIVE);
        return new AuditRow(Event.GRANT, delivery.sessionId(), grant.origin(), choice.level, choice.duration,
                Instant.ofEpochMilli(delivery.auditTimeMillis()), "step".equals(delivery.source()) ? Source.STEP : Source.CHAT, null);
    }

    private SiteGrantStore.Snapshot activeInventory(Session session) {
        var saved = snapshot(session);
        return new SiteGrantStore.Snapshot(saved.grants().stream()
                .filter(proof -> !saved.revokedGrantIds().contains(proof.statement().grantId()))
                .collect(java.util.stream.Collectors.toList()), saved.revokedGrantIds());
    }

    private void acknowledge(SiteGrantStore.Delivery delivery) {
        try { store.acknowledgeDelivery(delivery, clock.instant().getEpochSecond()); }
        catch (RuntimeException unavailable) {
            // The result is already acknowledged. Retaining exact bytes is safe for an idempotent retry.
        }
    }

    private boolean fenceUnconfirmedGrant(String grantId) {
        revokingIds.add(grantId);
        try {
            if (!store.revoke(grantId)) return false;
            revokingIds.remove(grantId);
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean validApproval(Pending pending, Selection selection, SiteGrant statement) {
        if (!live(pending) || statement == null || !statement.equals(pending.statement) || !validSelection(selection)
                || !selection.level.group.equals(statement.group()) || !selection.duration.wireName.equals(statement.duration())
                || !policy.defaultsRevision().equals(statement.defaultsRevision()) || !policy.requestable(pending.origin)
                || revokingIds.contains(statement.grantId()) || revokingOrigins.contains(statement.origin())) return false;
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
        for (var proof : saved.grants()) {
            var grant = proof.statement();
            if (revokingOrigins.contains(grant.origin())) revoked.add(grant.grantId());
        }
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
            boolean revoking = revokingIds.contains(grant.grantId()) || revokingOrigins.contains(grant.origin());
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
    public CompletableFuture<RevokeResult> revoke(Revocation selector, Source source, Session session) {
        return revoke(localRevocationId(selector, source), selector, source, session, false);
    }

    /** Core already tightened this authenticated operation; the command receiver sends its signed acknowledgment. */
    public CompletableFuture<RevokeResult> revokeFromCommand(Revocation selector, Source source, Session session) {
        return revokeFromCommand(localRevocationId(selector, source), selector, source, session);
    }

    public CompletableFuture<RevokeResult> revokeFromCommand(String operationId, Revocation selector, Source source,
            Session session) {
        return revoke(operationId, selector, source, session, true);
    }

    private static String localRevocationId(Revocation selector, Source source) {
        Objects.requireNonNull(selector);
        return UUID.nameUUIDFromBytes((source + "\n" + selector.grantId() + "\n" + selector.installedOrigin())
                .getBytes(StandardCharsets.UTF_8)).toString();
    }

    private CompletableFuture<RevokeResult> revoke(String operationId, Revocation selector, Source source, Session session,
            boolean fromCommand) {
        Objects.requireNonNull(selector);
        if (!SiteGrant.validId(operationId) || (source != Source.PHONE && source != Source.WEB && source != Source.IPAD)
                || (selector.grantId == null) == (selector.installedOrigin == null)
                || (selector.grantId != null && !SiteGrant.validId(selector.grantId))
                || (selector.installedOrigin != null && (!SiteGrant.isCanonicalOrigin(selector.installedOrigin)
                        || (!fromCommand && !installed.containsKey(selector.installedOrigin))))) {
            return CompletableFuture.completedFuture(new RevokeResult(false, selector));
        }
        synchronized (this) {
            if (selector.grantId != null) revokingIds.add(selector.grantId);
            else revokingOrigins.add(selector.installedOrigin);
        }
        var result = new CompletableFuture<RevokeResult>();
        try {
            worker.execute(() -> {
                synchronized (deliveryLock) { applyRevoke(operationId, selector, source, session, fromCommand, result); }
            });
        } catch (RuntimeException unavailable) {
            result.completeExceptionally(unavailable);
        }
        return result;
    }

    private void applyRevoke(String operationId, Revocation selector, Source source, Session session, boolean fromCommand,
            CompletableFuture<RevokeResult> result) {
        try {
            SiteGrantStore.RevocationIntent intent;
            synchronized (this) {
                var site = installed.get(selector.installedOrigin);
                rememberRevokingGrants(selector, session);
                intent = store.revokeWithAudit(operationId, selector.grantId, selector.installedOrigin, source.wireName,
                        session == null ? null : session.id, clock.instant().toEpochMilli(),
                        site == null ? null : site.level.wireName);
                fenceRevocation(intent);
                projectRevocationAudit(intent);
            }
            if (!fromCommand) gateway.mirrorRevocation(selector, source);
            synchronized (this) { clearRevocationFence(intent); }
            result.complete(new RevokeResult(true, selector));
        } catch (Exception unavailable) {
            result.completeExceptionally(unavailable);
        }
    }

    private void rememberRevokingGrants(Revocation selector, Session session) {
        try {
            for (var proof : snapshot(session).grants()) {
                var grant = proof.statement();
                if (grant.grantId().equals(selector.grantId) || grant.origin().equals(selector.installedOrigin))
                    revokingGrants.put(grant.grantId(), grant);
            }
        } catch (RuntimeException unavailable) {
            // A previously unreadable proof can't be shown as revoking. Continue with the durable tightening.
        }
    }

    private void recoverRevocationAudits() {
        for (var intent : store.pendingRevocationAudits()) {
            synchronized (this) {
                fenceRevocation(intent);
                projectRevocationAudit(intent);
                clearRevocationFence(intent);
            }
        }
    }

    private void fenceRevocation(SiteGrantStore.RevocationIntent intent) {
        if (intent.origin() != null) revokingOrigins.add(intent.origin());
        if (intent.grantId() != null) revokingIds.add(intent.grantId());
        for (var grant : intent.statements()) revokingIds.add(grant.grantId());
    }

    private void clearRevocationFence(SiteGrantStore.RevocationIntent intent) {
        if (intent.origin() != null) revokingOrigins.remove(intent.origin());
        if (intent.grantId() != null) revokingIds.remove(intent.grantId());
        for (var grant : intent.statements()) {
            revokingIds.remove(grant.grantId());
            revokingGrants.remove(grant.grantId());
        }
    }

    private void projectRevocationAudit(SiteGrantStore.RevocationIntent intent) {
        if (intent.origin() != null && installed.containsKey(intent.origin())) gateway.blockInstalledSite(intent.origin());
        Source source = Source.valueOf(intent.source().toUpperCase(java.util.Locale.ROOT));
        Instant at = Instant.ofEpochMilli(intent.auditTimeMillis());
        if (intent.installedLevel() != null) {
            Level level = switch (intent.installedLevel()) {
                case "read-only" -> Level.READ_ONLY;
                case "everyday" -> Level.EVERYDAY;
                case "transaction" -> Level.TRANSACTION;
                default -> throw new IllegalStateException("Invalid installed audit level");
            };
            audit.recordRevocationOnce(intent.operationId(), "installed", new AuditRow(Event.REVOCATION,
                    intent.sessionId(), intent.origin(), level, Duration.INSTALLED, at, source, null));
        } else if (intent.statements().isEmpty()) {
            audit.recordRevocationOnce(intent.operationId(), "empty", new AuditRow(Event.REVOCATION,
                    intent.sessionId(), intent.origin(), null, null, at, source, null));
        }
        for (var grant : intent.statements()) {
            var entry = entry(grant, SiteStatus.REVOKING);
            audit.recordRevocationOnce(intent.operationId(), "grant:" + grant.grantId(), new AuditRow(Event.REVOCATION,
                    intent.sessionId(), entry.origin, entry.level, entry.duration, at, source, null));
        }
        try { store.acknowledgeRevocationAudit(intent); }
        catch (RuntimeException unavailable) {
            // The journal is durable. Retaining this intent is safe because projection is idempotent by operation.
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
