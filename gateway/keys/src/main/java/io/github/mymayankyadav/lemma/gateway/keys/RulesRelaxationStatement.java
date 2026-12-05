package io.github.mymayankyadav.lemma.gateway.keys;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.regex.Pattern;

/** Claims for one B11 class relaxation. All fields use the browser's canonical wire format. */
public record RulesRelaxationStatement(String keyId, String ownerId, String phoneId, String sessionId,
        String policyRevision, String defaultsRevision, String origin, Action action, Preset preset,
        Decision from, Decision to, long issuedAtEpochSecond, long expiresAtEpochSecond) {
    private static final String DOMAIN = "org.lemma.browser.rules/class-relaxation/v1";
    private static final long MAX_LIFETIME_SECONDS = 300;
    private static final Pattern RULE_ID = Pattern.compile("[a-z0-9_-]{1,64}");
    private static final Pattern REVISION = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern ORIGIN = Pattern.compile("https://[a-z0-9][a-z0-9.\\-]{0,252}(?::[1-9][0-9]{0,4})?");

    /** B11 only accepts relaxation statements for actions outside its permanent blocks. */
    public enum Action {
        NAVIGATE("navigate"), READ("read"), DOWNLOAD("download"), FIELD_EDIT("field.edit"),
        FORM_SUBMIT("form.submit"), UPLOAD("upload"), SIGN_IN("account.sign_in");

        private final String wireName;

        Action(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }
    }

    public enum Preset {
        STANDARD("standard"), READ_ONLY("read-only");

        private final String wireName;

        Preset(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }
    }

    public enum Decision {
        BLOCKED("blocked"), ASK_EVERY_TIME("ask-every-time"), SESSION_ONLY("session-only"), ALLOW("allow");

        private final String wireName;

        Decision(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }
    }

    public RulesRelaxationStatement {
        requireMatch(RULE_ID, keyId, "keyId");
        requireMatch(RULE_ID, ownerId, "ownerId");
        requireMatch(RULE_ID, phoneId, "phoneId");
        requireMatch(RULE_ID, sessionId, "sessionId");
        requireMatch(REVISION, policyRevision, "policyRevision");
        requireMatch(REVISION, defaultsRevision, "defaultsRevision");
        requireOrigin(origin);
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(preset, "preset");
        if (Objects.requireNonNull(to, "to").ordinal() <= Objects.requireNonNull(from, "from").ordinal()) {
            throw new IllegalArgumentException("A rules relaxation must raise the class decision");
        }
        if (issuedAtEpochSecond < 0 || expiresAtEpochSecond <= issuedAtEpochSecond
                || expiresAtEpochSecond - issuedAtEpochSecond > MAX_LIFETIME_SECONDS) {
            throw new IllegalArgumentException("A rules relaxation must have a positive lifetime of at most 300 seconds");
        }
    }

    /** Exact SHA256withECDSA input used by B11 PhoneAuthority, including the final LF. */
    public byte[] signingBytes() {
        String lines = String.join("\n", DOMAIN, keyId, ownerId, phoneId, sessionId, policyRevision, defaultsRevision,
            origin, action.wireName, preset.wireName, from.wireName, to.wireName, Long.toString(issuedAtEpochSecond),
            Long.toString(expiresAtEpochSecond), "");
        return lines.getBytes(StandardCharsets.US_ASCII);
    }

    boolean isCurrent(long epochSecond) {
        return issuedAtEpochSecond <= epochSecond && epochSecond < expiresAtEpochSecond;
    }

    private static void requireOrigin(String origin) {
        requireMatch(ORIGIN, origin, "origin");
        var uri = URI.create(origin);
        var host = uri.getHost();
        if (host == null || uri.getPort() == 443 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("Expected a canonical B11 HTTPS origin");
        }
        var labels = host.split("\\.", -1);
        char lastLabelStart = labels[labels.length - 1].isEmpty() ? 0 : labels[labels.length - 1].charAt(0);
        if (labels.length < 2 || lastLabelStart < 'a' || lastLabelStart > 'z') {
            throw new IllegalArgumentException("Expected a canonical B11 DNS host");
        }
        for (String label : labels) {
            if (label.isEmpty() || label.length() > 63 || label.startsWith("-") || label.endsWith("-")) {
                throw new IllegalArgumentException("Expected a canonical B11 DNS label");
            }
        }
    }

    private static void requireMatch(Pattern pattern, String value, String name) {
        if (value == null || !pattern.matcher(value).matches()) throw new IllegalArgumentException("Invalid " + name);
    }
}
