package io.github.mymayankyadav.lemma.browser.session;

import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** Executes the production OS-L28 parser with its real response shape. */
public final class BrowserSafetyPolicyTest {
    private static final UUID SESSION = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final String DEFAULTS = "b".repeat(64);
    private static final String SITE = "https://shop.fixture.test";
    private static final String CODE = "secret.fill.code";
    private static final String PASSWORD = "secret.fill.password";
    private static int checks;

    public static void main(String[] args) {
        var on = parse(policy(true, true));
        check(on.allowsCode(SITE) && on.allowsPassword(SITE), "authenticated defaults");
        check(!parse(policy(false, true)).allowsCode(SITE), "code switch off");
        check(parse(policy(false, true)).allowsPassword(SITE), "independent password switch");
        check(!parse(policy(true, false)).allowsPassword(SITE), "password switch off");
        check(!BrowserSafetyPolicy.denied().allowsCode(SITE), "unavailable policy");
        check(!BrowserSafetyPolicy.denied().allowsPasskey(SITE, "order"), "unavailable passkey policy");
        check(on.allowsPasskey(SITE, "order"), "authenticated order requires passkey");
        check(!on.allowsPasskey(SITE, "payment"), "payments are never passkey actions");
        check(!parse(policy(false, true)).allowsPasskey(SITE, CODE), "global code switch also restricts approval");

        var sites = policy(true, true);
        sites.getJSONArray("targets").put(site(SITE, new JSONArray().put(choice(PASSWORD, "blocked", true)), new JSONArray()));
        check(!parse(sites).allowsPassword(SITE), "permanent site password block");
        check(parse(sites).allowsCode(SITE), "site block does not disable codes");
        check(parse(sites).allowsPassword("https://other.fixture.test"), "exact origin only");
        sites.getJSONArray("targets").getJSONObject(0).getJSONArray("permanent").put(choice("order", "blocked", true));
        check(!parse(sites).allowsPasskey(SITE, "order"), "site order Block remains effective");

        var session = policy(true, true);
        session.getJSONArray("targets").put(site(SITE, new JSONArray().put(choice(CODE, "passkey", false)),
            new JSONArray().put(choice(CODE, "blocked", true))));
        check(!parse(session).allowsCode(SITE), "session tightening");
        session.getJSONArray("targets").getJSONObject(0).put("permanent", new JSONArray().put(choice(CODE, "blocked", true)));
        session.getJSONArray("targets").getJSONObject(0).put("session", new JSONArray().put(choice(CODE, "passkey", false)));
        check(!parse(session).allowsCode(SITE), "session cannot override permanent block");

        var web = policy(true, true);
        web.getJSONArray("targets").put(site(SITE, new JSONArray().put(choice(PASSWORD, "passkey", true)), new JSONArray()));
        check(!parse(web).allowsPassword(SITE), "unsigned loosening cannot enable site fill");
        for (String origin : new String[]{"http://shop.fixture.test", "https://shop.fixture.test/path", "https://shop.fixture.test:443",
                "https://user@shop.fixture.test", "https://shop.fixture.test:65536", "https://shop.fixture.test."}) {
            check(!on.allowsCode(origin) && !on.allowsPassword(origin), "noncanonical origin");
        }
        rejected(policy(true, true).put("sessionId", UUID.randomUUID().toString()));
        rejected(policy(true, true).put("defaultsRevision", "c".repeat(64)));
        rejected(policy(true, true).put("revision", "bad"));
        rejected(policy(true, true).put("browserSafety", new JSONObject().put("smsCodes", "true").put("passwordFill", true)));
        rejected(policy(true, true).put("browserSafetyRules", new JSONArray().put(choice(CODE, "passkey", false))));
        rejected(policy(true, true).put("browserSafetyRules", new JSONArray().put(choice(CODE, "passkey", false)).put(choice(CODE, "passkey", false))));
        rejected(policy(true, true).put("browserSafetyRules", new JSONArray().put(choice(CODE, "passkey", true)).put(choice(PASSWORD, "passkey", false))));
        var missing = policy(true, true);
        missing.remove("browserSafety");
        rejected(missing);
        var mismatch = policy(false, true);
        mismatch.getJSONObject("browserSafety").put("smsCodes", true);
        rejected(mismatch);
        var duplicate = policy(true, true);
        duplicate.getJSONArray("targets").put(site(SITE, new JSONArray(), new JSONArray())).put(site(SITE, new JSONArray(), new JSONArray()));
        rejected(duplicate);
        var unknownDecision = policy(true, true);
        unknownDecision.getJSONArray("targets").put(site(SITE, new JSONArray().put(choice(CODE, "allow", false)), new JSONArray()));
        rejected(unknownDecision);
        var repeatedChoice = policy(true, true);
        repeatedChoice.getJSONArray("targets").put(site(SITE,
            new JSONArray().put(choice(CODE, "blocked", true)).put(choice(CODE, "passkey", false)), new JSONArray()));
        rejected(repeatedChoice);
        System.out.println("A19_BROWSER_SAFETY_PASS " + checks + " checks");
    }

    private static JSONObject policy(boolean code, boolean password) {
        return new JSONObject().put("revision", "a".repeat(64)).put("defaultsRevision", DEFAULTS)
            .put("sessionId", SESSION.toString()).put("targets", new JSONArray())
            .put("browserSafety", new JSONObject().put("smsCodes", code).put("passwordFill", password))
            .put("browserSafetyRules", new JSONArray().put(choice(CODE, code ? "passkey" : "blocked", !code))
                .put(choice(PASSWORD, password ? "passkey" : "blocked", !password)));
    }

    private static JSONObject choice(String action, String decision, boolean unsigned) {
        return new JSONObject().put("action", action).put("decision", decision).put("unsigned", unsigned);
    }
    private static JSONObject site(String origin, JSONArray permanent, JSONArray session) {
        return new JSONObject().put("kind", "site").put("target", origin).put("permanent", permanent).put("session", session);
    }
    private static BrowserSafetyPolicy parse(JSONObject value) { return BrowserSafetyPolicy.parse(value, SESSION, DEFAULTS); }
    private static void rejected(JSONObject value) {
        try { parse(value); throw new AssertionError("Accepted malformed/mismatched safety policy"); }
        catch (IllegalArgumentException expected) { checks++; }
    }
    private static void check(boolean result, String label) {
        if (!result) throw new AssertionError(label);
        checks++;
    }
}
