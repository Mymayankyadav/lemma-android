package io.github.mymayankyadav.lemma.lifedata;

import android.content.Context;
import androidx.annotation.RequiresApi;
import io.github.mymayankyadav.lemma.SessionStore;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONException;
import org.json.JSONObject;

/** First-party, account-bound transport for the Canary phone-data writers. */
@RequiresApi(26)
public final class LifeDataSessionClient {
    private static final URI CORE_ORIGIN = URI.create("https://yemqnhnztlbyxmjxidis.supabase.co");
    private static final URI CORE_ROOT = CORE_ORIGIN.resolve("/");
    private static final String CORE_ISSUER = CORE_ORIGIN.resolve("/auth/v1").toString();
    private static final int MAX_RESPONSE = 64 * 1024;

    public record Reply(int status, String body) {}

    @FunctionalInterface
    public interface Transport {
        Reply post(URI endpoint, String publishableKey, String accessToken, byte[] body) throws IOException;
    }

    private final Supplier<SessionStore.Session> sessions;
    private final LongSupplier clockMillis;
    private final Transport transport;

    public LifeDataSessionClient(Context context) {
        this(() -> SessionStore.load(context.getApplicationContext()), System::currentTimeMillis,
            LifeDataSessionClient::post);
    }

    /** The same session and HTTP boundaries are exercised by the host contract tests. */
    public LifeDataSessionClient(Supplier<SessionStore.Session> sessions, LongSupplier clockMillis,
            Transport transport) {
        this.sessions = Objects.requireNonNull(sessions);
        this.clockMillis = Objects.requireNonNull(clockMillis);
        this.transport = Objects.requireNonNull(transport);
    }

    public SessionStore.Session currentSession() {
        try {
            SessionStore.Session session = sessions.get();
            return usable(session, clockMillis.getAsLong()) ? session : null;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    /** The device host may validate an identity without exporting a token or session claims. */
    public boolean currentIdentity(String owner, String sessionId) {
        SessionStore.Session session = currentSession();
        JSONObject claims = firstPartyClaims(session);
        return claims != null && session.ownerId.equals(owner) && sessionId != null &&
            sessionId.equals(claims.optString("session_id"));
    }

    public String ownerId() {
        SessionStore.Session session = currentSession();
        return session == null ? null : session.ownerId;
    }

    /** A local capability snapshot. Never pass the token or the transport to a site provider. */
    record SiteIdentity(String owner, String sessionId, long expiresAt) {}

    SiteIdentity siteIdentity() {
        SessionStore.Session session = sessions.get();
        JSONObject claims = firstPartyClaims(session);
        if (claims == null) return null;
        if (!usable(session, clockMillis.getAsLong())) return new SiteIdentity(session.ownerId, null, 0);
        long expiry = Math.min(session.expiresAt, java.util.concurrent.TimeUnit.SECONDS.toMillis(claims.optLong("exp")));
        return new SiteIdentity(session.ownerId, claims.optString("session_id"), expiry - 30_000L);
    }

    /** Owner of the stored first-party session, even when its token needs renewal. For local use only. */
    public String storedOwnerId() {
        try {
            SessionStore.Session session = sessions.get();
            return firstPartyClaims(session) == null ? null : session.ownerId;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    /** Returns only after Core acknowledges the request and the same owner session is still active. */
    public JSONObject write(String expectedOwner, String rpc, JSONObject parameters) throws IOException {
        if (!("life_upsert_health_day".equals(rpc) || "life_upsert_usage_day".equals(rpc)
                || "life_command".equals(rpc)) || parameters == null) throw new IOException("Invalid phone data write");
        SessionStore.Session session = currentSession();
        if (session == null || !session.ownerId.equals(expectedOwner)) {
            throw new IOException("A signed-in Lemma session is required");
        }
        byte[] body = parameters.toString().getBytes(StandardCharsets.UTF_8);
        if (body.length > 256 * 1024) throw new IOException("Phone data write is too large");
        if (!sameSession(session, currentSession()) || Thread.currentThread().isInterrupted()) {
            throw new IOException("The Lemma session changed");
        }
        Reply reply = transport.post(CORE_ORIGIN.resolve("/rest/v1/rpc/" + rpc),
            session.key, session.accessToken, body);
        if (!sameSession(session, currentSession()) || Thread.currentThread().isInterrupted()) {
            throw new IOException("The Lemma session changed");
        }
        if (reply == null || reply.status() < 200 || reply.status() >= 300 || reply.body() == null
                || reply.body().length() > MAX_RESPONSE) throw new IOException("Phone data write failed");
        try {
            return new JSONObject(reply.body());
        } catch (JSONException malformed) {
            throw new IOException("Phone data write was not acknowledged");
        }
    }

    static boolean usable(SessionStore.Session session, long now) {
        if (session == null || session.expiresAt <= now + 30_000L) return false;
        JSONObject claims = firstPartyClaims(session);
        return claims != null && claims.optLong("exp", 0) > now / 1000L + 30;
    }

    private static JSONObject firstPartyClaims(SessionStore.Session session) {
        if (session == null || session.url == null || session.ownerId == null || session.ownerId.trim().isEmpty()
                || session.key == null || session.key.trim().isEmpty()
                || session.accessToken == null || session.accessToken.length() > 32 * 1024
                || session.expiresAt <= 0) return null;
        try {
            URI origin = URI.create(session.url);
            if (!CORE_ORIGIN.equals(origin) && !CORE_ROOT.equals(origin)) return null;
            JSONObject claims = claims(session);
            boolean firstParty = session.ownerId.equals(claims.optString("sub"))
                && "authenticated".equals(claims.optString("role"))
                && "authenticated".equals(claims.optString("aud"))
                && CORE_ISSUER.equals(claims.optString("iss"))
                && !claims.optString("session_id").trim().isEmpty()
                && !claims.has("client_id")
                && Boolean.FALSE.equals(claims.opt("is_anonymous"))
                && claims.optLong("exp", 0) > 0;
            return firstParty ? claims : null;
        } catch (IllegalArgumentException | JSONException malformed) {
            return null;
        }
    }

    private static JSONObject claims(SessionStore.Session session) throws JSONException {
        String[] parts = session.accessToken.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[2].isEmpty()) {
            throw new IllegalArgumentException("Invalid session");
        }
        return new JSONObject(new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
    }

    private static boolean sameSession(SessionStore.Session first, SessionStore.Session second) {
        if (first == null || second == null || !Objects.equals(first.ownerId, second.ownerId)
                || !Objects.equals(first.url, second.url) || !Objects.equals(first.key, second.key)) return false;
        try {
            return claims(first).getString("session_id").equals(claims(second).getString("session_id"));
        } catch (IllegalArgumentException | JSONException malformed) {
            return false;
        }
    }

    private static Reply post(URI endpoint, String publishableKey, String accessToken, byte[] body)
            throws IOException {
        HttpsURLConnection connection = (HttpsURLConnection) endpoint.toURL().openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(12_000);
            connection.setReadTimeout(15_000);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("apikey", publishableKey);
            connection.setRequestProperty("Authorization", "Bearer " + accessToken);
            connection.setFixedLengthStreamingMode(body.length);
            connection.setDoOutput(true);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body);
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) return new Reply(status, "");
            try (InputStream in = connection.getInputStream(); ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
                byte[] chunk = new byte[4096];
                for (int count; (count = in.read(chunk)) != -1;) {
                    if (buffer.size() + count > MAX_RESPONSE) throw new IOException("Phone data reply is too large");
                    buffer.write(chunk, 0, count);
                }
                return new Reply(status, buffer.toString(StandardCharsets.UTF_8.name()));
            }
        } finally {
            connection.disconnect();
        }
    }
}
