package io.github.mymayankyadav.lemma.mail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** The acknowledged server UID and recent rows for the native inbox. */
record MailIndexState(String account, long validity, long uid, List<MailMessage> recent) {
    private static final int RECENT_LIMIT = 200;

    boolean matches(String mailbox, long uidValidity) {
        return account.equals(mailbox) && validity == uidValidity;
    }

    static MailIndexState merge(MailIndexState previous, ImapReadClient.Scan scan, Instant now) {
        List<MailMessage> combined = new ArrayList<>(scan.rows());
        if (previous != null && previous.matches(scan.account(), scan.validity())) {
            for (MailMessage item : previous.recent()) {
                if (item.pointer().uid() <= scan.after()) combined.add(item);
            }
        }
        Instant oldest = now.minus(ImapReadClient.INITIAL_WINDOW);
        combined.removeIf(item -> !item.receivedAt().isAfter(oldest));
        combined.sort(Comparator.comparing(MailMessage::receivedAt).reversed()
            .thenComparing(Comparator.comparingLong((MailMessage item) -> item.pointer().uid()).reversed()));
        return new MailIndexState(scan.account(), scan.validity(), scan.highWater(),
            Collections.unmodifiableList(new ArrayList<>(combined.subList(0, Math.min(RECENT_LIMIT, combined.size())))));
    }

    byte[] encode() throws IOException {
        try {
            JSONArray rows = new JSONArray();
            for (MailMessage item : recent) {
                rows.put(new JSONObject().put("uid", item.pointer().uid()).put("subject", item.subject())
                    .put("receivedAt", item.receivedAt().toEpochMilli()));
            }
            return new JSONObject().put("account", account).put("validity", validity)
                .put("uid", uid).put("rows", rows).toString().getBytes(StandardCharsets.UTF_8);
        } catch (JSONException failure) {
            throw new IOException("Could not encode IMSc index", failure);
        }
    }

    static MailIndexState decode(byte[] bytes) throws IOException {
        try {
            JSONObject index = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            String account = index.getString("account");
            long validity = index.getLong("validity");
            long uid = index.getLong("uid");
            JSONArray rows = index.getJSONArray("rows");
            if (!account.matches("[0-9a-f]{64}") || validity < 1 || uid < 0 || rows.length() > RECENT_LIMIT) {
                throw new IOException("Invalid IMSc index");
            }
            List<MailMessage> recent = new ArrayList<>();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject item = rows.getJSONObject(i);
                long itemUid = item.getLong("uid");
                if (itemUid < 1 || itemUid > uid) throw new IOException("Invalid IMSc index UID");
                recent.add(new MailMessage(new MailMessage.Pointer(account, validity, itemUid),
                    item.getString("subject"), Instant.ofEpochMilli(item.getLong("receivedAt"))));
            }
            return new MailIndexState(account, validity, uid, Collections.unmodifiableList(recent));
        } catch (JSONException failure) {
            throw new IOException("Could not decode IMSc index", failure);
        }
    }
}
