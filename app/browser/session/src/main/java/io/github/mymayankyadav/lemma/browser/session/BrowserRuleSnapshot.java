package io.github.mymayankyadav.lemma.browser.session;

import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement;
import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.TargetKind;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Action;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import static io.github.mymayankyadav.lemma.gateway.WireValues.*;

/** Binds the Kit's scoped rules to the owner-authenticated Core policy snapshot. */
public final class BrowserRuleSnapshot {
    private final Map<RuleStore.Key, RuleStore.Row> rules;
    private final Map<RuleStore.Key, Decision> effective;
    private final UUID session;
    private final String revision;
    private final Map<String, List<String>> groups;

    private BrowserRuleSnapshot(Map<RuleStore.Key, RuleStore.Row> rules, Map<RuleStore.Key, Decision> effective,
            UUID session, String revision,
            Map<String, List<String>> groups) {
        this.rules = rules;
        this.effective = effective;
        this.session = session;
        this.revision = revision;
        this.groups = groups;
    }

    public String revision() { return revision; }

    @FunctionalInterface
    interface RulesFetch {
        AndroidLifeGateway.RulesSnapshot read() throws IOException;
    }

    /** Fetch off the activity thread before handing the policy to the Kit. */
    public static BrowserRuleSnapshot load(AndroidLifeGateway gateway, AndroidLifeGateway.Connection connection,
            UUID session, RuleStore store) throws IOException {
        return load(() -> gateway.rules(connection), session, connection.defaultsRevision(), store);
    }

    static BrowserRuleSnapshot load(RulesFetch fetch, UUID session, String defaultsRevision, RuleStore store)
            throws IOException {
        var beforeFetch = store.observe();
        return importPolicy(fetch.read(), session, defaultsRevision, store, beforeFetch);
    }

    static BrowserRuleSnapshot importPolicy(AndroidLifeGateway.RulesSnapshot response, UUID session,
            String defaultsRevision, RuleStore store) throws IOException {
        return load(() -> response, session, defaultsRevision, store);
    }

    static BrowserRuleSnapshot importPolicy(AndroidLifeGateway.RulesSnapshot response, UUID session,
            String defaultsRevision, RuleStore store, RuleStore.Observation beforeFetch) throws IOException {
        return importPolicy(response, session, defaultsRevision, store, beforeFetch, false);
    }

    /** Provider-specific Kit defaults may differ from Drive's unlisted baseline. The owner's effective
     * decision always caps Personal access, including when verifying an exact proof against local edits. */
    public static BrowserRuleSnapshot personalPolicy(AndroidLifeGateway.RulesSnapshot response, String defaultsRevision,
            RuleStore detached) throws IOException {
        return importPolicy(response, null, defaultsRevision, detached, detached.observe(), true);
    }

    private static BrowserRuleSnapshot importPolicy(AndroidLifeGateway.RulesSnapshot response, UUID session,
            String defaultsRevision, RuleStore store, RuleStore.Observation beforeFetch, boolean capEffective) throws IOException {
        try {
            var policy = response.policy();
            var revision = text(policy, "revision");
            if (!defaultsRevision.equals(text(policy, "defaultsRevision")) || !RuleStore.validRevision(revision)
                    || !java.util.Objects.equals(session, optionalUuid(policy, "sessionId"))) {
                throw new IOException("Browser policy changed");
            }
            var groups = groups(response.groups());
            var edits = new ArrayList<RuleStore.Edit>();
            var effective = new HashMap<RuleStore.Key, Decision>();
            var targets = policy.getJSONArray("targets");
            for (int i = 0; i < targets.length(); i++) {
                var row = targets.getJSONObject(i);
                String target = text(row, "target");
                TargetKind kind = switch (text(row, "kind")) {
                    case "site" -> TargetKind.SITE;
                    case "group" -> TargetKind.GROUP;
                    default -> throw new IllegalArgumentException("Unknown rule target");
                };
                if (kind == TargetKind.SITE) checkOrigin(target);
                else if (!target.matches("_[0-9a-f-]{36}")) throw new IllegalArgumentException("Invalid group id");
                readEdits(edits, effective, row.getJSONArray("permanent"), kind, target, null, capEffective);
                if (session != null) readEdits(edits, effective, row.getJSONArray("session"), kind, target, session, capEffective);
            }
            return new BrowserRuleSnapshot(store.importSnapshot(beforeFetch, session, edits), effective,
                    session, revision, groups);
        } catch (JSONException | RuntimeException malformed) {
            throw new IOException("Invalid browser rule snapshot", malformed);
        }
    }

    /** The Kit runs its built-in rules and step policy on these scoped inputs. */
    public Decision scoped(String origin, Action action, boolean duringSession) {
        UUID scope = duringSession ? session : null;
        if (duringSession && scope == null) return null;
        Decision decision = decision(new RuleStore.Key(TargetKind.SITE, origin, action, scope));
        for (String group : groups.getOrDefault(origin, java.util.Collections.emptyList())) {
            Decision groupDecision = decision(new RuleStore.Key(TargetKind.GROUP, group, action, scope));
            if (groupDecision != null && (decision == null || groupDecision.ordinal() < decision.ordinal())) {
                decision = groupDecision;
            }
        }
        return decision;
    }

    private Decision decision(RuleStore.Key key) {
        var row = rules.get(key);
        var restriction = effective.get(key);
        if (row == null) return restriction;
        return restriction == null || row.decision().ordinal() < restriction.ordinal() ? row.decision() : restriction;
    }

    private static Map<String, List<String>> groups(JSONArray rows) throws JSONException {
        Map<String, List<String>> indexed = new HashMap<>();
        for (int i = 0; i < rows.length(); i++) {
            var row = rows.getJSONObject(i);
            String id = "_" + uuid(row, "id");
            var sites = row.getJSONArray("sites");
            for (int j = 0; j < sites.length(); j++) {
                String origin = sites.getString(j);
                checkOrigin(origin);
                indexed.computeIfAbsent(origin, ignored -> new ArrayList<>()).add(id);
            }
        }
        return indexed;
    }

    private static void readEdits(List<RuleStore.Edit> edits, Map<RuleStore.Key, Decision> effective,
            JSONArray choices, TargetKind kind, String target,
            UUID session, boolean capEffective) throws JSONException {
        for (int i = 0; i < choices.length(); i++) {
            var row = choices.getJSONObject(i);
            String wireAction = text(row, "action");
            if (BrowserSafetyPolicy.isPasskeyAction(wireAction)) continue;
            final Action action = action(wireAction);
            var key = new RuleStore.Key(kind, target, action, session);
            final Decision choice;
            final boolean scoped = row.has("scopedDecision");
            if (capEffective && scoped && !row.isNull("decision")) {
                effective.merge(key, decision(text(row, "decision")), (first, second) ->
                        first.ordinal() < second.ordinal() ? first : second);
            }
            if (!scoped) {
                // OS-L28 includes null defaults and inherited choices. They constrain this
                // authenticated snapshot, but are not durable edits to an exact site/group.
                if (row.isNull("decision")) continue;
                choice = decision(text(row, "decision"));
                effective.merge(key, choice, (first, second) ->
                        first.ordinal() < second.ordinal() ? first : second);
            } else {
                if (row.isNull("scopedDecision")) continue;
                choice = decision(text(row, "scopedDecision"));
            }
            // Group membership is applied when looking up an origin. An inherited restriction
            // must not overwrite the saved choice at this exact target and scope.
            var proof = row.optJSONObject("policyEdit");
            if (proof != null && Boolean.FALSE.equals(row.opt("unsigned"))) {
                try {
                    byte[] raw = text(proof, "statement").getBytes(StandardCharsets.US_ASCII);
                    var parsed = PolicyEditStatement.parse(raw);
                    // Core may report an inherited group proof in a site row.
                    if (parsed.targetKind() == kind && parsed.target().equals(target)
                            && parsed.action() == action && parsed.to() == choice) {
                        String signature = text(proof, "signatureBase64");
                        Instant accepted = time(row, "acceptedAt");
                        edits.add(new RuleStore.Edit(key, choice, parsed.policyRevision(), raw, signature, accepted));
                        continue;
                    }
                } catch (JSONException | RuntimeException malformedProof) {
                    // A proof that cannot be checked still leaves a possible tightening.
                }
            }
            if (scoped) edits.add(new RuleStore.Edit(key, choice, null, null, null));
        }
    }

    private static Action action(String wire) {
        for (var value : Action.values()) if (value.wireName().equals(wire)) return value;
        throw new IllegalArgumentException("Unknown rule action");
    }

    private static Decision decision(String wire) {
        for (var value : Decision.values()) if (value.wireName().equals(wire)) return value;
        throw new IllegalArgumentException("Unknown rule decision");
    }

    private static void checkOrigin(String candidate) {
        URI uri = URI.create(candidate);
        if (!candidate.matches("https://[a-z0-9][a-z0-9.-]{0,252}(?::[1-9][0-9]{0,4})?")
                || uri.getHost() == null || uri.getPort() == 443 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("Noncanonical rule origin");
        }
    }
}
