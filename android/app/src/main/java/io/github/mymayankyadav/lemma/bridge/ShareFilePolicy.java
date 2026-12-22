package io.github.mymayankyadav.lemma.bridge;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;

/** Rules shared by the system picker and Android shares. Provider metadata is only a hint. */
public final class ShareFilePolicy {
    private ShareFilePolicy() {}

    public static final int LIMIT = 5;
    public static final long MAX_BYTES = 50L * 1024 * 1024;
    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final String XLS = "application/vnd.ms-excel";
    private static final String TEX = "application/x-tex";
    private static final String TSV = "text/tab-separated-values";

    public static boolean contentSource(String value, String ownAuthority) {
        try {
            URI uri = URI.create(value);
            String authority = uri.getRawAuthority();
            // A user-id prefix denotes a different Android profile. Never resolve one implicitly.
            return "content".equals(uri.getScheme()) && authority != null
                && authority.matches("[a-zA-Z0-9_][a-zA-Z0-9_.-]*") && !authority.equalsIgnoreCase(ownAuthority)
                && uri.getPath() != null && uri.getPath().length() > 1 && uri.getFragment() == null;
        } catch (IllegalArgumentException | NullPointerException invalid) {
            return false;
        }
    }

    /** Android repeats EXTRA_STREAM in ClipData. One address is one file, also when Lemma cannot read it. */
    public static List<String> selection(List<String> addresses, Predicate<String> readable) {
        List<String> files = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String address : addresses) {
            if (address != null && !seen.add(address)) continue;
            // The rest are only counted, so the provider is not asked about them.
            files.add(files.size() < LIMIT && address != null && readable.test(address) ? address : "denied");
        }
        return files;
    }

    /** A named, unsupported MIME cannot be overridden by a misleading file extension. */
    public static String type(String name, String mime) {
        String n = name.toLowerCase(Locale.ROOT);
        String suffix = n.substring(n.lastIndexOf('.') + 1);
        String inferred = n.lastIndexOf('.') < 0 ? "" : switch (suffix) {
            case "md", "markdown" -> "text/markdown";
            case "tex", "latex", "ltx" -> TEX;
            case "pdf" -> "application/pdf";
            case "jpg", "jpeg" -> "image/jpeg";
            case "png" -> "image/png";
            case "webp" -> "image/webp";
            case "csv" -> "text/csv";
            case "tsv" -> TSV;
            case "xls" -> XLS;
            case "xlsx" -> XLSX;
            default -> "";
        };
        String m = mime == null ? "" : mime.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        String declared = switch (m) {
            case "text/x-tex", TEX -> TEX;
            case "text/x-markdown", "text/markdown" -> "text/markdown";
            case "application/csv", "text/comma-separated-values", "text/csv" -> "text/csv";
            case "application/pdf", "image/jpeg", "image/png", "image/webp", TSV, XLS, XLSX -> m;
            case "", "*/*", "application/octet-stream" -> inferred;
            case "text/plain", "text/*" -> inferred.startsWith("text/") || TEX.equals(inferred) ? inferred : "";
            case "image/*" -> inferred.startsWith("image/") ? inferred : "";
            default -> "";
        };
        return inferred.isEmpty() || inferred.equals(declared) ? declared : "";
    }

    private static boolean matches(String type, byte[] prefix, int length) {
        String bytes = new String(prefix, 0, length, StandardCharsets.ISO_8859_1);
        return switch (type) {
            case "application/pdf" -> bytes.startsWith("%PDF-");
            case "image/jpeg" -> bytes.startsWith("\377\330\377");
            case "image/png" -> bytes.startsWith("\211PNG\r\n\032\n");
            case "image/webp" -> bytes.startsWith("RIFF") && bytes.startsWith("WEBP", 8);
            case XLSX -> bytes.startsWith("PK\003\004");
            case XLS -> bytes.startsWith("\320\317\021\340\241\261\032\341");
            case TEX, TSV, "text/csv", "text/markdown" -> {
                String text = new String(prefix, 0, length, StandardCharsets.UTF_8)
                    .replace("\ufeff", "").trim().toLowerCase(Locale.ROOT);
                yield bytes.indexOf(0) < 0 && !text.startsWith("<svg") && !text.startsWith("<!doctype html")
                    && !text.startsWith("<html") && !text.startsWith("<script") && !bytes.startsWith("%PDF-");
            }
            default -> false;
        };
    }

    /** Only a destination opens a file. A false size hint, including a short read, fails the whole stream. */
    public static InputStream open(InputStream raw, String type, long expected) throws IOException {
        if (raw == null) throw new IOException("Unavailable");
        BufferedInputStream stream = new BufferedInputStream(raw);
        try {
            if (expected == 0 || expected < -1 || expected > MAX_BYTES) throw new IOException("Invalid size");
            byte[] prefix = new byte[512];
            stream.mark(prefix.length);
            int length = 0;
            while (length < prefix.length) {
                int count = stream.read(prefix, length, prefix.length - length);
                if (count < 0) break;
                if (count == 0) throw new IOException("Unreadable stream");
                length += count;
            }
            if (expected >= 0 && (length > expected || length < prefix.length && length < expected)) {
                throw new IOException("Inconsistent size");
            }
            if (length == 0 || !matches(type, prefix, length)) throw new IOException("Unsupported content");
            stream.reset();
            return new InputStream() {
                long remaining = expected < 0 ? MAX_BYTES : expected;
                private final byte[] one = new byte[1];

                @Override public int read() throws IOException {
                    return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
                }

                @Override public int read(byte[] data, int offset, int size) throws IOException {
                    if (size == 0) return 0;
                    if (remaining == 0) return -1;
                    int n = stream.read(data, offset, (int) Math.min(size, remaining));
                    if (n < 0 && expected < 0) return -1;
                    if (n <= 0) throw new IOException("Incomplete stream");
                    remaining -= n;
                    if (remaining == 0 && stream.read() != -1) throw new IOException("Stream exceeded limit");
                    return n;
                }

                @Override public void close() throws IOException { stream.close(); }
            };
        } catch (IOException | RuntimeException failure) {
            stream.close();
            throw failure;
        }
    }
}
