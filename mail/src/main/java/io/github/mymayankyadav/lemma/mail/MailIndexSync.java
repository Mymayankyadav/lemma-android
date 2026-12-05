package io.github.mymayankyadav.lemma.mail;

import jakarta.mail.MessagingException;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.json.JSONException;

/** Serializes manual and scheduled scans so both use the last acknowledged UID. */
final class MailIndexSync {
    private static final Object SYNC_LOCK = new Object();
    private final MailVault vault;
    private final ImapReadClient imap;

    enum Status { SYNCED, DISABLED, RETRY }
    record Result(Status status, String revision, List<MailMessage> recent) {}

    @FunctionalInterface
    interface Writer {
        void upsert(MailMessage row) throws IOException, JSONException;
    }

    MailIndexSync(MailVault vault, ImapReadClient imap) {
        this.vault = vault;
        this.imap = imap;
    }

    Result run(BooleanSupplier current, Writer writer, Instant now) throws IOException, GeneralSecurityException {
        synchronized (SYNC_LOCK) {
            String revision = vault.accountRevision();
            if (!active(current, revision)) return disabled();
            MailIndexState previous = vault.readIndex(revision);
            ImapReadClient.Scan scan;
            try (MailCredential credential = vault.readAccount()) {
                if (credential == null || !active(current, revision)) return disabled();
                if (previous != null && !previous.account().equals(imap.account(credential))) previous = null;
                scan = imap.index(credential, now, previous);
            } catch (MessagingException | IOException unavailable) {
                if (!active(current, revision)) return disabled();
                return new Result(Status.RETRY, revision,
                    previous == null ? Collections.emptyList() : previous.recent());
            }

            MailIndexState latest = MailIndexState.merge(previous, scan, now);
            try {
                for (MailMessage item : scan.rows()) {
                    if (!active(current, revision)) return disabled();
                    writer.upsert(item);
                }
            } catch (IOException | JSONException unavailable) {
                if (!active(current, revision)) return disabled();
                return new Result(Status.RETRY, revision, latest.recent());
            }
            if (!active(current, revision)) return disabled();
            if (!latest.equals(previous) && !vault.saveIndex(revision, latest)) return disabled();
            return new Result(Status.SYNCED, revision, latest.recent());
        }
    }

    private boolean active(BooleanSupplier current, String revision) throws IOException {
        return revision != null && !Thread.currentThread().isInterrupted()
            && current.getAsBoolean() && vault.isCurrentRevision(revision);
    }

    private static Result disabled() {
        return new Result(Status.DISABLED, null, Collections.emptyList());
    }
}
