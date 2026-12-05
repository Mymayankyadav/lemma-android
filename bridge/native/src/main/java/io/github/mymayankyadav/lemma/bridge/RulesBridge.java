package io.github.mymayankyadav.lemma.bridge;

import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Action;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Preset;

import java.nio.charset.StandardCharsets;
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
import java.util.stream.Collectors;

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

    /** The configured site origin or group ID for a rule row, resolved by the native store. */
    public record PolicyTarget(PolicyEditStatement.TargetKind kind, String value) {}

    /** Bounds for a B11 proof from trusted config. The ceiling includes the other applicable restrictions. */
    public record Relaxation(Decision classDefault, Decision ceiling) {}

    /** The effective rule and its canonical target are supplied by the native store. */
    public record Rule(Change current, Source source, boolean signedHere, PolicyTarget target, Relaxation relaxation) {}

    public record BrowserSession(String id, Preset preset, long expiresAtEpochSecond) {}

    /** Enrollment and policy revisions exist independently of an optional active B11 browser session. */
    public record SigningContext(String keyId, String phoneId, String policyRevision, String defaultsRevision,
        BrowserSession browserSession) {}

    public record Snapshot(String ownerId, String authSessionId, long revision, SigningContext signingContext,
        List<Rule> rules) {
        public Snapshot {
            Objects.requireNonNull(ownerId, "ownerId");
            Objects.requireNonNull(authSessionId, "authSessionId");
            if (ownerId.isEmpty() || authSessionId.isEmpty()) throw new IllegalArgumentException("Expected an owner session");
            rules = Collections.unmodifiableList(new ArrayList<>(rules));
        }
    }

    public record PolicyEditProof(PolicyEditStatement statement, String signatureBase64) {}
    public record SessionExceptionProof(RulesRelaxationStatement statement, String signatureBase64) {}
    public record Update(Change change, PolicyEditProof policyEdit, SessionExceptionProof sessionException) {}

    public interface Store {
        /** Returns the authenticated owner's immutable snapshot, or null when signed out. */
        Snapshot snapshot();

        /**
         * Preparing a batch returns its fresh, never-reused policy revision without making the edits
         * visible. Returns null if the snapshot is stale. The revision must be ready for signing
         * before any proof is added to the batch.
         */
        String nextPolicyRevision(Snapshot expected, List<Change> changes);

        /**
         * Atomically apply the batch and publish the prepared policy revision only if the owner,
         * sessions, policy and rules still match the expected snapshot and every proof is current.
         * Policy-edit proofs bind the prior revision. Use the newly published revision for B11
         * evaluation in the same active browser session. A failed commit applies nothing.
         */
        boolean applyIfCurrent(Snapshot expected, String nextPolicyRevision, List<Update> updates);
    }

    public interface Signer {
        boolean available();

        /** Each call checks the snapshot before opening the app lock and returns null on refusal. */
        CompletableFuture<String> sign(RulesRelaxationStatement statement, BooleanSupplier current);

        CompletableFuture<String> signPolicyEdit(PolicyEditStatement statement, BooleanSupplier current);
    }

    private record RuleKey(String target, String actionClass, Scope scope) {
        RuleKey(Change change) {
            this(change.target(), change.actionClass(), change.scope());
        }
    }

    private record PlannedChange(Change change, Rule prior) {
        boolean loosens() {
            return change.decision().ordinal() > prior.current().decision().ordinal();
        }
    }

    private static final class Transaction {
        final Snapshot snapshot;
        final String nextPolicyRevision;
        final List<PlannedChange> changes;
        final Consumer<JSONObject> reply;
        final List<Update> updates = new ArrayList<>();
        int nextChange;
        CompletableFuture<String> pendingSignature;

        Transaction(Snapshot snapshot, String nextPolicyRevision, List<PlannedChange> changes, Consumer<JSONObject> reply) {
            this.snapshot = snapshot;
            this.nextPolicyRevision = nextPolicyRevision;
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
            return matchesOwner(owner, snapshot) && snapshot.signingContext() != null && signer.available();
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
        String nextPolicyRevision;
        try {
            snapshot = store.snapshot();
            if (!matchesOwner(owner, snapshot)) {
                reply.accept(failure("state_changed"));
                return;
            }
            planned = plan(snapshot, changes);
            if (planned.isEmpty()) {
                reply.accept(snapshot.equals(store.snapshot()) ? appliedResult(Collections.emptyList()) : failure("state_changed"));
                return;
            }
            List<Change> edits = planned.stream().map(PlannedChange::change).collect(Collectors.toList());
            nextPolicyRevision = store.nextPolicyRevision(snapshot, Collections.unmodifiableList(edits));
            if (nextPolicyRevision == null) {
                reply.accept(failure("state_changed"));
                return;
            }
            SigningContext context = snapshot.signingContext();
            if (!PolicyEditStatement.isRevision(nextPolicyRevision)
                    || (context != null && nextPolicyRevision.equals(context.policyRevision()))) {
                reply.accept(failure("unavailable"));
                return;
            }
        } catch (IllegalArgumentException invalid) {
            reply.accept(failure("invalid_request"));
            return;
        } catch (RuntimeException failure) {
            reply.accept(failure("unavailable"));
            return;
        }
        active = new Transaction(snapshot, nextPolicyRevision, planned, reply);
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
        try {
            if (!isCurrent(transaction)) {
                finish(transaction, failure("state_changed"));
                return;
            }
            while (transaction.nextChange < transaction.changes.size()) {
                PlannedChange item = transaction.changes.get(transaction.nextChange++);
                if (item.loosens()) {
                    signLoosening(transaction, item);
                    return;
                }
                transaction.updates.add(new Update(item.change(), null, null));
            }
            finish(transaction, apply(transaction));
        } catch (StaleSession expired) {
            finish(transaction, failure("state_changed"));
        } catch (RuntimeException failure) {
            finish(transaction, failure("unavailable"));
        }
    }

    private void signLoosening(Transaction transaction, PlannedChange item) {
        SigningContext context = transaction.snapshot.signingContext();
        if (context == null || !signer.available()) {
            finish(transaction, failure("authentication_failed"));
            return;
        }
        long now = epochSeconds.getAsLong();
        var edit = policyEdit(transaction.snapshot, item, now);
        var exception = sessionException(transaction.snapshot, transaction.nextPolicyRevision, item, now);
        awaitSignature(transaction, signer.signPolicyEdit(edit, () -> isCurrent(transaction)), signature -> {
            PolicyEditProof proof = new PolicyEditProof(edit, signature);
            if (exception == null) {
                acceptUpdate(transaction, new Update(item.change(), proof, null));
            } else if (!edit.isCurrent(epochSeconds.getAsLong())) {
                finish(transaction, failure("state_changed"));
            } else {
                awaitSignature(transaction, signer.sign(exception, () -> isCurrent(transaction)), sessionSignature ->
                    acceptUpdate(transaction, new Update(item.change(), proof,
                        new SessionExceptionProof(exception, sessionSignature))));
            }
        });
    }

    private void awaitSignature(Transaction transaction, CompletableFuture<String> pending, Consumer<String> accept) {
        transaction.pendingSignature = Objects.requireNonNull(pending);
        pending.whenComplete((signature, error) -> signed(transaction, error == null ? signature : null, accept));
    }

    private synchronized void signed(Transaction transaction, String signature, Consumer<String> accept) {
        if (transaction != active) return;
        transaction.pendingSignature = null;
        try {
            if (!isCurrent(transaction)) {
                finish(transaction, failure("state_changed"));
            } else if (signature == null || signature.isEmpty()) {
                finish(transaction, failure("authentication_failed"));
            } else {
                accept.accept(signature);
            }
        } catch (RuntimeException unavailable) {
            finish(transaction, failure("unavailable"));
        }
    }

    private void acceptUpdate(Transaction transaction, Update update) {
        transaction.updates.add(update);
        advance(transaction);
    }

    private boolean isCurrent(Transaction transaction) {
        return transaction.snapshot.equals(store.snapshot());
    }

    private JSONObject apply(Transaction transaction) {
        for (Update update : transaction.updates) {
            PolicyEditProof proof = update.policyEdit();
            if (proof == null) continue;
            long now = epochSeconds.getAsLong();
            if (!proof.statement().isCurrent(now)) return failure("state_changed");
            SessionExceptionProof exception = update.sessionException();
            if (exception != null && (now < exception.statement().issuedAtEpochSecond()
                    || now >= exception.statement().expiresAtEpochSecond())) return failure("state_changed");
            if (!signer.available()) return failure("authentication_failed");
        }
        JSONObject result = appliedResult(transaction.updates);
        if (store.applyIfCurrent(transaction.snapshot, transaction.nextPolicyRevision,
                Collections.unmodifiableList(transaction.updates))) return result;
        return failure("state_changed");
    }

    private void finish(Transaction transaction, JSONObject result) {
        if (transaction != active) return;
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
            if ((!PolicyEditStatement.isRuleId(target) && !TARGET.matcher(target).matches())
                    || (action(actionClass) == null && !FIXED_ACTIONS.contains(actionClass))) {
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
            planned.add(new PlannedChange(change, row));
        }
        return planned;
    }

    private static PolicyEditStatement policyEdit(Snapshot snapshot, PlannedChange item, long now) {
        SigningContext context = snapshot.signingContext();
        Change change = item.change();
        PolicyTarget target = item.prior().target();
        boolean session = change.scope() == Scope.SESSION;
        long limit = session && context.browserSession() != null ? context.browserSession().expiresAtEpochSecond() : Long.MAX_VALUE;
        return new PolicyEditStatement(context.keyId(), snapshot.ownerId(), context.phoneId(), context.policyRevision(),
            context.defaultsRevision(), target.kind(), target.value(), action(change.actionClass()),
            session ? PolicyEditStatement.Scope.SESSION : PolicyEditStatement.Scope.PERMANENT,
            item.prior().current().decision(), change.decision(), now, expiration(now, limit));
    }

    private static RulesRelaxationStatement sessionException(Snapshot snapshot, String nextPolicyRevision,
            PlannedChange item, long now) {
        SigningContext context = snapshot.signingContext();
        BrowserSession browser = context.browserSession();
        Change change = item.change();
        PolicyTarget target = item.prior().target();
        Relaxation relaxation = item.prior().relaxation();
        // The B11 proof covers a session exception above its installed class default.
        if (browser == null || change.scope() != Scope.SESSION || target.kind() != PolicyEditStatement.TargetKind.SITE
                || relaxation == null || change.decision().ordinal() <= relaxation.classDefault().ordinal()
                || change.decision().ordinal() > relaxation.ceiling().ordinal()) return null;
        return new RulesRelaxationStatement(context.keyId(), snapshot.ownerId(), context.phoneId(),
            browser.id(), nextPolicyRevision, context.defaultsRevision(), target.value(),
            action(change.actionClass()), browser.preset(), relaxation.classDefault(), change.decision(),
            now, expiration(now, browser.expiresAtEpochSecond()));
    }

    private static long expiration(long now, long limit) {
        if (now < 0 || now >= limit) throw new StaleSession();
        return now + Math.min(limit - now, MAX_PROOF_SECONDS);
    }

    private static JSONObject appliedResult(List<Update> updates) {
        JSONArray changes = new JSONArray();
        for (Update update : updates) {
            Change change = update.change();
            Map<String, Object> row = new HashMap<>();
            row.put("target", change.target());
            row.put("actionClass", change.actionClass());
            row.put("decision", change.decision().wireName());
            row.put("scope", change.scope().wireName);
            if (update.policyEdit() != null) {
                row.put("policyEdit", wireProof(update.policyEdit().statement().signingBytes(), update.policyEdit().signatureBase64()));
            }
            if (update.sessionException() != null) {
                row.put("sessionException", wireProof(update.sessionException().statement().signingBytes(),
                    update.sessionException().signatureBase64()));
            }
            changes.put(new JSONObject(row));
        }
        Map<String, Object> fields = new HashMap<>();
        fields.put("ok", true);
        fields.put("applied", updates.size());
        fields.put("changes", changes);
        return new JSONObject(fields);
    }

    private static JSONObject wireProof(byte[] statement, String signature) {
        Map<String, Object> fields = new HashMap<>();
        fields.put("statement", new String(statement, StandardCharsets.US_ASCII));
        fields.put("signatureBase64", signature);
        return new JSONObject(fields);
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
