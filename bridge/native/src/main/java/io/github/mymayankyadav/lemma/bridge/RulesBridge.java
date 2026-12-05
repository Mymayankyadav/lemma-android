package io.github.mymayankyadav.lemma.bridge;

import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Action;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Preset;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/** Owner rules operations over the host's current B11 policy and native app session. */
public final class RulesBridge {
    private static final int MAX_CHANGES = 64;
    private static final long MAX_PROOF_SECONDS = 300;
    private static final Set<String> FIXED_ACTIONS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "sensitive.input", "send", "account.create", "order", "payment")));
    private static final Pattern TARGET = Pattern.compile("(?:https://)?[a-z0-9][a-z0-9_.-]{0,252}(?::[1-9][0-9]{0,4})?");

    public enum Scope {
        ALL("all"), SESSION("session");

        private final String wireName;

        Scope(String wireName) {
            this.wireName = wireName;
        }

        static Scope parse(String value) {
            for (Scope scope : values()) {
                if (scope.wireName.equals(value)) return scope;
            }
            throw new IllegalArgumentException("Unknown rule scope");
        }
    }

    public enum Source {
        FIXED, DEFAULT, GROUP, SITE, SESSION;

        String wireName() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    public record Change(String target, String actionClass, Decision decision, Scope scope) {}

    /** Bounds for a B11 proof from trusted config. The ceiling includes the other applicable restrictions. */
    public record Relaxation(String origin, Decision classDefault, Decision ceiling) {}

    /** The current effective rule for this target, action, and scope. Group and fixed rows have no relaxation. */
    public record Rule(Change current, Source source, boolean signedHere, Relaxation relaxation) {}

    /** The enrolled A5 rules key and the active browser session, distinct from the app sign-in session. */
    public record SigningContext(String keyId, String phoneId, String browserSessionId, String policyRevision,
        String defaultsRevision, Preset preset, long sessionExpiresAtEpochSecond) {}

    public record Snapshot(String ownerId, String authSessionId, long revision, SigningContext signingContext,
        List<Rule> rules) {
        public Snapshot {
            Objects.requireNonNull(ownerId, "ownerId");
            Objects.requireNonNull(authSessionId, "authSessionId");
            if (ownerId.isEmpty() || authSessionId.isEmpty()) throw new IllegalArgumentException("Expected an owner session");
            rules = Collections.unmodifiableList(new ArrayList<>(rules));
        }
    }

    public record Proof(RulesRelaxationStatement statement, String signatureBase64) {}
    public record Update(Change change, Proof proof) {}

    public interface Store {
        /** Returns the authenticated owner's immutable snapshot, or null when signed out. */
        Snapshot snapshot();

        /**
         * Apply the entire batch only if the owner, app and browser sessions, policy and rule state still
         * match the expected snapshot and each proof is current at commit. A failed commit applies nothing.
         * A signed update is for its exact origin and browser session, never a persistent authorization.
         */
        boolean applyIfCurrent(Snapshot expected, List<Update> updates);
    }

    public interface Signer {
        boolean available();

        /** Returns A5's signature or null on refusal. Checks the snapshot before opening the app lock. */
        CompletableFuture<String> sign(RulesRelaxationStatement statement, BooleanSupplier current);
    }

    private record RuleKey(String target, String actionClass, Scope scope) {
        RuleKey(Change change) {
            this(change.target(), change.actionClass(), change.scope());
        }
    }

    private record PlannedChange(Change change, Relaxation relaxation) {}

    private static final class Transaction {
        final Snapshot snapshot;
        final List<PlannedChange> changes;
        final Consumer<JSONObject> reply;
        final List<Update> updates = new ArrayList<>();
        int nextChange;
        CompletableFuture<String> pendingSignature;

        Transaction(Snapshot snapshot, List<PlannedChange> changes, Consumer<JSONObject> reply) {
            this.snapshot = snapshot;
            this.changes = changes;
            this.reply = reply;
        }
    }

    private final Store store;
    private final Signer signer;
    private final LongSupplier epochSeconds;
    private Transaction active;

    public RulesBridge(Store store, Signer signer) {
        this(store, signer, () -> System.currentTimeMillis() / 1_000);
    }

    public RulesBridge(Store store, Signer signer, LongSupplier epochSeconds) {
        this.store = Objects.requireNonNull(store, "store");
        this.signer = Objects.requireNonNull(signer, "signer");
        this.epochSeconds = Objects.requireNonNull(epochSeconds, "epochSeconds");
    }

    public JSONObject get(LifeBridge.OwnerSession owner) {
        if (owner == null) return failure("sign_in_required");
        try {
            Snapshot snapshot = store.snapshot();
            if (!matchesOwner(owner, snapshot)) return failure("state_changed");
            JSONArray rules = new JSONArray();
            Set<Map<String, Object>> displayed = new HashSet<>();
            for (Rule rule : snapshot.rules()) {
                Change current = rule.current();
                Map<String, Object> view = new HashMap<>();
                view.put("target", current.target());
                view.put("actionClass", current.actionClass());
                view.put("decision", current.decision().wireName());
                view.put("source", rule.source().wireName());
                view.put("signedHere", rule.signedHere());
                if (displayed.add(view)) rules.put(new JSONObject(view));
            }
            return snapshot.equals(store.snapshot()) ? success("rules", rules) : failure("state_changed");
        } catch (RuntimeException failure) {
            return failure("unavailable");
        }
    }

    public boolean canSign(LifeBridge.OwnerSession owner) {
        try {
            Snapshot snapshot = store.snapshot();
            return matchesOwner(owner, snapshot) && snapshot.signingContext() != null
                && epochSeconds.getAsLong() < snapshot.signingContext().sessionExpiresAtEpochSecond()
                && signer.available();
        } catch (RuntimeException failure) {
            return false;
        }
    }

    public synchronized void set(LifeBridge.OwnerSession owner, JSONObject options, Consumer<JSONObject> reply) {
        if (owner == null) {
            reply.accept(failure("sign_in_required"));
            return;
        }
        if (active != null) {
            reply.accept(failure("unavailable"));
            return;
        }
        List<Change> changes;
        try {
            changes = parseChanges(options);
        } catch (IllegalArgumentException invalid) {
            reply.accept(failure("invalid_request"));
            return;
        }

        Snapshot snapshot;
        List<PlannedChange> planned;
        try {
            snapshot = store.snapshot();
            if (!matchesOwner(owner, snapshot)) {
                reply.accept(failure("state_changed"));
                return;
            }
            planned = plan(snapshot, changes);
        } catch (IllegalArgumentException invalid) {
            reply.accept(failure("invalid_request"));
            return;
        } catch (UnsupportedOperationException unsupported) {
            reply.accept(failure("unsupported"));
            return;
        } catch (RuntimeException failure) {
            reply.accept(failure("unavailable"));
            return;
        }
        active = new Transaction(snapshot, planned, reply);
        advance(active);
    }

    private static boolean matchesOwner(LifeBridge.OwnerSession owner, Snapshot snapshot) {
        return owner != null && snapshot != null && owner.ownerId().equals(snapshot.ownerId())
            && owner.sessionId().equals(snapshot.authSessionId());
    }

    public synchronized void cancel() {
        Transaction transaction = active;
        if (transaction == null) return;
        active = null;
        if (transaction.pendingSignature != null) transaction.pendingSignature.cancel(false);
        transaction.reply.accept(failure("state_changed"));
    }

    private void advance(Transaction transaction) {
        CompletableFuture<String> pending = null;
        RulesRelaxationStatement statement = null;
        Change change = null;
        JSONObject result = null;
        try {
            if (!isCurrent(transaction)) {
                result = failure("state_changed");
            }
            while (result == null && pending == null && transaction.nextChange < transaction.changes.size()) {
                PlannedChange item = transaction.changes.get(transaction.nextChange++);
                change = item.change();
                if (item.relaxation() == null) {
                    transaction.updates.add(new Update(change, null));
                } else if (!signer.available()) {
                    result = failure("authentication_failed");
                } else {
                    statement = statement(transaction.snapshot, item, epochSeconds.getAsLong());
                    pending = Objects.requireNonNull(signer.sign(statement, () -> isCurrent(transaction)));
                }
            }
            if (result == null && pending == null) result = apply(transaction);
        } catch (StaleSession expired) {
            result = failure("state_changed");
        } catch (RuntimeException failure) {
            result = failure("unavailable");
        }

        if (result != null) {
            finish(transaction, result);
            return;
        }
        transaction.pendingSignature = pending;
        Change signedChange = change;
        RulesRelaxationStatement signedStatement = statement;
        pending.whenComplete((signature, failure) -> signed(transaction, signedChange, signedStatement,
            failure == null ? signature : null));
    }

    private synchronized void signed(Transaction transaction, Change change, RulesRelaxationStatement statement,
        String signature) {
        if (transaction != active) return;
        transaction.pendingSignature = null;
        try {
            if (!isCurrent(transaction)) {
                finish(transaction, failure("state_changed"));
                return;
            }
        } catch (RuntimeException unavailable) {
            finish(transaction, failure("unavailable"));
            return;
        }
        if (signature == null || signature.isEmpty()) {
            finish(transaction, failure("authentication_failed"));
            return;
        }
        transaction.updates.add(new Update(change, new Proof(statement, signature)));
        advance(transaction);
    }

    private boolean isCurrent(Transaction transaction) {
        return transaction.snapshot.equals(store.snapshot());
    }

    private JSONObject apply(Transaction transaction) {
        for (Update update : transaction.updates) {
            Proof proof = update.proof();
            if (proof == null) continue;
            long now = epochSeconds.getAsLong();
            if (now < proof.statement().issuedAtEpochSecond() || now >= proof.statement().expiresAtEpochSecond()) {
                return failure("state_changed");
            }
            if (!signer.available()) return failure("authentication_failed");
        }
        if (transaction.updates.isEmpty()) return success("applied", 0);
        return store.applyIfCurrent(transaction.snapshot, Collections.unmodifiableList(transaction.updates))
            ? success("applied", transaction.updates.size()) : failure("state_changed");
    }

    private void finish(Transaction transaction, JSONObject result) {
        active = null;
        transaction.reply.accept(result);
    }

    private static List<Change> parseChanges(JSONObject options) {
        if (options == null || options.length() != 1 || !(options.opt("changes") instanceof JSONArray array)
            || array.length() == 0 || array.length() > MAX_CHANGES) {
            throw new IllegalArgumentException("Expected between 1 and 64 rule changes");
        }
        List<Change> changes = new ArrayList<>();
        Set<RuleKey> keys = new HashSet<>();
        for (int index = 0; index < array.length(); index++) {
            if (!(array.opt(index) instanceof JSONObject row) || row.length() != 4) {
                throw new IllegalArgumentException("Expected a rule change");
            }
            String target = string(row, "target");
            String actionClass = string(row, "actionClass");
            if (!TARGET.matcher(target).matches() || (action(actionClass) == null && !FIXED_ACTIONS.contains(actionClass))) {
                throw new IllegalArgumentException("Unknown target or action");
            }
            Change change = new Change(target, actionClass, decision(string(row, "decision")),
                Scope.parse(string(row, "scope")));
            if (!keys.add(new RuleKey(change))) throw new IllegalArgumentException("Duplicate rule");
            changes.add(change);
        }
        return changes;
    }

    private static List<PlannedChange> plan(Snapshot snapshot, List<Change> changes) {
        Map<RuleKey, Rule> current = new HashMap<>();
        for (Rule rule : snapshot.rules()) {
            if (current.put(new RuleKey(rule.current()), rule) != null) throw new IllegalStateException("Ambiguous policy");
        }
        List<PlannedChange> planned = new ArrayList<>();
        for (Change change : changes) {
            Rule row = current.get(new RuleKey(change));
            if (row == null) throw new IllegalArgumentException("Rule is absent from current policy");
            Decision previous = row.current().decision();
            if ((row.source() == Source.FIXED || FIXED_ACTIONS.contains(change.actionClass()))
                && change.decision() != Decision.BLOCKED) throw new IllegalArgumentException("Rule remains blocked");
            if (change.decision() == previous) continue;
            if (change.decision().ordinal() < previous.ordinal()) {
                planned.add(new PlannedChange(change, null));
                continue;
            }
            Relaxation relaxation = row.relaxation();
            // B11 only recognizes an exact, time-bounded class exception for the active browser session.
            if (snapshot.signingContext() == null || change.scope() != Scope.SESSION || relaxation == null
                || action(change.actionClass()) == null || change.decision().ordinal() <= relaxation.classDefault().ordinal()
                || change.decision().ordinal() > relaxation.ceiling().ordinal()) {
                throw new UnsupportedOperationException("No B11 class exception for this change");
            }
            planned.add(new PlannedChange(change, relaxation));
        }
        return planned;
    }

    private static RulesRelaxationStatement statement(Snapshot snapshot, PlannedChange item, long now) {
        SigningContext context = snapshot.signingContext();
        if (now < 0 || now >= context.sessionExpiresAtEpochSecond()) throw new StaleSession();
        long expires = now + Math.min(context.sessionExpiresAtEpochSecond() - now, MAX_PROOF_SECONDS);
        Change change = item.change();
        Relaxation relaxation = item.relaxation();
        return new RulesRelaxationStatement(context.keyId(), snapshot.ownerId(), context.phoneId(),
            context.browserSessionId(), context.policyRevision(), context.defaultsRevision(), relaxation.origin(),
            action(change.actionClass()), context.preset(), relaxation.classDefault(), change.decision(), now, expires);
    }

    private static final class StaleSession extends RuntimeException {}

    private static Action action(String value) {
        for (Action action : Action.values()) {
            if (action.wireName().equals(value)) return action;
        }
        return null;
    }

    private static Decision decision(String value) {
        for (Decision decision : Decision.values()) {
            if (decision.wireName().equals(value)) return decision;
        }
        throw new IllegalArgumentException("Unknown decision");
    }

    private static String string(JSONObject row, String field) {
        if (row.opt(field) instanceof String value) return value;
        throw new IllegalArgumentException("Expected a string field");
    }

    private static JSONObject success(String key, Object value) {
        Map<String, Object> fields = new HashMap<>();
        fields.put("ok", true);
        fields.put(key, value);
        return new JSONObject(fields);
    }

    private static JSONObject failure(String error) {
        Map<String, Object> fields = new HashMap<>();
        fields.put("ok", false);
        fields.put("error", error);
        return new JSONObject(fields);
    }
}
