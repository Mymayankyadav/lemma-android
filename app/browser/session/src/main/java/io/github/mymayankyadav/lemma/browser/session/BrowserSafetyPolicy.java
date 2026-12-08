package io.github.mymayankyadav.lemma.browser.session;

import java.net.URI;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** OS-L28's owner-authenticated policy. It contains switches and origins, never a secret. */
public final class BrowserSafetyPolicy {
    private static final String CODE = "secret.fill.code";
    private static final String PASSWORD = "secret.fill.password";
    private static final Set<String> PASSKEY_ACTIONS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "order", "send", "account.create", "account.change", "delete", CODE, PASSWORD)));
    private final boolean codes;
    private final boolean passwords;
    private final Set<String> blockedCodes;
    private final Set<String> blockedPasswords;
    private final String revision;
    private final Set<String> blockedActions;

    private BrowserSafetyPolicy(boolean codes, boolean passwords, Set<String> blockedCodes,
            Set<String> blockedPasswords, String revision, Set<String> blockedActions) {
        this.codes = codes;
        this.passwords = passwords;
        this.blockedCodes = Collections.unmodifiableSet(new HashSet<>(blockedCodes));
        this.blockedPasswords = Collections.unmodifiableSet(new HashSet<>(blockedPasswords));
        this.revision = revision;
        this.blockedActions = Collections.unmodifiableSet(new HashSet<>(blockedActions));
    }

    public static BrowserSafetyPolicy denied() {
        return new BrowserSafetyPolicy(false, false, Collections.emptySet(), Collections.emptySet(), "", Collections.emptySet());
    }

    /** Only accepts the result of AndroidLifeGateway.rules for this active connection. */
    public static BrowserSafetyPolicy parse(JSONObject policy, UUID session, String defaultsRevision) {
        try {
            if (policy == null || session == null || !session.toString().equals(policy.opt("sessionId"))
                    || defaultsRevision == null || !defaultsRevision.equals(policy.opt("defaultsRevision"))) {
                throw new IllegalArgumentException("Browser safety belongs to another session");
            }
            Object revision = policy.get("revision");
            if (!(revision instanceof String text) || !text.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Invalid browser safety revision");
            }
            JSONObject switches = policy.getJSONObject("browserSafety");
            boolean codes = bool(switches, "smsCodes");
            boolean passwords = bool(switches, "passwordFill");
            JSONArray globalRules = policy.getJSONArray("browserSafetyRules");
            if (globalRules.length() != 2 || !matchesGlobal(globalRules, CODE, codes)
                    || !matchesGlobal(globalRules, PASSWORD, passwords)) {
                throw new IllegalArgumentException("Browser safety switches disagree with the policy");
            }
            Set<String> blockedCodes = new HashSet<>();
            Set<String> blockedPasswords = new HashSet<>();
            Set<String> seen = new HashSet<>();
            Set<String> blockedActions = new HashSet<>();
            JSONArray targets = policy.getJSONArray("targets");
            for (int i = 0; i < targets.length(); i++) {
                JSONObject target = targets.getJSONObject(i);
                if (!"site".equals(target.get("kind"))) continue;
                String origin = target.getString("target");
                if (!canonicalOrigin(origin) || !seen.add(origin)) {
                    throw new IllegalArgumentException("Invalid browser safety site");
                }
                for (String scope : new String[]{"permanent", "session"}) {
                    JSONArray choices = target.getJSONArray(scope);
                    if (blocked(choices, CODE)) blockedCodes.add(origin);
                    if (blocked(choices, PASSWORD)) blockedPasswords.add(origin);
                    for (String action : PASSKEY_ACTIONS) {
                        if (blocked(choices, action)) blockedActions.add(origin + "\n" + action);
                    }
                }
            }
            return new BrowserSafetyPolicy(codes, passwords, blockedCodes, blockedPasswords, text, blockedActions);
        } catch (JSONException invalid) {
            throw new IllegalArgumentException("Invalid browser safety policy", invalid);
        }
    }

    public String revision() { return revision; }
    static boolean isPasskeyAction(String action) { return PASSKEY_ACTIONS.contains(action); }
    public boolean allowsCode(String origin) { return codes && canonicalOrigin(origin) && !blockedCodes.contains(origin); }
    public boolean allowsPassword(String origin) { return passwords && canonicalOrigin(origin) && !blockedPasswords.contains(origin); }
    public boolean allowsPasskey(String origin, String action) {
        if (revision.isEmpty() || !canonicalOrigin(origin) || !PASSKEY_ACTIONS.contains(action)
                || blockedActions.contains(origin + "\n" + action)) return false;
        return CODE.equals(action) ? allowsCode(origin) : !PASSWORD.equals(action) || allowsPassword(origin);
    }

    private static boolean bool(JSONObject value, String key) throws JSONException {
        Object flag = value.get(key);
        if (!(flag instanceof Boolean)) throw new IllegalArgumentException("Expected a browser safety boolean");
        return (Boolean) flag;
    }

    private static boolean matchesGlobal(JSONArray rules, String action, boolean enabled) throws JSONException {
        int count = 0;
        for (int i = 0; i < rules.length(); i++) {
            JSONObject rule = rules.getJSONObject(i);
            if (!action.equals(rule.get("action"))) continue;
            count++;
            if (!(enabled ? "passkey" : "blocked").equals(rule.get("decision"))) return false;
            if (enabled && !Boolean.FALSE.equals(rule.get("unsigned"))) return false;
        }
        return count == 1;
    }

    private static boolean blocked(JSONArray choices, String action) throws JSONException {
        boolean seen = false;
        boolean blocked = false;
        for (int i = 0; i < choices.length(); i++) {
            JSONObject choice = choices.getJSONObject(i);
            if (!action.equals(choice.get("action"))) continue;
            if (seen) throw new IllegalArgumentException("Duplicate browser safety decision");
            seen = true;
            Object decision = choice.get("decision");
            if (!"blocked".equals(decision) && !"passkey".equals(decision)) {
                throw new IllegalArgumentException("Invalid browser safety decision");
            }
            blocked = "blocked".equals(decision) || !Boolean.FALSE.equals(choice.get("unsigned"));
        }
        return blocked;
    }

    private static boolean canonicalOrigin(String value) {
        if (value == null) return false;
        try {
            URI uri = URI.create(value);
            int port = uri.getPort();
            return uri.getHost() != null && value.matches("https://[a-z0-9][a-z0-9.-]{0,252}(?::[1-9][0-9]{0,4})?")
                    && !uri.getHost().endsWith(".") && port != 443 && port <= 65535;
        } catch (IllegalArgumentException invalid) { return false; }
    }
}
