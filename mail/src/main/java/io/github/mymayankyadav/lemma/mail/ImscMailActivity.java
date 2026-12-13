package io.github.mymayankyadav.lemma.mail;

import android.annotation.TargetApi;
import android.app.Activity;
import android.app.AlertDialog;
import android.os.Build;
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
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import jakarta.mail.MessagingException;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class ImscMailActivity extends Activity {
    public static final String EXTRA_OWNER = "io.github.mymayankyadav.lemma.mail.OWNER";
    /** What Lemma's index gets (LifeMailIndex): a fixed label and each message's time, nothing of its text. */
    private static final int USER = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
    private static final int SECRET = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
    private static final String INDEX = "Lemma's index gets a fixed label and the time of each message. "
        + "Subjects and message text stay on this phone.";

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
    /** VP09: the v12 page (lemma-control assets-v12 frames native-imsc-*); null with the v12 look off. */
    private V12NativePage page;
    private V12NativePage.Notice notice;
    private V12NativePage.Row connectRow;
    private V12NativePage.Row updateRow;
    private Button review;
    private View confirm;
    private EditText loginUser;
    private EditText loginSecret;
    private View off;
    private View[] connectedViews;
    private View loginView;
    private boolean login;
    private Object loginBack;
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

        if (V12NativePage.enabled(this)) showV12();
        else show();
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

    private void show() {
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
    }

    /**
     * The same controls on the v12 page: off (native-imsc-mail), the login (native-imsc-login, whose bar reads
     * Connect IMSc mail) and connected (native-imsc-connected). The login is a step of this secure page, not a dialog,
     * with the dialog's fields: kept out of autofill, saved state and keyboard learning, and cleared when it closes.
     */
    private void showV12() {
        page = new V12NativePage(this);
        page.kicker("Phone data");
        notice = page.notice(page.body, V12NativePage.Glyph.MAIL, V12NativePage.Tone.NEUTRAL, "", "");
        status = page.status(page.body);

        LinearLayout actions = page.rows(page.section("Mailbox actions"));
        connectRow = page.row(actions, V12NativePage.Glyph.LINK, true, "Connect IMSc mail",
            "Sign in with your IMSc login", this::askForLogin);
        off = section(actions);

        LinearLayout mailbox = page.card(page.section("Mailbox actions"));
        inbox = page.primary("Open inbox", V12NativePage.Glyph.MAIL, this::openInbox);
        sync = page.secondary("Sync inbox index", V12NativePage.Glyph.REFRESH, this::sync);
        page.pair(mailbox, inbox, sync);

        LinearLayout account = page.rows(page.section("Connection"));
        updateRow = page.row(account, V12NativePage.Glyph.LOCK, false, "Update IMSc login",
            "Change the login stored on this phone", this::askForLogin);
        LinearLayout leave = page.card((LinearLayout) account.getParent());
        page.paragraph(leave, "Disconnecting stops cataloguing new mail from this source.");
        review = page.full(leave, page.secondary("Review disconnect", null, () -> confirm(true)));
        LinearLayout check = page.confirmation(leave);
        check.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        page.paragraph(check, "Disconnect IMSc mail? Its login and the mail cached on this phone are removed.");
        disconnect = page.danger("Disconnect IMSc mail", () -> {
            confirm(false);
            disconnect();
        });
        page.pair(check, page.secondary("Keep connected", null, () -> confirm(false)), disconnect);
        confirm = check;
        connectedViews = new View[] {section(mailbox), section(account)};

        LinearLayout form = page.card(page.section("IMSc mailbox"));
        loginUser = secure(page.field(form, "IMSc username", USER), USER);
        loginSecret = secure(page.field(form, "IMSc password", SECRET), SECRET);
        page.fact(form, "Lemma's index", "Message times");
        page.pair(form, page.primary("Save login", null, this::saveLogin), page.secondary("Cancel", null, () -> showLogin(false)));
        loginView = section(form);
        confirm.setVisibility(View.GONE);
        setContentView(page.scroll);
    }

    private static View section(View content) {
        return (View) content.getParent().getParent();
    }

    private void confirm(boolean show) {
        confirm.setVisibility(show ? View.VISIBLE : View.GONE);
        review.setVisibility(show ? View.GONE : View.VISIBLE);
    }

    /** Opens or closes the login step; closing it clears both fields. Back closes it. */
    private void showLogin(boolean show) {
        if (!show) {
            loginUser.getText().clear();
            loginSecret.getText().clear();
        }
        login = show;
        if (Build.VERSION.SDK_INT >= 33) {
            if (show && loginBack == null) loginBack = LoginBack.register(this, () -> showLogin(false));
            else if (!show && loginBack != null) {
                LoginBack.unregister(this, loginBack);
                loginBack = null;
            }
        }
        refresh();
        page.scroll.scrollTo(0, 0);
        if (show) loginUser.requestFocus();
    }

    private void saveLogin() {
        if (!current()) {
            showLogin(false);
            return;
        }
        String user = loginUser.getText().toString().trim();
        Editable entered = loginSecret.getText();
        if (user.isEmpty() || entered.length() == 0) {
            status.setText("Enter the IMSc username and password.");
            return;
        }
        char[] secret = new char[entered.length()];
        entered.getChars(0, entered.length(), secret, 0);
        showLogin(false);
        save(new MailCredential(user, secret));
    }

    @SuppressWarnings("deprecation") // The v12 bar's Back, and the system Back before Android 13.
    @Override public void onBackPressed() {
        if (page != null && login) {
            showLogin(false);
            return;
        }
        super.onBackPressed();
    }

    @Override protected void onResume() {
        super.onResume();
        if ((page != null) != V12NativePage.enabled(this)) {
            recreate();
            return;
        }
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
        sync.setEnabled(connected && !busy);
        disconnect.setEnabled(connected && !busy);
        inbox.setEnabled(connected && !busy && inboxIndex != null && !inboxIndex.recent().isEmpty());
        String state = ready ? connected ? "IMSc mail is connected." : "IMSc mail is off."
            : host == null || owner == null ? "Sign in to set up IMSc mail." : "IMSc mail is unavailable.";
        if (page != null) {
            showState(ready, connected, state);
            return revision;
        }
        connect.setEnabled(ready && !busy);
        connect.setText(connected ? "Update IMSc login" : "Connect IMSc mail");
        if (!busy) status.setText(state);
        return revision;
    }

    /** The parts of the v12 page: off (native-imsc-mail), the login step and connected (native-imsc-connected). */
    enum Part {
        OFF, LOGIN, CONNECTED;

        /** The login step shows only while this owner's session is current; it closes when the session ends. */
        static Part of(boolean login, boolean ready, boolean connected) {
            if (login && ready) return LOGIN;
            return connected ? CONNECTED : OFF;
        }

        /** VP09 Q14: the bar reads Connect IMSc mail while the login step shows (native-imsc-login). */
        String barTitle() {
            return this == LOGIN ? "Connect IMSc mail" : "IMSc mail";
        }
    }

    /** The v12 page for the same state: the notice says it; the controls follow the old buttons' rules. */
    private void showState(boolean ready, boolean connected, String state) {
        if (login && !ready) showLogin(false);
        Part part = Part.of(login, ready, connected);
        boolean step = part == Part.LOGIN;
        V12NativePage.barTitle(this, part.barTitle());
        if (step) {
            notice.set(V12NativePage.Glyph.LOCK, V12NativePage.Tone.NEUTRAL, "IMSc sign-in", stored());
        } else {
            notice.set(V12NativePage.Glyph.MAIL, connected ? V12NativePage.Tone.SUCCESS : V12NativePage.Tone.NEUTRAL,
                state.substring(0, state.length() - 1), ready ? INDEX : "");
        }
        if (!busy) V12NativePage.say(status, "");
        connectRow.setEnabled(ready && !busy);
        updateRow.setEnabled(ready && !busy);
        review.setEnabled(connected && !busy);
        if (!connected) confirm(false);
        loginView.setVisibility(step ? View.VISIBLE : View.GONE);
        off.setVisibility(part == Part.OFF ? View.VISIBLE : View.GONE);
        for (View view : connectedViews) view.setVisibility(part == Part.CONNECTED ? View.VISIBLE : View.GONE);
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
        if (loginUser != null) loginUser.getText().clear();
        if (loginSecret != null) loginSecret.getText().clear();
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
        if (page != null) {
            showLogin(true);
            return;
        }
        LinearLayout fields = new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        EditText username = loginField("IMSc username", USER);
        EditText password = loginField("IMSc password", SECRET);
        fields.addView(username);
        fields.addView(password);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Connect IMSc mail")
            .setMessage(stored())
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

    private String stored() {
        return "Your login is stored on this phone and used with " + server.hostname() + ".";
    }

    private EditText loginField(String hint, int type) {
        EditText field = secure(new EditText(this), type);
        field.setHint(hint);
        return field;
    }

    /** A login field (the dialog's and the v12 page's): kept out of autofill, saved state and keyboard learning. */
    private static EditText secure(EditText field, int type) {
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

    /** The system Back from Android 13, while the login step shows. */
    @TargetApi(33)
    private static final class LoginBack {
        static Object register(Activity activity, Runnable back) {
            OnBackInvokedCallback callback = back::run;
            activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                callback);
            return callback;
        }

        static void unregister(Activity activity, Object callback) {
            activity.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) callback);
        }
    }

    @FunctionalInterface
    private interface Work {
        void run() throws IOException, MessagingException, GeneralSecurityException;
    }
}
