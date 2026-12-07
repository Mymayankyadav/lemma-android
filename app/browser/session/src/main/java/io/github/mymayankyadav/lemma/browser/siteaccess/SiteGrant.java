package io.github.mymayankyadav.lemma.browser.siteaccess;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** B27's canonical claims for one exact HTTPS origin. */
public record SiteGrant(String grantId, String ownerId, String phoneId, String origin, String group,
        String duration, String sessionId, long issuedAtEpochSecond, long expiresAtEpochSecond,
        String defaultsRevision) {
    public static final String REFERENCE = "reference";
    public static final String GENERAL = "general";
    public static final String SESSION = "session";
    public static final String UNTIL_REVOKED = "until-revoked";
    public static final long MAX_SESSION_LIFETIME_SECONDS = 86_400;
    public static final long UNTIL_REVOKED_EXPIRES_AT_EPOCH_SECOND = 253_402_300_799L;
    private static final String DOMAIN = "org.lemma.browser.rules/site-grant/v1";
    private static final String APPROVAL_DOMAIN = "org.lemma.browser.rules/site-grant-approval/v1";
    private static final Pattern ID = Pattern.compile("[a-z0-9_-]{1,64}");
    private static final Pattern REVISION = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern HTTPS = Pattern.compile("https://[a-z0-9][a-z0-9.\\-]{0,252}(?::[1-9][0-9]{0,4})?");

    public SiteGrant {
        if (!validId(grantId) || !validId(ownerId) || !validId(phoneId) || !isCanonicalOrigin(origin)
                || !validRevision(defaultsRevision) || !(REFERENCE.equals(group) || GENERAL.equals(group))
                || issuedAtEpochSecond < 0 || expiresAtEpochSecond <= issuedAtEpochSecond) {
            throw new IllegalArgumentException("Invalid site grant claims");
        }
        boolean validDuration = SESSION.equals(duration)
                ? validId(sessionId) && expiresAtEpochSecond - issuedAtEpochSecond <= MAX_SESSION_LIFETIME_SECONDS
                : UNTIL_REVOKED.equals(duration) && sessionId == null
                        && expiresAtEpochSecond == UNTIL_REVOKED_EXPIRES_AT_EPOCH_SECOND;
        if (!validDuration) throw new IllegalArgumentException("Invalid site grant lifetime");
    }

    /** Exact A5 rules-key input, including the final LF. */
    public byte[] signingBytes() {
        return lines(DOMAIN, grantId, ownerId, phoneId, origin, group, duration, sessionId == null ? "" : sessionId,
                Long.toString(issuedAtEpochSecond), Long.toString(expiresAtEpochSecond), defaultsRevision);
    }

    /** Exact A18 approval-key input for the same immutable claims. */
    public byte[] approvalSigningBytes(String approvalKeyId) {
        if (!validId(approvalKeyId)) throw new IllegalArgumentException("Invalid approval key ID");
        byte[] prefix = lines(APPROVAL_DOMAIN, approvalKeyId);
        byte[] claims = signingBytes();
        byte[] input = java.util.Arrays.copyOf(prefix, prefix.length + claims.length);
        System.arraycopy(claims, 0, input, prefix.length, claims.length);
        return input;
    }

    public boolean isCurrent(long epochSecond) {
        return issuedAtEpochSecond <= epochSecond && epochSecond < expiresAtEpochSecond;
    }

    public static boolean validId(String value) {
        return value != null && ID.matcher(value).matches();
    }

    static boolean validRevision(String value) {
        return value != null && REVISION.matcher(value).matches();
    }

    public static boolean isCanonicalOrigin(String value) {
        if (value == null || !HTTPS.matcher(value).matches()) return false;
        URI uri = URI.create(value);
        String host = uri.getHost();
        if (host == null || uri.getPort() == 443 || uri.getPort() > 65535) return false;
        String[] labels = host.split("\\.", -1);
        for (String label : labels) {
            if (label.isEmpty() || label.length() > 63 || label.startsWith("-") || label.endsWith("-")) return false;
        }
        char lastLabel = labels[labels.length - 1].charAt(0);
        return labels.length >= 2 && lastLabel >= 'a' && lastLabel <= 'z';
    }

    private static byte[] lines(String... fields) {
        return (String.join("\n", fields) + "\n").getBytes(StandardCharsets.US_ASCII);
    }
}
