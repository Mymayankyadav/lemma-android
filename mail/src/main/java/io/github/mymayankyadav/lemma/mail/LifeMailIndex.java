package io.github.mymayankyadav.lemma.mail;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONException;
import org.json.JSONObject;

/** Writes only index metadata through the same Life resource used by other mail sources. */
final class LifeMailIndex {
    static JSONObject request(MailMessage item) throws JSONException {
        String key = item.pointer().key();
        JSONObject patch = new JSONObject()
            .put("message_key", key)
            .put("dedupe_key", key)
            .put("subject", item.subject())
            .put("snippet", "")
            .put("received_at", item.receivedAt().toString())
            .put("expires_at", item.receivedAt().plus(ImapReadClient.INDEX_RETENTION).toString());
        UUID operation = UUID.nameUUIDFromBytes(("imsc-index:" + patch).getBytes(StandardCharsets.UTF_8));
        return new JSONObject().put("p", new JSONObject()
            .put("operation", "save")
            .put("resource", "life_mail_messages")
            .put("operationId", operation.toString())
            .put("patch", patch));
    }

    static void upsert(MailHost.IndexSession session, String owner, MailMessage item, Instant now)
        throws IOException, JSONException {
        if (!usable(session, owner, now)) throw new IOException("A signed-in Lemma session is required");
        byte[] payload = request(item).toString().getBytes(StandardCharsets.UTF_8);
        HttpsURLConnection connection = (HttpsURLConnection) session.origin()
            .resolve("/rest/v1/rpc/life_command").toURL().openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("apikey", session.publishableKey());
            connection.setRequestProperty("Authorization", "Bearer " + session.accessToken());
            connection.setConnectTimeout(12000);
            connection.setReadTimeout(15000);
            connection.setFixedLengthStreamingMode(payload.length);
            connection.setDoOutput(true);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(payload);
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw new IOException("Mail index write failed");
        } finally {
            connection.disconnect();
        }
    }

    private static boolean usable(MailHost.IndexSession session, String owner, Instant now) {
        if (session == null || !owner.equals(session.ownerId()) || session.expiresAt() == null
            || !session.expiresAt().isAfter(now.plusSeconds(30))
            || session.accessToken() == null || session.accessToken().isEmpty()
            || session.publishableKey() == null || session.publishableKey().isEmpty()) return false;
        URI origin = session.origin();
        return origin != null && "https".equals(origin.getScheme()) && origin.getHost() != null
            && origin.getUserInfo() == null && origin.getQuery() == null && origin.getFragment() == null;
    }
}
