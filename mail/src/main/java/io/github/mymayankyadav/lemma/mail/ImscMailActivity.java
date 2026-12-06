package io.github.mymayankyadav.lemma.mail;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.text.Editable;
import android.text.Html;
import android.text.InputFilter;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import jakarta.mail.MessagingException;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class ImscMailActivity extends Activity {
    public static final String EXTRA_OWNER = "io.github.mymayankyadav.lemma.mail.OWNER";

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private MailHost host;
    private MailHost.Server server;
    private String owner;
    private MailVault vault;
    private ImapReadClient imap;
    private TextView status;
    private Button connect;
    private Button sync;
    private Button inbox;
    private Button disconnect;
    private MailIndexSync.Result inboxIndex;
    private AlertDialog loginDialog;
    private AlertDialog inboxDialog;
    private AlertDialog preview;
    private volatile MailSession sessionView;
    private boolean busy;
    private String openedRevision;
    private volatile boolean closed;
    private final Runnable onAccountChanged = () -> runOnUiThread(() -> {
        if (!closed) refresh();
    });

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        setTitle("IMSc mail");
        if (getApplication() instanceof MailHost application) {
            host = application;
            server = host.imscServer();
            owner = getIntent().getStringExtra(EXTRA_OWNER);
            if (server != null && owner != null && owner.equals(host.mailOwnerId())) {
                vault = new MailVault(getNoBackupFilesDir().toPath().resolve("imsc-mail"), owner, server, AndroidMailKey::get);
                imap = new ImapReadClient(server);
            }
        }

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (24 * getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding, padding, padding);
        status = new TextView(this);
        content.addView(status);
        connect = add(content, "Connect IMSc mail", this::askForLogin);
        sync = add(content, "Sync inbox index", this::sync);
        inbox = add(content, "Open inbox", this::openInbox);
        disconnect = add(content, "Disconnect IMSc mail", this::disconnect);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        setContentView(scroll);
        if (vault != null) vault.addAccountListener(onAccountChanged);
        sessionView = MailSession.watch(this::current, this::runOnUiThread, this::sessionEnded);
        refresh();
        if (current()) {
            ImscMailJob.scheduleCacheExpiry(this);
            worker.execute(() -> {
                try {
                    vault.purgeExpired(Instant.now());
                } catch (IOException ignored) {
                    // A later body read will enforce the encrypted expiry again.
                }
            });
            if (state == null && !vault.hasAccount()) askForLogin();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        String revision = refresh();
        if (revision != null && !revision.equals(openedRevision) && !busy) {
            ImscMailJob.schedulePeriodic(this);
            sync();
        }
    }

    private boolean current() {
        MailSession view = sessionView;
        return !closed && (view == null || view.active()) && vault != null
            && owner.equals(host.mailOwnerId()) && server.equals(host.imscServer());
    }

    private String refresh() {
        boolean ready = current();
        boolean connected = ready && vault.hasAccount();
        String revision = connected ? accountRevision() : null;
        clearStaleInbox(revision);
        connect.setEnabled(ready && !busy);
        connect.setText(connected ? "Update IMSc login" : "Connect IMSc mail");
        sync.setEnabled(connected && !busy);
        disconnect.setEnabled(connected && !busy);
        inbox.setEnabled(connected && !busy && inboxIndex != null && !inboxIndex.recent().isEmpty());
        if (!busy) {
            status.setText(ready ? connected ? "IMSc mail is connected." : "IMSc mail is off."
                : host == null || owner == null ? "Sign in to set up IMSc mail." : "IMSc mail is unavailable.");
        }
        return revision;
    }

    private String accountRevision() {
        try {
            return vault.accountRevision();
        } catch (IOException unavailable) {
            return null;
        }
    }

    private void clearStaleInbox(String revision) {
        if (inboxIndex == null || inboxIndex.revision().equals(revision)) return;
        inboxIndex = null;
        if (inboxDialog != null) inboxDialog.dismiss();
        inboxDialog = null;
        if (preview != null) preview.dismiss();
        preview = null;
    }

    private void dismissPrivateViews() {
        inboxIndex = null;
        if (loginDialog != null) loginDialog.dismiss();
        loginDialog = null;
        if (inboxDialog != null) inboxDialog.dismiss();
        inboxDialog = null;
        if (preview != null) preview.dismiss();
        preview = null;
    }

    private void sessionEnded() {
        if (closed) return;
        closed = true;
        dismissPrivateViews();
        // Let already queued work close native credential buffers; current() rejects its results.
        worker.shutdown();
        finish();
    }

    private void askForLogin() {
        if (!current() || busy) return;
        LinearLayout fields = new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        EditText username = loginField("IMSc username", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        EditText password = loginField("IMSc password", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        fields.addView(username);
        fields.addView(password);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Connect IMSc mail")
            .setMessage("Your login is stored on this phone and used with " + server.hostname() + ".")
            .setView(fields)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save", null)
            .create();
        loginDialog = dialog;
        dialog.setOnDismissListener(v -> {
            password.getText().clear();
            if (loginDialog == dialog) loginDialog = null;
        });
        dialog.setOnShowListener(v -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            if (!current()) {
                dialog.dismiss();
                return;
            }
            String user = username.getText().toString().trim();
            Editable entered = password.getText();
            if (user.isEmpty() || entered.length() == 0) {
                status.setText("Enter the IMSc username and password.");
                return;
            }
            char[] secret = new char[entered.length()];
            entered.getChars(0, entered.length(), secret, 0);
            dialog.dismiss();
            save(new MailCredential(user, secret));
        }));
        showSecure(dialog);
    }

    private static void showSecure(AlertDialog dialog) {
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
    }

    private EditText loginField(String hint, int type) {
        EditText field = new EditText(this);
        field.setHint(hint);
        field.setInputType(type);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(MailVault.MAX_FIELD)});
        field.setSaveEnabled(false);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        field.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        return field;
    }

    private void save(MailCredential credential) {
        start("Saving IMSc login…", () -> {
            try (credential) {
                if (!current()) return;
                vault.saveAccount(credential);
                finish("IMSc login saved on this phone.", () -> {
                    ImscMailJob.schedulePeriodic(this);
                    sync();
                });
            }
        });
    }

    private void sync() {
        if (!current() || busy) return;
        openedRevision = accountRevision();
        if (openedRevision == null) {
            refresh();
            return;
        }
        start("Reading inbox index…", () -> {
            MailIndexSync task = new MailIndexSync(vault, imap);
            MailIndexSync.Result result = task.run(this::current,
                message -> LifeMailIndex.upsert(host, owner, message),
                Instant.now());
            finish("", () -> showForLogin(result.revision(), () -> {
                clearStaleInbox(result.revision());
                inboxIndex = result;
                openedRevision = result.revision();
                refresh();
                status.setText(result.status() == MailIndexSync.Status.SYNCED
                    ? "Inbox index synced." : "The inbox index could not be refreshed.");
            }));
        });
    }

    private void openInbox() {
        MailIndexSync.Result shown = inboxIndex;
        if (!current() || busy || shown == null || shown.recent().isEmpty()) return;
        showForLogin(shown.revision(), () -> {
            String[] subjects = shown.recent().stream().map(MailMessage::subject).toArray(String[]::new);
            AlertDialog dialog = new AlertDialog.Builder(this).setTitle("IMSc inbox")
                .setItems(subjects, (selected, index) -> openBody(shown.revision(), shown.recent().get(index)))
                .create();
            inboxDialog = dialog;
            dialog.setOnDismissListener(dismissed -> {
                if (inboxDialog == dialog) inboxDialog = null;
            });
            showSecure(dialog);
        });
    }

    private void openBody(String revision, MailMessage message) {
        if (!current() || busy) return;
        start("Opening message…", () -> {
            Instant now = Instant.now();
            try (MailCredential credential = vault.readAccount()) {
                if (credential == null || !current() || !vault.isCurrentRevision(revision)) {
                    discardOpenedBody();
                    return;
                }
                if (!imap.account(credential).equals(message.pointer().account())) throw new IOException("Mailbox changed");
                vault.purgeExpired(now);
                MailBody body = vault.readBody(revision, message.pointer(), now);
                if (body == null) {
                    if (!current() || !vault.isCurrentRevision(revision)) {
                        discardOpenedBody();
                        return;
                    }
                    body = imap.body(credential, message.pointer());
                    ImscMailJob.scheduleCacheExpiry(this);
                    if (!current() || !vault.cacheBody(revision, message.pointer(), body, Instant.now())) {
                        discardOpenedBody();
                        return;
                    }
                }
                MailBody result = body;
                finish("", () -> showBody(revision, message.subject(), result));
            }
        });
    }

    private void showBody(String revision, String subject, MailBody body) {
        String text = body.html() ? Html.fromHtml(body.text(), Html.FROM_HTML_MODE_COMPACT).toString() : body.text();
        showForLogin(revision, () -> {
            preview = new AlertDialog.Builder(this).setTitle(subject).setMessage(text)
                .setPositiveButton("Close", null).create();
            showSecure(preview);
        });
    }

    private void showForLogin(String revision, Runnable display) {
        try {
            if (current() && vault.withCurrentRevision(revision, () -> {
                if (current()) display.run();
            })) return;
        } catch (IOException unavailable) {
            // The inbox is unavailable if the login revision cannot be checked.
        }
        refresh();
    }

    private void discardOpenedBody() {
        finish("The IMSc login changed. Refresh the inbox.", null);
    }

    private void disconnect() {
        if (!current() || busy) return;
        start("Disconnecting IMSc mail…", () -> {
            if (!current()) return;
            vault.disconnect();
            ImscMailJob.cancelIfUnused(this);
            finish("IMSc mail disconnected.", null);
        });
    }

    private void start(String message, Work work) {
        busy = true;
        refresh();
        status.setText(message);
        worker.execute(() -> {
            try {
                work.run();
            } catch (IOException | MessagingException | GeneralSecurityException failure) {
                finish("IMSc mail could not complete that request.", null);
            }
        });
    }

    private void finish(String text, Runnable action) {
        runOnUiThread(() -> {
            if (isDestroyed()) return;
            busy = false;
            refresh();
            if (!current()) return;
            if (!text.isEmpty()) status.setText(text);
            if (action != null) action.run();
        });
    }

    private Button add(LinearLayout content, String label, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(view -> action.run());
        content.addView(button);
        return button;
    }

    @Override protected void onDestroy() {
        closed = true;
        if (sessionView != null) sessionView.close();
        if (vault != null) vault.removeAccountListener(onAccountChanged);
        dismissPrivateViews();
        worker.shutdown();
        super.onDestroy();
    }

    @FunctionalInterface
    private interface Work {
        void run() throws IOException, MessagingException, GeneralSecurityException;
    }
}
