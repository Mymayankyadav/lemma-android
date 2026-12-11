package io.github.mymayankyadav.lemma.browser.siteaccess;

import io.github.mymayankyadav.lemma.gateway.keys.SiteGrantSignatures;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/** Current grants and durable revocations for one verified owner and phone. */
public final class SiteGrantStore {
    private static final int STATE_FORMAT = 4;
    private static final int MAX_ENTRIES = 16_384;

    public record Enrollment(String ownerId, String phoneId, String rulesKeyId, byte[] rulesSpki,
            String approvalKeyId, byte[] approvalSpki) {
        public Enrollment {
            if (!SiteGrant.validId(ownerId) || !SiteGrant.validId(phoneId) || !SiteGrant.validId(rulesKeyId)
                    || !SiteGrant.validId(approvalKeyId) || rulesKeyId.equals(approvalKeyId)) {
                throw new IllegalArgumentException("Invalid site-grant enrollment");
            }
            rulesSpki = rulesSpki.clone();
            approvalSpki = approvalSpki.clone();
        }

        @Override public byte[] rulesSpki() { return rulesSpki.clone(); }
        @Override public byte[] approvalSpki() { return approvalSpki.clone(); }
    }

    public record Snapshot(List<SignedSiteGrant> grants, Set<String> revokedGrantIds) {
        public Snapshot {
            grants = Collections.unmodifiableList(new ArrayList<>(grants));
            revokedGrantIds = Collections.unmodifiableSet(new HashSet<>(revokedGrantIds));
        }
    }

    public record Revocation(boolean accepted, SiteGrant statement) {}

    /** The operation and its original audit metadata commit with the tombstones, before journal delivery. */
    public record RevocationIntent(String operationId, String grantId, String origin, String source,
            String sessionId, long auditTimeMillis, String installedLevel, List<SiteGrant> statements) {
        public RevocationIntent {
            if (!SiteGrant.validId(operationId) || (grantId == null) == (origin == null)
                    || (grantId != null && !SiteGrant.validId(grantId))
                    || (origin != null && !SiteGrant.isCanonicalOrigin(origin))
                    || !("phone".equals(source) || "web".equals(source) || "ipad".equals(source))
                    || (sessionId != null && !SiteGrant.validId(sessionId)) || auditTimeMillis < 0
                    || (installedLevel != null && (origin == null || !("read-only".equals(installedLevel)
                            || "everyday".equals(installedLevel) || "transaction".equals(installedLevel))))) {
                throw new IllegalArgumentException("Invalid revoke audit intent");
            }
            statements = Collections.unmodifiableList(new ArrayList<>(statements));
            for (SiteGrant grant : statements) {
                if ((grantId != null && !grantId.equals(grant.grantId()))
                        || (origin != null && !origin.equals(grant.origin())))
                    throw new IllegalArgumentException("Revoke audit claims do not match the selector");
            }
        }
    }

    private record StoredRevocation(RevocationIntent intent, boolean audited) {}

    /** Exact A5 result bytes: a newly signed retry is not idempotent at Core. */
    public record GrantResult(byte[] resultUtf8, byte[] signatureDer) {
        public GrantResult {
            if (resultUtf8 == null || resultUtf8.length == 0 || resultUtf8.length > 1_048_576
                    || signatureDer == null || signatureDer.length == 0 || signatureDer.length > 128)
                throw new IllegalArgumentException("Invalid grant result envelope");
            resultUtf8 = resultUtf8.clone();
            signatureDer = signatureDer.clone();
        }
        @Override public byte[] resultUtf8() { return resultUtf8.clone(); }
        @Override public byte[] signatureDer() { return signatureDer.clone(); }
        @Override public boolean equals(Object other) {
            return other instanceof GrantResult value && java.util.Arrays.equals(resultUtf8, value.resultUtf8)
                    && java.util.Arrays.equals(signatureDer, value.signatureDer);
        }
        @Override public int hashCode() {
            return 31 * java.util.Arrays.hashCode(resultUtf8) + java.util.Arrays.hashCode(signatureDer);
        }
    }

    /** The sealed intent retains the exact proof, audit metadata and optional result before audit delivery. */
    public record Delivery(String requestId, String sessionId, String source, long auditTimeMillis,
            SignedSiteGrant proof, GrantResult result) {
        public Delivery {
            if (!SiteGrant.validId(requestId) || !SiteGrant.validId(sessionId)
                    || !("step".equals(source) || "chat".equals(source)) || auditTimeMillis < 0
                    || proof == null || (result == null && !"step".equals(source))
                    || (proof.statement().sessionId() != null && !sessionId.equals(proof.statement().sessionId())))
                throw new IllegalArgumentException("Invalid grant delivery");
        }
    }

    private record State(Map<String, SignedSiteGrant> grants, Map<String, SiteGrant> revoked,
            Map<String, String> pendingSessions, Map<String, Delivery> deliveries,
            Map<String, StoredRevocation> revocations) {}

    private final Enrollment enrollment;
    private final SealedSiteGrantFile file;
    private SiteGrantSignatures signatures;
    // Writers hold this store's monitor. Guard readers only compare this volatile fence.
    private volatile long generation;
    public long generation() { return generation; }

    private final Function<String, SiteAccessCoordinator.AuditRow> grantJournal;
    // A new store instance cannot reactivate a session proof from disk. The proof is retained for revoke metadata.
    private final Map<String, String> liveSessionGrants = new HashMap<>();
    private final Map<String, String> livePending = new HashMap<>();
    private final Set<String> endedSessions = new HashSet<>();
    private final Set<String> pendingRevocations = new HashSet<>();

    SiteGrantStore(Enrollment enrollment, SealedSiteGrantFile file) {
        this(enrollment, file, ignored -> null);
    }

    SiteGrantStore(Enrollment enrollment, SealedSiteGrantFile file,
            Function<String, SiteAccessCoordinator.AuditRow> grantJournal) {
        this.enrollment = enrollment;
        this.file = file;
        this.grantJournal = Objects.requireNonNull(grantJournal);
        useApprovalKey(enrollment.approvalKeyId(), enrollment.approvalSpki());
    }

    /** Change only the A18 verifier. Revocations, in-flight writes and session retirement share this lock. */
    public synchronized void useApprovalKey(String keyId, byte[] spki) {
        try {
            generation++;
            signatures = new SiteGrantSignatures(enrollment.rulesSpki(), spki, keyId);
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("Invalid site-grant enrollment", e);
        }
    }

    /** A missing, copied or corrupted committed file throws and the caller must withhold site grants. */
    public synchronized Snapshot snapshot(String sessionId, String defaultsRevision, long nowEpochSeconds) {
        if ((sessionId != null && !SiteGrant.validId(sessionId)) || !SiteGrant.validRevision(defaultsRevision)) {
            throw new IllegalArgumentException("Invalid site-grant evaluation context");
        }
        return file.access(transaction -> {
            State state = decode(transaction.read());
            var revoked = new HashSet<>(state.revoked.keySet());
            revoked.addAll(pendingRevocations);
            var active = new ArrayList<SignedSiteGrant>();
            for (SignedSiteGrant proof : state.grants.values()) {
                String id = proof.statement().grantId();
                if (!revoked.contains(id) && !state.pendingSessions.containsKey(id)
                        && isActive(proof, sessionId, defaultsRevision, nowEpochSeconds) && journaled(state, id)) {
                    active.add(proof);
                }
            }
            return new Snapshot(active, revoked);
        });
    }

    /** Saves a newly approved proof for the live Drive session. */
    boolean put(SignedSiteGrant proof, String sessionId, String defaultsRevision,
            long nowEpochSeconds) {
        return put(proof, sessionId, defaultsRevision, nowEpochSeconds, () -> {});
    }

    /** Run the durable audit write after validation and before a proof can become active. */
    synchronized boolean put(SignedSiteGrant proof, String sessionId, String defaultsRevision, long nowEpochSeconds,
            Runnable beforeCommit) {
        generation++;
        return persist(proof, sessionId, defaultsRevision, nowEpochSeconds, false, beforeCommit);
    }

    /** Retains an inactive signed proof while local approval and durable audit are completed. */
    synchronized boolean putPending(SignedSiteGrant proof, String sessionId, String defaultsRevision, long nowEpochSeconds) {
        generation++;
        return persist(proof, sessionId, defaultsRevision, nowEpochSeconds, true, () -> {});
    }

    private boolean persist(SignedSiteGrant proof, String sessionId, String defaultsRevision, long nowEpochSeconds,
            boolean pending, Runnable beforeCommit) {
        Objects.requireNonNull(proof, "proof");
        Objects.requireNonNull(beforeCommit, "beforeCommit");
        SiteGrant claims = proof.statement();
        if (!admissible(proof, sessionId, defaultsRevision, nowEpochSeconds)) return false;
        return file.access(transaction -> {
            State current = decode(transaction.read());
            String id = claims.grantId();
            if (current.revoked.containsKey(id)) return false;
            SignedSiteGrant existing = current.grants.get(id);
            if (existing != null) {
                if (!existing.equals(proof)) return false;
                String stagedSession = current.pendingSessions.get(id);
                return pending ? sessionId.equals(stagedSession) && sessionId.equals(livePending.get(id))
                        : stagedSession == null && isActive(existing, sessionId, defaultsRevision, nowEpochSeconds)
                                && journaled(current, id);
            }
            if (hasActiveOrigin(current, claims.origin(), sessionId, defaultsRevision, nowEpochSeconds)) return false;
            current.grants.put(id, proof);
            if (pending) current.pendingSessions.put(id, sessionId);
            byte[] next = encode(current);
            beforeCommit.run();
            transaction.replace(next);
            if (pending) livePending.put(id, sessionId);
            else if (claims.sessionId() != null) liveSessionGrants.put(id, sessionId);
            return true;
        });
    }

    /** Activates the exact staged proof only in the window that submitted it. */
    synchronized boolean activate(SignedSiteGrant proof, String sessionId, String defaultsRevision, long nowEpochSeconds) {
        return completePreparation(proof, sessionId, defaultsRevision, nowEpochSeconds, null);
    }

    /** Prepares the original result without granting access until its journal row commits. */
    synchronized boolean prepareDelivery(SignedSiteGrant proof, String sessionId, String defaultsRevision,
            long nowEpochSeconds, Delivery delivery) {
        Objects.requireNonNull(delivery);
        if (!proof.equals(delivery.proof()) || !sessionId.equals(delivery.sessionId())) return false;
        return completePreparation(proof, sessionId, defaultsRevision, nowEpochSeconds, delivery);
    }

    private boolean completePreparation(SignedSiteGrant proof, String sessionId, String defaultsRevision, long nowEpochSeconds,
            Delivery delivery) {
        generation++;
        if (!admissible(proof, sessionId, defaultsRevision, nowEpochSeconds)) return false;
        SiteGrant claims = proof.statement();
        String id = claims.grantId();
        if (!sessionId.equals(livePending.get(id))) return false;
        return file.access(transaction -> {
            State current = decode(transaction.read());
            if (current.revoked.containsKey(id) || !proof.equals(current.grants.get(id))
                    || !sessionId.equals(current.pendingSessions.get(id))
                    || hasActiveOrigin(current, claims.origin(), sessionId, defaultsRevision, nowEpochSeconds)) return false;
            current.pendingSessions.remove(id);
            if (delivery != null) current.deliveries.put(id, delivery);
            transaction.replace(encode(current));
            livePending.remove(id);
            if (claims.sessionId() != null) liveSessionGrants.put(id, sessionId);
            return true;
        });
    }

    boolean hasGrantAudit(Delivery delivery) {
        try {
            return SiteAccessCoordinator.grantAuditRow(delivery)
                    .equals(grantJournal.apply(delivery.proof().statement().grantId()));
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean journaled(State state, String grantId) {
        // Older outbox entries also require journal evidence. Acknowledged entries already had it.
        var delivery = state.deliveries.get(grantId);
        return delivery == null || hasGrantAudit(delivery);
    }

    synchronized boolean canJournal(Delivery delivery, String defaultsRevision, long nowEpochSeconds) {
        var grant = delivery.proof().statement();
        var id = grant.grantId();
        return file.access(transaction -> {
            State current = decode(transaction.read());
            return delivery.equals(current.deliveries.get(id)) && delivery.proof().equals(current.grants.get(id))
                    && !current.pendingSessions.containsKey(id) && !pendingRevocations.contains(id)
                    && isActive(delivery.proof(), grant.sessionId(), defaultsRevision, nowEpochSeconds);
        });
    }

    /** Retains ended/revoked intents for audit and full-snapshot reconciliation, never for renewed authority. */
    public synchronized List<Delivery> pendingDeliveries() {
        return file.access(transaction -> Collections.unmodifiableList(new ArrayList<>(decode(transaction.read()).deliveries.values())));
    }

    synchronized void acknowledgeDelivery(Delivery delivered, long nowEpochSeconds) {
        generation++;
        file.access(transaction -> {
            State current = decode(transaction.read());
            String id = delivered.proof().statement().grantId();
            if (delivered.equals(current.deliveries.get(id))) {
                var proof = current.grants.get(id);
                if (proof != null && !hasGrantAudit(delivered)) {
                    var grant = proof.statement();
                    if (nowEpochSeconds < grant.expiresAtEpochSecond() && !endedSessions.contains(grant.sessionId()))
                        return null;
                    // Retire an expired unaudited proof in the same commit that removes its gate.
                    current.grants.remove(id);
                    current.pendingSessions.remove(id);
                    current.revoked.put(id, grant);
                }
                current.deliveries.remove(id);
                transaction.replace(encode(current));
            }
            return null;
        });
    }

    /** Tombstones valid IDs even when the grant has already disappeared from the active list. */
    public synchronized boolean revoke(String grantId) {
        return revokeWithReceipt(grantId).accepted();
    }

    /** The receipt carries encrypted-store metadata for audit even after expiry or key rotation. */
    public synchronized Revocation revokeWithReceipt(String grantId) {
        if (!SiteGrant.validId(grantId)) return new Revocation(false, null);
        generation++;
        pendingRevocations.add(grantId);
        Revocation result = file.access(transaction -> {
            State current = decode(transaction.read());
            if (current.revoked.containsKey(grantId)) return new Revocation(true, current.revoked.get(grantId));
            SignedSiteGrant removed = current.grants.remove(grantId);
            current.pendingSessions.remove(grantId);
            SiteGrant claims = removed == null ? null : removed.statement();
            current.revoked.put(grantId, claims);
            transaction.replace(encode(current));
            return new Revocation(true, claims);
        });
        clearLiveGrant(grantId);
        return result;
    }

    /** An idempotent Core operation retains its first audit context across restart and retransmission. */
    synchronized RevocationIntent revokeWithAudit(String operationId, String grantId, String origin, String source,
            String sessionId, long auditTimeMillis, String installedLevel) {
        generation++;
        var requested = new RevocationIntent(operationId, grantId, origin, source, sessionId, auditTimeMillis,
                installedLevel, Collections.emptyList());
        var intent = file.access(transaction -> {
            State current = decode(transaction.read());
            var existing = current.revocations.get(operationId);
            if (existing != null) {
                var first = existing.intent();
                if (!Objects.equals(first.grantId(), grantId) || !Objects.equals(first.origin(), origin)
                        || !first.source().equals(source))
                    throw new IllegalArgumentException("The revoke operation changed its selector or source");
                return first;
            }
            var statements = new ArrayList<SiteGrant>();
            if (grantId != null) {
                var proof = current.grants.remove(grantId);
                current.pendingSessions.remove(grantId);
                SiteGrant grant = proof == null ? current.revoked.get(grantId) : proof.statement();
                current.revoked.put(grantId, grant);
                if (grant != null) statements.add(grant);
            } else {
                var grants = current.grants.values().iterator();
                while (grants.hasNext()) {
                    var grant = grants.next().statement();
                    if (!origin.equals(grant.origin())) continue;
                    grants.remove();
                    current.pendingSessions.remove(grant.grantId());
                    current.revoked.put(grant.grantId(), grant);
                    statements.add(grant);
                }
            }
            var committed = new RevocationIntent(requested.operationId(), grantId, origin, source, sessionId,
                    auditTimeMillis, installedLevel, statements);
            current.revocations.put(operationId, new StoredRevocation(committed, false));
            transaction.replace(encode(current));
            return committed;
        });
        if (intent.grantId() != null) clearLiveGrant(intent.grantId());
        for (var grant : intent.statements()) clearLiveGrant(grant.grantId());
        return intent;
    }

    synchronized List<RevocationIntent> pendingRevocationAudits() {
        return file.access(transaction -> {
            var intents = new ArrayList<RevocationIntent>();
            for (var record : decode(transaction.read()).revocations.values()) {
                if (!record.audited()) intents.add(record.intent());
            }
            return intents;
        });
    }

    synchronized void acknowledgeRevocationAudit(RevocationIntent delivered) {
        file.access(transaction -> {
            State current = decode(transaction.read());
            var stored = current.revocations.get(delivered.operationId());
            if (stored != null && stored.intent().equals(delivered) && !stored.audited()) {
                current.revocations.put(delivered.operationId(), new StoredRevocation(delivered, true));
                transaction.replace(encode(current));
            }
            return null;
        });
    }

    private void clearLiveGrant(String grantId) {
        pendingRevocations.remove(grantId);
        livePending.remove(grantId);
        liveSessionGrants.remove(grantId);
    }

    /** Retires the session as well as any late signing result produced for it. */
    public synchronized void endSession(String sessionId) {
        if (!SiteGrant.validId(sessionId)) throw new IllegalArgumentException("Invalid Drive session ID");
        endedSessions.add(sessionId);
        liveSessionGrants.values().removeIf(sessionId::equals);
        livePending.values().removeIf(sessionId::equals);
    }

    private boolean admissible(SignedSiteGrant proof, String sessionId, String defaultsRevision, long nowEpochSeconds) {
        if (proof == null || !SiteGrant.validId(sessionId) || endedSessions.contains(sessionId)) return false;
        SiteGrant claims = proof.statement();
        return binds(claims) && claims.defaultsRevision().equals(defaultsRevision) && claims.isCurrent(nowEpochSeconds)
                && (claims.sessionId() == null || claims.sessionId().equals(sessionId))
                && !pendingRevocations.contains(claims.grantId()) && signatures.verifies(proof);
    }

    private boolean hasActiveOrigin(State state, String origin, String sessionId, String defaultsRevision, long nowEpochSeconds) {
        for (SignedSiteGrant proof : state.grants.values()) {
            SiteGrant grant = proof.statement();
            if (origin.equals(grant.origin()) && !state.pendingSessions.containsKey(grant.grantId())
                    && isActive(proof, sessionId, defaultsRevision, nowEpochSeconds)) return true;
        }
        return false;
    }

    private boolean isActive(SignedSiteGrant proof, String sessionId, String defaultsRevision, long nowEpochSeconds) {
        SiteGrant grant = proof.statement();
        return binds(grant) && grant.defaultsRevision().equals(defaultsRevision) && grant.isCurrent(nowEpochSeconds)
                && (grant.sessionId() == null || (grant.sessionId().equals(sessionId)
                        && sessionId.equals(liveSessionGrants.get(grant.grantId()))))
                && signatures.verifies(proof);
    }

    private boolean binds(SiteGrant grant) {
        return enrollment.ownerId().equals(grant.ownerId()) && enrollment.phoneId().equals(grant.phoneId());
    }

    private State decode(byte[] contents) throws IOException {
        var state = new State(new LinkedHashMap<>(), new HashMap<>(), new HashMap<>(), new LinkedHashMap<>(),
                new LinkedHashMap<>());
        if (contents == null) return state;
        try (var input = new DataInputStream(new ByteArrayInputStream(contents))) {
            int format = input.readInt();
            if (format < 1 || format > STATE_FORMAT) throw new IOException("Unrecognized site-grant state");
            int grantCount = count(input.readInt());
            for (int i = 0; i < grantCount; i++) {
                SiteGrant grant = readClaims(input);
                var proof = new SignedSiteGrant(grant, input.readUTF(), input.readUTF());
                if (!binds(grant) || state.grants.putIfAbsent(grant.grantId(), proof) != null) {
                    throw new IOException("Invalid stored site grant");
                }
            }
            int revokedCount = count(input.readInt());
            for (int i = 0; i < revokedCount; i++) {
                String id = input.readUTF();
                SiteGrant claims = input.readBoolean() ? readClaims(input) : null;
                if (!SiteGrant.validId(id) || state.revoked.containsKey(id) || state.grants.containsKey(id)
                        || (claims != null && (!claims.grantId().equals(id) || !binds(claims)))) {
                    throw new IOException("Invalid site-grant revocation");
                }
                state.revoked.put(id, claims);
            }
            if (format >= 2) {
                int pendingCount = count(input.readInt());
                for (int i = 0; i < pendingCount; i++) {
                    String id = input.readUTF();
                    String session = input.readUTF();
                    SignedSiteGrant proof = state.grants.get(id);
                    if (proof == null || !SiteGrant.validId(session)
                            || (proof.statement().sessionId() != null && !session.equals(proof.statement().sessionId()))
                            || state.pendingSessions.putIfAbsent(id, session) != null) {
                        throw new IOException("Invalid pending site grant");
                    }
                }
            }
            if (format >= 3) {
                int deliveries = count(input.readInt());
                for (int i = 0; i < deliveries; i++) {
                    String request = input.readUTF();
                    String session = input.readUTF();
                    String source = input.readUTF();
                    long time = input.readLong();
                    var proof = new SignedSiteGrant(readClaims(input), input.readUTF(), input.readUTF());
                    var delivery = new Delivery(request, session, source, time, proof, input.readBoolean()
                            ? new GrantResult(readBytes(input, 1_048_576), readBytes(input, 128)) : null);
                    String id = proof.statement().grantId();
                    // The sealed commit authenticates historical records. Rotation invalidates their
                    // authority in isActive, not the owner's unrelated grants and revoke tombstones.
                    if (!binds(proof.statement())
                            || (!proof.equals(state.grants.get(id)) && !state.revoked.containsKey(id))
                            || state.deliveries.putIfAbsent(id, delivery) != null)
                        throw new IOException("Invalid stored grant delivery");
                }
            }
            if (format >= 4) {
                int operations = count(input.readInt());
                for (int i = 0; i < operations; i++) {
                    String operation = input.readUTF();
                    String grantId = nullable(input);
                    String origin = nullable(input);
                    String source = input.readUTF();
                    String session = nullable(input);
                    long time = input.readLong();
                    String level = nullable(input);
                    var statements = new ArrayList<SiteGrant>();
                    int affected = count(input.readInt());
                    for (int j = 0; j < affected; j++) {
                        var grant = readClaims(input);
                        if (!binds(grant) || !grant.equals(state.revoked.get(grant.grantId())))
                            throw new IOException("Revoke audit intent does not match a saved tombstone");
                        statements.add(grant);
                    }
                    var intent = new RevocationIntent(operation, grantId, origin, source, session, time, level, statements);
                    if (state.revocations.putIfAbsent(operation, new StoredRevocation(intent, input.readBoolean())) != null)
                        throw new IOException("Duplicate revoke operation");
                }
            }
            if (input.read() != -1) throw new IOException("Unexpected site-grant state data");
            return state;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid site-grant state", invalid);
        }
    }

    private static byte[] encode(State state) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeInt(STATE_FORMAT);
            output.writeInt(count(state.grants.size()));
            for (SignedSiteGrant proof : state.grants.values()) {
                writeClaims(output, proof.statement());
                output.writeUTF(proof.signatureBase64());
                output.writeUTF(proof.passkeySignatureBase64());
            }
            output.writeInt(count(state.revoked.size()));
            for (var entry : state.revoked.entrySet()) {
                output.writeUTF(entry.getKey());
                output.writeBoolean(entry.getValue() != null);
                if (entry.getValue() != null) writeClaims(output, entry.getValue());
            }
            output.writeInt(count(state.pendingSessions.size()));
            for (var entry : state.pendingSessions.entrySet()) {
                output.writeUTF(entry.getKey());
                output.writeUTF(entry.getValue());
            }
            output.writeInt(count(state.deliveries.size()));
            for (Delivery delivery : state.deliveries.values()) {
                output.writeUTF(delivery.requestId());
                output.writeUTF(delivery.sessionId());
                output.writeUTF(delivery.source());
                output.writeLong(delivery.auditTimeMillis());
                writeClaims(output, delivery.proof().statement());
                output.writeUTF(delivery.proof().signatureBase64());
                output.writeUTF(delivery.proof().passkeySignatureBase64());
                output.writeBoolean(delivery.result() != null);
                if (delivery.result() != null) {
                    writeBytes(output, delivery.result().resultUtf8());
                    writeBytes(output, delivery.result().signatureDer());
                }
            }
            output.writeInt(count(state.revocations.size()));
            for (var record : state.revocations.values()) {
                var intent = record.intent();
                output.writeUTF(intent.operationId());
                nullable(output, intent.grantId());
                nullable(output, intent.origin());
                output.writeUTF(intent.source());
                nullable(output, intent.sessionId());
                output.writeLong(intent.auditTimeMillis());
                nullable(output, intent.installedLevel());
                output.writeInt(count(intent.statements().size()));
                for (SiteGrant grant : intent.statements()) writeClaims(output, grant);
                output.writeBoolean(record.audited());
            }
        }
        return bytes.toByteArray();
    }

    private static String nullable(DataInputStream input) throws IOException {
        return input.readBoolean() ? input.readUTF() : null;
    }

    private static void nullable(DataOutputStream output, String value) throws IOException {
        output.writeBoolean(value != null);
        if (value != null) output.writeUTF(value);
    }

    private static byte[] readBytes(DataInputStream input, int limit) throws IOException {
        int size = input.readInt();
        if (size < 1 || size > limit) throw new IOException("Invalid delivery length");
        byte[] bytes = new byte[size];
        input.readFully(bytes);
        return bytes;
    }

    private static void writeBytes(DataOutputStream output, byte[] bytes) throws IOException {
        output.writeInt(bytes.length);
        output.write(bytes);
    }

    private static int count(int entries) throws IOException {
        if (entries < 0 || entries > MAX_ENTRIES) throw new IOException("Invalid site-grant entry count");
        return entries;
    }

    private static SiteGrant readClaims(DataInputStream input) throws IOException {
        String grantId = input.readUTF();
        String ownerId = input.readUTF();
        String phoneId = input.readUTF();
        String origin = input.readUTF();
        String group = input.readUTF();
        String duration = input.readUTF();
        String sessionId = input.readUTF();
        return new SiteGrant(grantId, ownerId, phoneId, origin, group, duration,
                sessionId.isEmpty() ? null : sessionId, input.readLong(), input.readLong(), input.readUTF());
    }

    private static void writeClaims(DataOutputStream output, SiteGrant grant) throws IOException {
        output.writeUTF(grant.grantId());
        output.writeUTF(grant.ownerId());
        output.writeUTF(grant.phoneId());
        output.writeUTF(grant.origin());
        output.writeUTF(grant.group());
        output.writeUTF(grant.duration());
        output.writeUTF(grant.sessionId() == null ? "" : grant.sessionId());
        output.writeLong(grant.issuedAtEpochSecond());
        output.writeLong(grant.expiresAtEpochSecond());
        output.writeUTF(grant.defaultsRevision());
    }
}
