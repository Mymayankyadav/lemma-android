package io.github.mymayankyadav.lemma.mail;

import java.io.IOException;
import org.json.JSONObject;

/** The installed Android host supplies its current first-party session and IMSc server config. */
public interface MailHost {
    String mailOwnerId();
    Server imscServer();

    /** Posts an index command as the current first-party owner and returns Core's receipt. */
    JSONObject writeMailIndex(String expectedOwner, JSONObject request) throws IOException;

    /** A trusted native config provides the server, with mandatory TLS in either mode. */
    record Server(String hostname, int port, boolean startTls) {
        public Server {
            if (hostname == null || !hostname.matches("[A-Za-z0-9][A-Za-z0-9.-]{0,252}")
                || port < 1 || port > 65535) {
                throw new IllegalArgumentException("Invalid IMAP endpoint");
            }
        }

        String scope() {
            return hostname + ":" + port + (startTls ? ":starttls" : ":imaps");
        }
    }
}
