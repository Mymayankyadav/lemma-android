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
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class ImscMailActivity extends Activity {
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
    private List<MailMessage> messages = Collections.emptyList();
    private boolean busy;
    private boolean openedInbox;
    private volatile boolean closed;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        setTitle("IMSc mail");
        if (getApplication() instanceof MailHost application) {
            host = application;
            server = host.imscServer();
            owner = state == null ? host.mailOwnerId() : state.getString("owner");
            if (server != null && owner != null && !owner.isEmpty()) {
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
        refresh();
        if (vault != null) {
            ImscMailJob.scheduleCacheExpiry(this);
            worker.execute(() -> {
                try {
                    vault.purgeExpired(Instant.now());
                } catch (IOException ignored) {
                    // A later body read will enforce the encrypted expiry again.
                }
            });
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("owner", owner);
        super.onSaveInstanceState(state);
    }

    @Override protected void onResume() {
        super.onResume();
        if (!current()) messages = Collections.emptyList();
        refresh();
        if (current() && vault.hasAccount() && !busy && !openedInbox) {
            openedInbox = true;
            ImscMailJob.schedulePeriodic(this);
            sync();
        }
    }

    private boolean current() {
        return !closed && vault != null && owner.equals(host.mailOwnerId()) && server.equals(host.imscServer());
    }

    private void refresh() {
        boolean ready = current();
        boolean connected = ready && vault.hasAccount();
        connect.setEnabled(ready && !busy);
        connect.setText(connected ? "Update IMSc login" : "Connect IMSc mail");
        sync.setEnabled(connected && !busy);
        disconnect.setEnabled(connected && !busy);
        inbox.setEnabled(connected && !busy && !messages.isEmpty());
        status.setText(ready ? connected ? "IMSc mail is connected." : "IMSc mail is off."
            : host == null || owner == null ? "Sign in to set up IMSc mail." : "IMSc mail is unavailable.");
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
        dialog.setOnDismissListener(v -> password.getText().clear());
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
        dialog.show();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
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
                finish("IMSc login saved on this phone.", Collections.emptyList(), () -> {
                    ImscMailJob.schedulePeriodic(this);
                    sync();
                });
            }
        });
    }

    private void sync() {
        if (!current() || busy) return;
        start("Reading inbox index…", () -> {
            MailIndexSync task = new MailIndexSync(vault, imap);
            MailIndexSync.Result result = task.run(this::current,
                message -> LifeMailIndex.upsert(host.mailIndexSession(), owner, message, Instant.now()),
                Instant.now());
            String message = switch (result.status()) {
                case SYNCED -> "Inbox index synced.";
                case DISABLED -> "Connect IMSc mail first.";
                case RETRY -> "The inbox index could not be refreshed.";
            };
            finish(message, result.recent(), null);
        });
    }

    private void openInbox() {
        if (!current() || busy || messages.isEmpty()) return;
        List<MailMessage> shown = messages;
        String[] subjects = shown.stream().map(MailMessage::subject).toArray(String[]::new);
        new AlertDialog.Builder(this).setTitle("IMSc inbox")
            .setItems(subjects, (dialog, index) -> openBody(shown.get(index))).show();
    }

    private void openBody(MailMessage message) {
        if (!current() || busy) return;
        start("Opening message…", () -> {
            Instant now = Instant.now();
            String revision = vault.accountRevision();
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
                    if (!current() || !vault.cacheBody(revision, message.pointer(), body, Instant.now())) {
                        discardOpenedBody();
                        return;
                    }
                    ImscMailJob.scheduleCacheExpiry(this);
                }
                MailBody result = body;
                finish("", null, () -> showBody(revision, message.subject(), result));
            }
        });
    }

    private void showBody(String revision, String subject, MailBody body) {
        String text = body.html() ? Html.fromHtml(body.text(), Html.FROM_HTML_MODE_COMPACT).toString() : body.text();
        try {
            if (vault.withCurrentRevision(revision, () -> {
                if (current()) new AlertDialog.Builder(this).setTitle(subject).setMessage(text)
                    .setPositiveButton("Close", null).show();
            })) return;
        } catch (IOException unavailable) {
            // A body is unavailable if we cannot check its login revision.
        }
        discardOpenedBody();
    }

    private void discardOpenedBody() {
        finish("The IMSc login changed. Refresh the inbox.", Collections.emptyList(), null);
    }

    private void disconnect() {
        if (!current() || busy) return;
        start("Disconnecting IMSc mail…", () -> {
            if (!current()) return;
            vault.disconnect();
            ImscMailJob.cancel(this);
            finish("IMSc mail disconnected.", Collections.emptyList(), null);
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
                finish("IMSc mail could not complete that request.", null, null);
            }
        });
    }

    private void finish(String text, List<MailMessage> loaded, Runnable action) {
        runOnUiThread(() -> {
            if (isDestroyed()) return;
            busy = false;
            if (!current()) messages = Collections.emptyList();
            else if (loaded != null) messages = loaded;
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
        worker.shutdown();
        super.onDestroy();
    }

    @FunctionalInterface
    private interface Work {
        void run() throws IOException, MessagingException, GeneralSecurityException;
    }
}
