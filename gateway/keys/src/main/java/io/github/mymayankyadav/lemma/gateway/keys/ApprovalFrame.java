package io.github.mymayankyadav.lemma.gateway.keys;

import android.util.JsonReader;
import android.util.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** The exact canonical bytes from the B25 approval sheet, with the claims used by the native signer. */
public final class ApprovalFrame {
    private static final String TYPE = "lemma.browser.step-approval";
    private static final long LIFETIME_MS = 60_000;
    private static final long CODE_LIFETIME_MS = 600_000;
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    // The largest B25 review can include three lists of 40 recipients and a 4,096-character body preview.
    private static final int MAX_BYTES = 256 * 1024;
    private static final int MAX_DEPTH = 16;
    private static final Set<String> FIELDS = Set.of("expiresAtMs", "issuedAtMs", "nonce", "summary", "summarySha256",
        "type", "version");
    private static final Set<String> SUMMARY_FIELDS = Set.of("action", "details", "element", "origin", "sessionId",
        "stepId", "tabId");

    private final byte[] bytes;
    private final long issuedAtMs;
    private final long validUntilMs;
    private final String actionLabel;
    private final String site;

    private ApprovalFrame(byte[] bytes, Map<?, ?> frame) throws GeneralSecurityException {
        if (!frame.keySet().equals(FIELDS) || !TYPE.equals(frame.get("type")) || integer(frame, "version") != 1
                || !(frame.get("summary") instanceof Map<?, ?> summary)
                || !(summary.get("details") instanceof Map<?, ?> details)) {
            throw new IllegalArgumentException("Invalid approval frame fields");
        }
        issuedAtMs = integer(frame, "issuedAtMs");
        long expiresAtMs = integer(frame, "expiresAtMs");
        if (issuedAtMs < 0 || expiresAtMs - issuedAtMs != LIFETIME_MS || !string(frame, "nonce").matches("[0-9a-f]{32}")) {
            throw new IllegalArgumentException("Invalid approval lifetime or nonce");
        }
        boolean committed = summary.containsKey("requestCommitment");
        requireSummary(summary, committed);
        if (!LocalKeyRegistration.sha256Hex(canonicalBytes(summary)).equals(frame.get("summarySha256"))) {
            throw new IllegalArgumentException("Approval summary digest does not match");
        }
        String action = string(summary, "action");
        actionLabel = switch (action) {
            case "order" -> "place order";
            case "send" -> "send message";
            case "account.create" -> "create account";
            case "account.change" -> "change account";
            case "delete" -> "delete item";
            case "secret.fill.code" -> "fill code";
            case "secret.fill.password" -> "fill saved password";
            default -> throw new IllegalArgumentException("Invalid approval action");
        };
        requireDetails(action, details, committed);
        validUntilMs = action.equals("secret.fill.code")
            ? Math.min(expiresAtMs, integer(details, "receivedAtMs") + CODE_LIFETIME_MS) : expiresAtMs;
        site = originAuthority(string(summary, "origin"));
        this.bytes = bytes;
    }

    public static ApprovalFrame parse(byte[] canonicalUtf8) {
        if (canonicalUtf8 == null || canonicalUtf8.length == 0 || canonicalUtf8.length > MAX_BYTES) {
            throw new IllegalArgumentException("Invalid approval frame length");
        }
        byte[] bytes = canonicalUtf8.clone();
        try (var json = new JsonReader(new StringReader(new String(bytes, StandardCharsets.UTF_8)))) {
            Object value = read(json, 0);
            if (!(value instanceof Map<?, ?> frame) || json.peek() != JsonToken.END_DOCUMENT) {
                throw new IllegalArgumentException("Expected one approval frame object");
            }
            if (!Arrays.equals(bytes, canonicalBytes(frame))) {
                throw new IllegalArgumentException("Expected a canonical UTF-8 approval frame");
            }
            return new ApprovalFrame(bytes, frame);
        } catch (IOException | GeneralSecurityException | IllegalStateException e) {
            throw new IllegalArgumentException("Invalid approval frame JSON", e);
        }
    }

    public byte[] signingBytes() { return bytes.clone(); }

    boolean isCurrent(long nowMs) { return issuedAtMs <= nowMs && nowMs < validUntilMs; }

    long remainingMillis() { return Math.max(0, validUntilMs - System.currentTimeMillis()); }

    String promptTitle() {
        String title = "Approve: " + actionLabel + " on " + site;
        return title.length() <= 64 ? title : "Approve: " + actionLabel;
    }

    String promptSite() { return site; }

    private static String originAuthority(String value) {
        var uri = URI.create(value);
        String host = uri.getHost();
        int port = uri.getPort();
        if (host == null || !host.matches("[a-z0-9][a-z0-9.\\-]{0,252}") || host.endsWith(".")
                || port == 0 || port == 443 || port > 65535
                || !value.equals("https://" + host + (port == -1 ? "" : ":" + port))) {
            throw new IllegalArgumentException("Expected a canonical HTTPS approval origin");
        }
        var labels = host.split("\\.");
        for (String label : labels) {
            if (label.isEmpty() || label.length() > 63 || label.startsWith("-") || label.endsWith("-")) {
                throw new IllegalArgumentException("Invalid approval hostname");
            }
        }
        char lastLabelStart = labels[labels.length - 1].charAt(0);
        if (labels.length < 2 || lastLabelStart < 'a' || lastLabelStart > 'z') {
            throw new IllegalArgumentException("Expected a canonical approval DNS name");
        }
        return uri.getRawAuthority();
    }

    private static void requireSummary(Map<?, ?> summary, boolean committed) {
        if (!summary.keySet().containsAll(SUMMARY_FIELDS) || summary.size() != SUMMARY_FIELDS.size() + (committed ? 1 : 0)
                || (committed && !string(summary, "requestCommitment").matches("[0-9a-f]{64}"))
                || !(summary.get("element") instanceof Map<?, ?> element) || !element.keySet().equals(Set.of("ref", "snapshotId"))
                || !string(element, "ref").matches("e[1-9][0-9]{0,10}")
                || !string(element, "snapshotId").matches("[0-9-]{5,40}:[1-9][0-9]{0,10}")) {
            throw new IllegalArgumentException("Invalid approval summary or element reference");
        }
        for (String identifier : List.of("sessionId", "stepId", "tabId")) {
            if (!string(summary, identifier).matches("[a-zA-Z0-9_-]{1,64}")) {
                throw new IllegalArgumentException("Invalid approval identifier: " + identifier);
            }
        }
    }

    private void requireDetails(String action, Map<?, ?> details, boolean committed) {
        boolean valid = switch (action) {
            case "order" -> details.keySet().equals(Set.of("deliveryLabel", "items", "paymentLabel", "total"))
                && reviewList(details.get("items"), false) && text(details, "deliveryLabel", "paymentLabel", "total");
            case "send" -> details.keySet().equals(Set.of("bcc", "bodySha256", "cc", "firstLines", "subject", "to"))
                && reviewList(details.get("bcc"), true) && reviewList(details.get("cc"), true)
                && reviewList(details.get("to"), true) && text(details, "firstLines", "subject")
                && string(details, "bodySha256").matches("[0-9a-f]{64}")
                && List.of("to", "cc", "bcc").stream().anyMatch(field -> !((List<?>) details.get(field)).isEmpty());
            case "account.create" -> details.keySet().equals(Set.of("account")) && text(details, "account");
            case "account.change" -> {
                if (Boolean.TRUE.equals(details.get("masked"))) {
                    yield committed && details.keySet().equals(Set.of("masked", "setting")) && text(details, "setting");
                }
                yield Boolean.FALSE.equals(details.get("masked")) && details.keySet().equals(Set.of("masked", "setting", "value"))
                    && text(details, "setting", "value");
            }
            case "delete" -> details.keySet().equals(Set.of("objects")) && reviewList(details.get("objects"), false);
            case "secret.fill.code" -> details.keySet().equals(Set.of("receivedAtMs", "sender")) && text(details, "sender")
                && integer(details, "receivedAtMs") >= 0
                && integer(details, "receivedAtMs") <= Math.min(issuedAtMs, MAX_SAFE_INTEGER - CODE_LIFETIME_MS);
            case "secret.fill.password" -> details.isEmpty();
            default -> false;
        };
        if (!valid) throw new IllegalArgumentException("Invalid approval details for " + action);
    }

    private static boolean reviewList(Object value, boolean mayBeEmpty) {
        return value instanceof List<?> list && (mayBeEmpty || !list.isEmpty()) && list.size() <= 40
            && list.stream().allMatch(String.class::isInstance);
    }

    private static boolean text(Map<?, ?> object, String... names) {
        for (String name : names) {
            if (!(object.get(name) instanceof String)) return false;
        }
        return true;
    }

    private static String string(Map<?, ?> object, String name) {
        if (object.get(name) instanceof String value) return value;
        throw new IllegalArgumentException("Expected an approval string: " + name);
    }

    private static long integer(Map<?, ?> object, String name) {
        if (object.get(name) instanceof Long value) return value;
        throw new IllegalArgumentException("Expected an approval integer: " + name);
    }

    private static Object read(JsonReader json, int depth) throws IOException {
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("Approval frame nesting exceeds limit");
        return switch (json.peek()) {
            case BEGIN_OBJECT -> {
                var object = new TreeMap<String, Object>();
                json.beginObject();
                while (json.hasNext()) {
                    String name = json.nextName();
                    if (object.containsKey(name) || !name.matches("[a-zA-Z0-9]+")) {
                        throw new IllegalArgumentException("Invalid or duplicate approval field");
                    }
                    object.put(name, read(json, depth + 1));
                }
                json.endObject();
                yield object;
            }
            case BEGIN_ARRAY -> {
                var array = new ArrayList<>();
                json.beginArray();
                while (json.hasNext()) array.add(read(json, depth + 1));
                json.endArray();
                yield array;
            }
            case STRING -> json.nextString();
            case NUMBER -> {
                long number = Long.parseLong(json.nextString());
                if (number < -MAX_SAFE_INTEGER || number > MAX_SAFE_INTEGER) {
                    throw new IllegalArgumentException("Approval integer exceeds safe range");
                }
                yield number;
            }
            case BOOLEAN -> json.nextBoolean();
            default -> throw new IllegalArgumentException("Invalid approval value");
        };
    }

    private static byte[] canonicalBytes(Map<?, ?> object) {
        var encoded = new StringBuilder();
        write(encoded, object);
        return encoded.toString().getBytes(StandardCharsets.UTF_8);
    }

    // B25 orders its ASCII field names and keeps arrays in their original order.
    private static void write(StringBuilder out, Object value) {
        if (value instanceof Map<?, ?> object) {
            out.append('{');
            String separator = "";
            for (var field : object.entrySet()) {
                out.append(separator);
                quote(out, (String) field.getKey());
                out.append(':');
                write(out, field.getValue());
                separator = ",";
            }
            out.append('}');
        } else if (value instanceof List<?> array) {
            out.append('[');
            String separator = "";
            for (Object item : array) {
                out.append(separator);
                write(out, item);
                separator = ",";
            }
            out.append(']');
        } else if (value instanceof String string) {
            quote(out, string);
        } else {
            out.append(value);
        }
    }

    private static void quote(StringBuilder out, String value) {
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
            throw new IllegalArgumentException("Invalid approval string Unicode");
        }
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\t' -> out.append("\\t");
                case '\n' -> out.append("\\n");
                case '\f' -> out.append("\\f");
                case '\r' -> out.append("\\r");
                default -> {
                    if (c < 0x20) out.append("\\u00").append(Character.forDigit(c / 16, 16))
                        .append(Character.forDigit(c % 16, 16));
                    else out.append(c);
                }
            }
        }
        out.append('"');
    }
}
