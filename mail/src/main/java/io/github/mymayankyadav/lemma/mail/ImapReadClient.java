package io.github.mymayankyadav.lemma.mail;

import jakarta.mail.FetchProfile;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.UIDFolder;
import jakarta.mail.search.ComparisonTerm;
import jakarta.mail.search.ReceivedDateTerm;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Properties;
import javax.net.ssl.SSLSocketFactory;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPMessage;
import org.eclipse.angus.mail.imap.IMAPSSLStore;
import org.eclipse.angus.mail.imap.IMAPStore;

final class ImapReadClient {
    static final Duration INITIAL_WINDOW = Duration.ofDays(30);
    static final Duration INDEX_RETENTION = Duration.ofDays(90);
    private static final int FETCH_PAGE = 100;
    private final MailHost.Server server;
    private final SSLSocketFactory tls;

    ImapReadClient(MailHost.Server server) {
        this(server, null);
    }

    ImapReadClient(MailHost.Server server, SSLSocketFactory tls) {
        this.server = server;
        this.tls = tls;
    }

    record Scan(String account, long validity, long after, long highWater, List<MailMessage> rows) {}

    Scan index(MailCredential credential, Instant now, MailIndexState previous)
        throws IOException, MessagingException {
        return withInbox(credential, folder -> {
            long validity = folder.getUIDValidity();
            if (validity < 1) throw new IOException("IMAP server did not supply UID validity");
            String account = account(credential);
            long next = folder.getUIDNext();
            long ceiling = next > 0 ? next - 1 : Long.MAX_VALUE;
            boolean incremental = previous != null && previous.matches(account, validity);
            long after = incremental ? previous.uid() : 0;
            if (ceiling < after) throw new IOException("IMAP UID sequence moved backwards");
            if (ceiling == after) return new Scan(account, validity, after, after, Collections.emptyList());

            Instant cutoff = now.minus(incremental ? INDEX_RETENTION : INITIAL_WINDOW);
            // IMAP SINCE ignores time and compares dates in each message's INTERNALDATE offset.
            // Pad the provider's calendar query across offsets, then apply the exact instant below.
            Date candidateDate = Date.from(cutoff.minus(Duration.ofDays(2)));
            Message[] matches = incremental
                ? folder.getMessagesByUID(after + 1, next > 0 ? ceiling : UIDFolder.LASTUID)
                : folder.search(new ReceivedDateTerm(ComparisonTerm.GE, candidateDate));
            FetchProfile fields = new FetchProfile();
            fields.add(FetchProfile.Item.ENVELOPE);
            fields.add(UIDFolder.FetchProfileItem.UID);
            List<MailMessage> rows = new ArrayList<>();
            long observed = after;
            for (int end = matches.length; end > 0; end -= FETCH_PAGE) {
                checkRunning();
                int start = Math.max(0, end - FETCH_PAGE);
                folder.fetch(Arrays.copyOfRange(matches, start, end), fields);
                for (int i = end - 1; i >= start; i--) {
                    Message message = matches[i];
                    if (message.isExpunged()) continue;
                    long uid = folder.getUID(message);
                    if (uid < 1) throw new IOException("IMAP server did not supply message UID");
                    if (uid <= after || uid > ceiling) continue;
                    observed = Math.max(observed, uid);
                    Date received = message.getReceivedDate();
                    if (received == null || !received.toInstant().isAfter(cutoff)) continue;
                    rows.add(new MailMessage(new MailMessage.Pointer(account, validity, uid),
                        credential.filterSubject(message.getSubject()), received.toInstant()));
                }
            }
            return new Scan(account, validity, after, next > 0 ? ceiling : observed, rows);
        });
    }

    MailBody body(MailCredential credential, MailMessage.Pointer pointer) throws IOException, MessagingException {
        if (!account(credential).equals(pointer.account())) throw new IOException("Mailbox changed");
        return withInbox(credential, folder -> {
            if (folder.getUIDValidity() != pointer.uidValidity()) throw new IOException("Inbox changed");
            if (!(folder.getMessageByUID(pointer.uid()) instanceof IMAPMessage message)) {
                throw new IOException("Message is unavailable");
            }
            message.setPeek(true);
            return MailBody.read(message);
        });
    }

    String account(MailCredential credential) {
        return MailVault.digest(server.scope() + '\0' + credential.user);
    }

    private <T> T withInbox(MailCredential credential, Read<T> read) throws IOException, MessagingException {
        checkRunning();
        String protocol = server.startTls() ? "imap" : "imaps";
        String prefix = "mail." + protocol + ".";
        Properties settings = new Properties();
        settings.setProperty("mail.debug", "false");
        settings.setProperty("mail.debug.auth", "false");
        settings.setProperty(prefix + "ssl.checkserveridentity", "true");
        settings.setProperty(prefix + "connectiontimeout", "12000");
        settings.setProperty(prefix + "timeout", "15000");
        settings.setProperty(prefix + "writetimeout", "15000");
        settings.setProperty(prefix + "peek", "true");
        settings.setProperty(prefix + "fetchsize", "16384");
        if (server.startTls()) {
            settings.setProperty(prefix + "starttls.enable", "true");
            settings.setProperty(prefix + "starttls.required", "true");
        }
        if (tls != null) {
            settings.put(prefix + "ssl.socketFactory", tls);
            settings.setProperty(prefix + "ssl.socketFactory.fallback", "false");
        }

        Session session = Session.getInstance(settings);
        try (IMAPStore store = server.startTls() ? new IMAPStore(session, null) : new IMAPSSLStore(session, null)) {
            store.connect(server.hostname(), server.port(), credential.user, new String(credential.password));
            if (!store.hasCapability("IMAP4REV1")) throw new IOException("IMAP4rev1 is required for PEEK");
            IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX");
            inbox.open(Folder.READ_ONLY);
            try {
                if (inbox.getMode() != Folder.READ_ONLY) throw new IOException("Inbox is not read-only");
                return read.read(inbox);
            } finally {
                if (inbox.isOpen()) inbox.close(false);
            }
        }
    }

    static void checkRunning() throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("Mail task stopped");
    }

    @FunctionalInterface
    private interface Read<T> {
        T read(IMAPFolder folder) throws IOException, MessagingException;
    }
}
