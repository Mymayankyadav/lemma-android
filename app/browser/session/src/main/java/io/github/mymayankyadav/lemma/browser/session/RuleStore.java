package io.github.mymayankyadav.lemma.browser.session;

import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.Scope;
import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.TargetKind;
import io.github.mymayankyadav.lemma.gateway.keys.PolicyEditVerifier;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Action;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision;
import java.io.IOException;
import java.lang.ref.WeakReference;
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
import java.util.function.Consumer;
import java.util.function.Function;

/** Imports authenticated Core rule changes for the Kit. The Kit evaluates the resulting policy. */
public final class RuleStore {
    // Share observations by monitor identity without retaining retired stores.
    private static final List<StorageObservation> OBSERVATIONS = new ArrayList<>();

    static final class Observation {
        private Observation() {}
    }

    private static final class StorageObservation extends WeakReference<Object> {
        // Publish invalidation before a tightening can write or block on durable storage.
        private volatile Observation current = new Observation();

        private StorageObservation(Object monitor) { super(monitor); }
    }

    public record Key(TargetKind kind, String target, Action action, UUID session) {
        public Key {
            Objects.requireNonNull(kind);
            Objects.requireNonNull(target);
            Objects.requireNonNull(action);
        }
    }

    public record Edit(Key key, Decision decision, String revision, byte[] statement, String signature,
            Instant acceptedAt) {
        public Edit(Key key, Decision decision, String revision, byte[] statement, String signature) {
            this(key, decision, revision, statement, signature, null);
        }
        public Edit {
            Objects.requireNonNull(key);
            Objects.requireNonNull(decision);
            statement = statement == null ? null : statement.clone();
        }

        @Override public byte[] statement() { return statement == null ? null : statement.clone(); }
    }

    public enum Refusal { SESSION_CHANGED, MISSING_PROOF, STALE_REVISION, INVALID_PROOF }

    public record Rejected(Key key, Refusal reason) {}
    public record Row(Decision decision, Set<String> signedRevisions) {
        public Row {
            signedRevisions = Collections.unmodifiableSet(new HashSet<>(signedRevisions));
        }
    }

    /** The caller builds the store from this phone's A5 enrollment, never from a rule row. */
    public record Enrollment(String ownerId, String phoneId, String keyId, String defaultsRevision, byte[] spki) {
        public Enrollment { spki = spki.clone(); }
        @Override public byte[] spki() { return spki.clone(); }
    }

    public interface PermanentRules {
        /** All instances for one backing store must return the same monitor. */
        default Object transactionLock() { return this; }
        Map<Key, Row> load(Enrollment enrollment);
        void replace(Enrollment enrollment, Map<Key, Row> current);
    }

    private final Enrollment enrollment;
    private final PermanentRules persistence;
    private final Object storageLock;
    private final StorageObservation observation;
    private final Clock clock;
    private final Function<Key, Decision> baseline;
    private final Consumer<Rejected> audit;
    private Map<Key, Row> rows;
    private UUID session;

    public RuleStore(Enrollment enrollment, PermanentRules persistence, Clock clock,
            Function<Key, Decision> baseline, Consumer<Rejected> audit) {
        this.enrollment = Objects.requireNonNull(enrollment);
        this.persistence = Objects.requireNonNull(persistence);
        this.clock = Objects.requireNonNull(clock);
        this.baseline = Objects.requireNonNull(baseline);
        this.audit = Objects.requireNonNull(audit);
        storageLock = Objects.requireNonNull(persistence.transactionLock());
        observation = observationFor(storageLock);
        synchronized (storageLock) {
            rows = loadPermanent();
        }
    }

    private static StorageObservation observationFor(Object monitor) {
        synchronized (OBSERVATIONS) {
            OBSERVATIONS.removeIf(storage -> storage.get() == null);
            for (var storage : OBSERVATIONS) {
                if (storage.get() == monitor) return storage;
            }
            var storage = new StorageObservation(monitor);
            OBSERVATIONS.add(storage);
            return storage;
        }
    }

    Observation observe() {
        synchronized (storageLock) {
            return observation.current;
        }
    }

    /** A nonblocking fence for a read-only projection prepared on the account worker. */
    boolean stillObserved(Observation captured) { return observation.current == captured; }

    /** Verify an external snapshot against existing signed edits without modifying the live rule store. */
    RuleStore detached() {
        synchronized (storageLock) {
            var initial = loadPermanent();
            return new RuleStore(enrollment, new PermanentRules() {
                public Map<Key, Row> load(Enrollment unused) { return initial; }
                public void replace(Enrollment unused, Map<Key, Row> updated) {
                    initial.clear();
                    initial.putAll(updated);
                }
            }, clock, baseline, audit);
        }
    }

    public Decision decision(Key key) {
        synchronized (storageLock) {
            Row row = key.session() == null ? loadPermanent().get(key) : rows.get(key);
            return row == null ? base(key) : row.decision();
        }
    }

    public void importEdits(List<Edit> edits) {
        synchronized (storageLock) {
            applyEdits(session, edits, false);
        }
    }

    void blockSite(String origin) {
        var edits = new ArrayList<Edit>();
        for (var action : Action.values()) {
            edits.add(new Edit(new Key(TargetKind.SITE, origin, action, null), Decision.BLOCKED, null, null, null));
        }
        importEdits(edits);
    }

    boolean siteBlocked(String origin) {
        synchronized (storageLock) {
            var current = loadPermanent();
            for (var action : Action.values()) {
                var row = current.get(new Key(TargetKind.SITE, origin, action, null));
                if (row == null || row.decision() != Decision.BLOCKED) return false;
            }
            return true;
        }
    }

    Map<Key, Row> importSnapshot(Observation beforeFetch, UUID session, List<Edit> edits) throws IOException {
        synchronized (storageLock) {
            if (beforeFetch != observation.current) throw new IOException("Browser policy changed during the rules fetch");
            applyEdits(session, edits, true);
            return Collections.unmodifiableMap(rows);
        }
    }

    private void applyEdits(UUID session, List<Edit> edits, boolean acceptedSnapshot) {
        // Re-read and verify against durable state under the same lock as the replacement.
        Map<Key, Row> updated = loadPermanent();
        if (Objects.equals(this.session, session)) {
            rows.forEach((key, row) -> {
                if (key.session() != null) updated.put(key, row);
            });
        }
        boolean permanentChanged = false;
        boolean accepted = acceptedSnapshot;
        for (Edit edit : edits) {
            Key key = edit.key();
            if (key.session() != null && !key.session().equals(session)) {
                audit.accept(new Rejected(key, Refusal.SESSION_CHANGED));
                continue;
            }
            Row current = updated.get(key);
            Decision prior = current == null ? base(key) : current.decision();
            if (current != null && edit.decision() == prior) {
                accepted = true;
                continue;
            }
            Set<String> revisions = current == null ? Collections.emptySet() : current.signedRevisions();
            if (edit.decision().ordinal() > prior.ordinal()) {
                Refusal failure = checkProof(edit, prior, revisions);
                if (failure != null) {
                    audit.accept(new Rejected(key, failure));
                    continue;
                }
                revisions = new HashSet<>(revisions);
                revisions.add(edit.revision());
            }
            updated.put(key, new Row(edit.decision(), revisions));
            accepted = true;
            if (key.session() == null) permanentChanged = true;
        }
        // A repeated Block still supersedes snapshots already in flight.
        if (accepted) observation.current = new Observation();
        if (permanentChanged) {
            Map<Key, Row> permanent = new HashMap<>(updated);
            permanent.keySet().removeIf(key -> key.session() != null);
            persistence.replace(enrollment, permanent);
        }
        rows = updated;
        this.session = session;
    }

    private Map<Key, Row> loadPermanent() {
        Map<Key, Row> permanent = new HashMap<>(persistence.load(enrollment));
        permanent.keySet().removeIf(key -> key.session() != null);
        return permanent;
    }

    private Decision base(Key key) {
        Decision decision = baseline.apply(key);
        return decision == null ? Decision.BLOCKED : decision;
    }

    private Refusal checkProof(Edit edit, Decision prior, Set<String> signedRevisions) {
        if (edit.statement() == null || edit.signature() == null) return Refusal.MISSING_PROOF;
        String revision = edit.revision();
        if (!validRevision(revision) || signedRevisions.contains(revision)) return Refusal.STALE_REVISION;
        Key key = edit.key();
        // A9's policy-edit frame has no session ID. Session loosening needs the separate B11
        // statement, which the Kit checks at use time. A permanent proof can never authorize it.
        if (key.session() != null) return Refusal.INVALID_PROOF;
        var expected = new PolicyEditVerifier.Expected(enrollment.keyId(), enrollment.ownerId(), enrollment.phoneId(),
                revision, enrollment.defaultsRevision(), key.kind(), key.target(), key.action(), Scope.PERMANENT,
                prior, edit.decision());
        Instant now = clock.instant();
        Instant checkedAt = edit.acceptedAt() == null ? now : edit.acceptedAt();
        return !checkedAt.isAfter(now) && PolicyEditVerifier.verify(expected, enrollment.spki(), edit.statement(),
                edit.signature(), checkedAt.getEpochSecond()) ? null : Refusal.INVALID_PROOF;
    }

    static boolean validRevision(String revision) {
        return revision != null && revision.matches("[a-f0-9]{64}");
    }
}
