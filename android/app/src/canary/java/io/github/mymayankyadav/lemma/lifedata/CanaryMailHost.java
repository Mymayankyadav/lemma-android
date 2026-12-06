package io.github.mymayankyadav.lemma.lifedata;

import io.github.mymayankyadav.lemma.mail.MailHost;
import java.io.IOException;
import org.json.JSONObject;

public final class CanaryMailHost implements MailHost {
    // IMSc documents banyan as its IMAP server on 143. Require STARTTLS before authentication.
    static final Server IMSC_SERVER = new Server("banyan.imsc.res.in", 143, true);
    private final LifeDataSessionClient sessions;

    public CanaryMailHost(LifeDataSessionClient sessions) {
        this.sessions = sessions;
    }

    @Override public String mailOwnerId() {
        return sessions.ownerId();
    }

    @Override public Server imscServer() {
        return IMSC_SERVER;
    }

    @Override public JSONObject writeMailIndex(String expectedOwner, JSONObject request) throws IOException {
        return sessions.write(expectedOwner, "life_command", request);
    }
}
