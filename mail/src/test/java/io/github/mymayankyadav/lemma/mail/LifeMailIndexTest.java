package io.github.mymayankyadav.lemma.mail;

import static org.junit.Assert.assertEquals;

import java.time.Instant;
import org.json.JSONObject;
import org.junit.Test;

public final class LifeMailIndexTest {
    private static final Instant RECEIVED = Instant.parse("2026-12-01T01:20:00Z");
    private static final MailMessage.Pointer POINTER = new MailMessage.Pointer("synthetic-account", 77, 42);

    @Test public void rawSubjectNeverAffectsCorePayloadOrOperationId() throws Exception {
        JSONObject ordinary = LifeMailIndex.request(message("Synthetic seminar announcement"));
        assertEquals("IMSc mail", ordinary.getJSONObject("p").getJSONObject("patch").getString("subject"));
        for (String subject : new String[] {
                "Enter Z5J8K3 to finish signing in", "認証: ZDPQWX", "Votre NIP : 482",
                "Arbitrary unfamiliar secret wording", "A native-test-secret subject",
                "\u0000Untrusted\nsubject\u200B", "(Redacted subject)", "", null}) {
            // Even the operation identifier must be independent of arbitrary subject contents.
            assertEquals(ordinary.toString(), LifeMailIndex.request(message(subject)).toString());
        }
    }

    @Test public void indexStillCarriesMessageIdentityAndRetention() throws Exception {
        JSONObject request = LifeMailIndex.request(message("Synthetic seminar announcement"));
        JSONObject command = request.getJSONObject("p");
        JSONObject patch = command.getJSONObject("patch");
        assertEquals("save", command.getString("operation"));
        assertEquals("life_mail_messages", command.getString("resource"));
        assertEquals("imsc:synthetic-account:77:42", patch.getString("message_key"));
        assertEquals(patch.getString("message_key"), patch.getString("dedupe_key"));
        assertEquals("", patch.getString("snippet"));
        assertEquals("2026-12-01T01:20:00Z", patch.getString("received_at"));
        assertEquals("2027-03-01T01:20:00Z", patch.getString("expires_at"));
        assertEquals(6, patch.length());
    }

    private static MailMessage message(String subject) {
        return new MailMessage(POINTER, subject, RECEIVED);
    }
}
