package io.github.mymayankyadav.lemma.gateway;

import static io.github.mymayankyadav.lemma.gateway.WireValues.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** The phone only sends Life requests to Core with a signed-in, first-party app session. */
public final class CoreAccess {
    public static final URI ORIGIN = URI.create("https://yemqnhnztlbyxmjxidis.supabase.co");
    private static final int MAX_REPLY = 256 * 1024;

    public record AppSession(String url, String key, String token, String owner, long expiresAtMillis) {}

    public static final class Credentials {
        private final AppSession session;
        private final UUID owner;
        private final UUID sessionId;
        private final long expiresAtMillis;

        private Credentials(AppSession session, UUID owner, UUID sessionId, long expiresAtMillis) {
            this.expiresAtMillis = expiresAtMillis;
            this.session = session;
            this.owner = owner;
            this.sessionId = sessionId;
        }

        long expiresAtMillis() { return expiresAtMillis; }
        public UUID owner() { return owner; }
        public UUID sessionId() { return sessionId; }
        public String key() { return session.key(); }
        public String token() { return session.token(); }
    }

    private final Supplier<AppSession> sessions;
    private final Clock clock;
    private final Connections connections;

    @FunctionalInterface
    interface Connections {
        HttpsURLConnection open(URI uri) throws IOException;
    }

    public CoreAccess(Supplier<AppSession> sessions, Clock clock) {
        this(sessions, clock, uri -> (HttpsURLConnection) uri.toURL().openConnection());
    }

    CoreAccess(Supplier<AppSession> sessions, Clock clock, Connections connections) {
        this.sessions = Objects.requireNonNull(sessions);
        this.clock = Objects.requireNonNull(clock);
        this.connections = Objects.requireNonNull(connections);
    }

    /** Core verifies the token signature. Locally reject wrong issuer, owner and OAuth client tokens. */
    public Credentials current() {
        try {
            AppSession session = sessions.get();
            Instant now = clock.instant();
            if (session == null || !Instant.ofEpochMilli(session.expiresAtMillis()).isAfter(now)
                    || !(ORIGIN.toString().equals(session.url()) || ORIGIN.resolve("/").toString().equals(session.url()))
                    || session.key() == null || !session.key().matches("[a-zA-Z0-9_.-]{8,2048}")
                    || session.token() == null || session.token().length() > 32 * 1024
                    || !session.token().matches("[a-zA-Z0-9_-]+\\.[a-zA-Z0-9_-]+\\.[a-zA-Z0-9_-]+")) return null;
            String[] parts = session.token().split("\\.", -1);
            JSONObject claims = new JSONObject(new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
            UUID owner = uuid(claims, "sub");
            if (!owner.toString().equals(session.owner())
                    || !ORIGIN.resolve("/auth/v1").toString().equals(text(claims, "iss"))
                    || !"authenticated".equals(text(claims, "aud")) || !"authenticated".equals(text(claims, "role"))
                    || bool(claims, "is_anonymous") || claims.has("client_id")
                    || integer(claims, "exp") <= now.getEpochSecond()) return null;
            long expiresAt = Math.min(session.expiresAtMillis(), Instant.ofEpochSecond(integer(claims, "exp")).toEpochMilli());
            return new Credentials(session, owner, uuid(claims, "session_id"), expiresAt);
        } catch (JSONException | RuntimeException unavailable) {
            return null;
        }
    }

    public Credentials current(UUID owner, UUID sessionId) {
        Credentials credentials = current();
        return credentials != null && owner.equals(credentials.owner()) && sessionId.equals(credentials.sessionId())
                ? credentials : null;
    }

    JSONObject object(Credentials binding, String path, JSONObject data) throws IOException {
        var body = request(binding, path, data);
        try {
            return "null".equals(body) ? null : new JSONObject(body);
        } catch (JSONException malformed) {
            throw new IOException("Invalid Core response", malformed);
        }
    }

    JSONArray array(Credentials binding, String path) throws IOException {
        try {
            return new JSONArray(request(binding, path, null));
        } catch (JSONException malformed) {
            throw new IOException("Invalid Core rows", malformed);
        }
    }

    JSONArray writeRows(Credentials binding, String path, String method, JSONObject data) throws IOException {
        try {
            return new JSONArray(request(binding, path, method, data, true).body());
        } catch (JSONException malformed) {
            throw new IOException("Invalid Core rows", malformed);
        }
    }

    String request(Credentials binding, String path, JSONObject data) throws IOException {
        return request(binding, path, data == null ? "GET" : "POST", data, false).body();
    }

    int postStatus(Credentials binding, String path, JSONObject data) throws IOException {
        return request(binding, path, "POST", data, false).status();
    }

    private record Response(int status, String body) {}

    private Response request(Credentials binding, String path, String method, JSONObject data, boolean rows)
            throws IOException {
        Credentials credentials = current(binding.owner(), binding.sessionId());
        if (credentials == null || Thread.currentThread().isInterrupted()) {
            throw new IOException("The app session has changed");
        }
        URI uri = ORIGIN.resolve(path);
        if (!ORIGIN.getAuthority().equals(uri.getAuthority()) || !"https".equals(uri.getScheme())) {
            throw new IOException("Invalid Core endpoint");
        }
        HttpsURLConnection connection = connections.open(uri);
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(3500);
            connection.setReadTimeout(3500);
            connection.setRequestProperty("Authorization", "Bearer " + credentials.token());
            connection.setRequestProperty("apikey", credentials.key());
            connection.setRequestProperty("Accept", "application/json");
            if (data != null) {
                byte[] bytes = data.toString().getBytes(StandardCharsets.UTF_8);
                connection.setRequestMethod(method);
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                if (rows) connection.setRequestProperty("Prefer", "return=representation");
                connection.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(bytes);
                }
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw new Unavailable(status);
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (count > MAX_REPLY - body.size()) throw new IOException("Core response too large");
                    body.write(buffer, 0, count);
                }
                if (current(binding.owner(), binding.sessionId()) == null) {
                    throw new IOException("The app session has changed");
                }
                return new Response(status, new String(body.toByteArray(), StandardCharsets.UTF_8));
            }
        } finally {
            connection.disconnect();
        }
    }

    public static final class Unavailable extends IOException {
        public final int status;

        Unavailable(int status) {
            super("Core request failed (" + status + ")");
            this.status = status;
        }
    }
}
