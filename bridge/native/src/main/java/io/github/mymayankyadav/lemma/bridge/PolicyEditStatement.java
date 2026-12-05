package io.github.mymayankyadav.lemma.bridge;

import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Action;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Canonical A5 rules-key input for authorizing one loosening edit. */
public record PolicyEditStatement(String keyId, String ownerId, String phoneId, String policyRevision,
        String defaultsRevision, TargetKind targetKind, String target, Action action, Scope scope,
        Decision from, Decision to, long issuedAtEpochSecond, long expiresAtEpochSecond) {
    private static final String DOMAIN = "org.lemma.browser.rules/policy-edit/v1";
    private static final long MAX_LIFETIME_SECONDS = 300;
    private static final Pattern ID = Pattern.compile("[a-z0-9_-]{1,64}");
    private static final Pattern REVISION = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern ORIGIN = Pattern.compile("https://[a-z0-9][a-z0-9.-]{0,252}(?::[1-9][0-9]{0,4})?");

    public enum TargetKind {
        SITE("site"), GROUP("group");

        private final String wireName;

        TargetKind(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }
    }

    public enum Scope {
        PERMANENT("permanent"), SESSION("session");

        private final String wireName;

        Scope(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }
    }

    public PolicyEditStatement {
        requireMatch(ID, keyId, "key ID");
        requireMatch(ID, ownerId, "owner ID");
        requireMatch(ID, phoneId, "phone ID");
        requireMatch(REVISION, policyRevision, "prior policy revision");
        requireMatch(REVISION, defaultsRevision, "defaults revision");
        if (Objects.requireNonNull(targetKind, "targetKind") == TargetKind.SITE) {
            requireOrigin(target);
        } else {
            requireMatch(ID, target, "group ID");
        }
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(scope, "scope");
        if (Objects.requireNonNull(to, "to").ordinal() <= Objects.requireNonNull(from, "from").ordinal()) {
            throw new IllegalArgumentException("Policy edit proof requires a looser decision");
        }
        if (issuedAtEpochSecond < 0 || expiresAtEpochSecond <= issuedAtEpochSecond
                || expiresAtEpochSecond - issuedAtEpochSecond > MAX_LIFETIME_SECONDS) {
            throw new IllegalArgumentException("Policy edit proof requires a positive lifetime of at most 300 seconds");
        }
    }

    public byte[] signingBytes() {
        String lines = String.join("\n", DOMAIN, keyId, ownerId, phoneId, policyRevision, defaultsRevision,
            targetKind.wireName(), target, action.wireName(), scope.wireName(), from.wireName(), to.wireName(),
            Long.toString(issuedAtEpochSecond), Long.toString(expiresAtEpochSecond), "");
        return lines.getBytes(StandardCharsets.US_ASCII);
    }

    public boolean isCurrent(long epochSecond) {
        return issuedAtEpochSecond <= epochSecond && epochSecond < expiresAtEpochSecond;
    }

    static boolean isRevision(String revision) {
        return revision != null && REVISION.matcher(revision).matches();
    }

    static boolean isRuleId(String id) {
        return id != null && ID.matcher(id).matches();
    }

    /** Parses only the exact line encoding used as signature input. */
    public static PolicyEditStatement parse(byte[] bytes) {
        if (bytes == null || bytes.length > 1024) throw new IllegalArgumentException("Invalid policy edit encoding");
        String[] lines = new String(bytes, StandardCharsets.US_ASCII).split("\n", -1);
        if (lines.length != 15 || !DOMAIN.equals(lines[0]) || !lines[14].isEmpty()) {
            throw new IllegalArgumentException("Invalid policy edit framing");
        }
        PolicyEditStatement statement = new PolicyEditStatement(lines[1], lines[2], lines[3], lines[4], lines[5],
            wireValue(TargetKind.values(), TargetKind::wireName, lines[6]), lines[7],
            wireValue(Action.values(), Action::wireName, lines[8]),
            wireValue(Scope.values(), Scope::wireName, lines[9]),
            wireValue(Decision.values(), Decision::wireName, lines[10]),
            wireValue(Decision.values(), Decision::wireName, lines[11]),
            Long.parseLong(lines[12]), Long.parseLong(lines[13]));
        if (!Arrays.equals(statement.signingBytes(), bytes)) {
            throw new IllegalArgumentException("Noncanonical policy edit encoding");
        }
        return statement;
    }

    private static <T> T wireValue(T[] values, Function<T, String> wireName, String line) {
        for (T value : values) {
            if (wireName.apply(value).equals(line)) return value;
        }
        throw new IllegalArgumentException("Unknown policy edit enumeration");
    }

    // A5 and B11 use lowercase HTTPS DNS origins with an optional non-default port.
    private static void requireOrigin(String origin) {
        requireMatch(ORIGIN, origin, "origin");
        URI uri = URI.create(origin);
        String host = uri.getHost();
        if (host == null || uri.getPort() == 443 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("Expected a canonical B11 HTTPS origin");
        }
        String[] labels = host.split("\\.", -1);
        String lastLabel = labels[labels.length - 1];
        if (labels.length < 2 || lastLabel.isEmpty() || lastLabel.charAt(0) < 'a' || lastLabel.charAt(0) > 'z') {
            throw new IllegalArgumentException("Expected a canonical B11 DNS host");
        }
        for (String label : labels) {
            if (label.isEmpty() || label.length() > 63 || label.startsWith("-") || label.endsWith("-")) {
                throw new IllegalArgumentException("Expected a canonical B11 DNS label");
            }
        }
    }

    private static void requireMatch(Pattern pattern, String value, String field) {
        if (value == null || !pattern.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid " + field);
        }
    }
}
