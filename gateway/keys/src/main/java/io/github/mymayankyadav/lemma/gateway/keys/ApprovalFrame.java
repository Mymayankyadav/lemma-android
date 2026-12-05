package io.github.mymayankyadav.lemma.gateway.keys;

import android.util.JsonReader;
import android.util.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** The exact canonical bytes from the B25 approval sheet, with the claims used by the native signer. */
public final class ApprovalFrame {
    private static final String TYPE = "org.lemma.browser.approval/v1";
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final int MAX_BYTES = 32 * 1024;
    private static final int MAX_DEPTH = 16;
    private static final Set<String> FIELDS = Set.of("accountId", "deviceId", "expiresAt", "issuedAt", "nonce",
        "sessionId", "summary", "type");
    private static final Set<String> SUMMARY_FIELDS = Set.of("action", "details", "origin", "target");

    private final byte[] bytes;
    private final UUID accountId;
    private final UUID deviceId;
    private final long issuedAt;
    private final long expiresAt;
    private final String actionLabel;
    private final String site;

    private ApprovalFrame(byte[] bytes, Map<?, ?> frame) {
        if (!frame.keySet().equals(FIELDS) || !TYPE.equals(frame.get("type"))
                || !(frame.get("summary") instanceof Map<?, ?> summary) || !summary.keySet().equals(SUMMARY_FIELDS)
                || !(summary.get("details") instanceof Map<?, ?> details) || details.isEmpty()) {
            throw new IllegalArgumentException("Invalid approval frame fields");
        }
        accountId = uuid(frame, "accountId");
        deviceId = uuid(frame, "deviceId");
        issuedAt = integer(frame, "issuedAt");
        expiresAt = integer(frame, "expiresAt");
        if (issuedAt < 0 || expiresAt - issuedAt != 60 || !string(frame, "nonce").matches("[0-9a-f]{32}")
                || !string(frame, "sessionId").matches("[a-zA-Z0-9_-]{1,128}")) {
            throw new IllegalArgumentException("Invalid approval lifetime, nonce or session");
        }
        String target = string(summary, "target");
        if (target.length() > 512 || target.codePoints().allMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("Invalid approval target");
        }
        actionLabel = switch (string(summary, "action")) {
            case "order" -> "place order";
            case "send" -> "send message";
            case "account.create" -> "create account";
            case "account.change" -> "change account";
            case "delete" -> "delete item";
            default -> throw new IllegalArgumentException("Invalid approval action");
        };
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
            var canonical = new StringBuilder();
            write(canonical, frame);
            if (!Arrays.equals(bytes, canonical.toString().getBytes(StandardCharsets.UTF_8))) {
                throw new IllegalArgumentException("Expected a canonical UTF-8 approval frame");
            }
            return new ApprovalFrame(bytes, frame);
        } catch (IOException | IllegalStateException e) {
            throw new IllegalArgumentException("Invalid approval frame JSON", e);
        }
    }

    public byte[] signingBytes() { return bytes.clone(); }
    public UUID accountId() { return accountId; }
    public UUID deviceId() { return deviceId; }

    boolean isCurrent(long epochSecond) { return issuedAt <= epochSecond && epochSecond < expiresAt; }

    long remainingMillis() { return Math.max(0, expiresAt * 1000 - System.currentTimeMillis()); }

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
        for (String label : host.split("\\.")) {
            if (label.isEmpty() || label.length() > 63 || label.startsWith("-") || label.endsWith("-")) {
                throw new IllegalArgumentException("Invalid approval hostname");
            }
        }
        return uri.getRawAuthority();
    }

    private static UUID uuid(Map<?, ?> object, String name) {
        String value = string(object, name);
        UUID id = UUID.fromString(value);
        if (!id.toString().equals(value)) throw new IllegalArgumentException("Invalid approval " + name);
        return id;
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
                    if (object.containsKey(name)) throw new IllegalArgumentException("Duplicate approval field");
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
            case NULL -> {
                json.nextNull();
                yield null;
            }
            default -> throw new IllegalArgumentException("Invalid approval value");
        };
    }

    // RFC 8785 for the frame's JSON subset. TreeMap orders property names by UTF-16 code units.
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
