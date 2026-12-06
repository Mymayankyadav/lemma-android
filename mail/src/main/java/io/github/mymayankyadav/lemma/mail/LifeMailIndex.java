package io.github.mymayankyadav.lemma.mail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.json.JSONException;
import org.json.JSONObject;

/** Writes only index metadata through the same Life resource used by other mail sources. */
final class LifeMailIndex {
    static JSONObject request(MailMessage item) throws JSONException {
        String key = item.pointer().key();
        JSONObject patch = new JSONObject()
            .put("message_key", key)
            .put("dedupe_key", key)
            // Arbitrary mail subjects can contain secrets in any language. Keep all subject text
            // inside this native module; Core receives a fixed label plus message identity/time.
            .put("subject", "IMSc mail")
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

    static void upsert(MailHost host, String owner, MailMessage item) throws IOException, JSONException {
        JSONObject request = request(item);
        String operation = request.getJSONObject("p").getString("operationId");
        JSONObject receipt = host.writeMailIndex(owner, request);
        if (receipt == null || !"applied".equals(receipt.optString("status"))
            || !operation.equals(receipt.optString("operationId")) || !validId(receipt.optString("id"))) {
            throw new IOException("Mail index write was not acknowledged");
        }
    }

    private static boolean validId(String id) {
        try {
            return UUID.fromString(id).toString().equals(id);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }
}
