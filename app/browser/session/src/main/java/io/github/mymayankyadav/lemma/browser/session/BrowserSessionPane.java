package io.github.mymayankyadav.lemma.browser.session;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.PowerManager;
import android.text.InputFilter;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.AccessRequest;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode;
import static io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.*;

/** Native setup and attachment controls for the Activity that owns the Kit surface. */
public final class BrowserSessionPane extends LinearLayout implements Surface, AutoCloseable {
    private static final String NEEDS_UPDATE = "Watch and Drive need a Lemma update";
    private static final long PROMPT_FOCUS_RECHECK_MS = 50;
    private static final String[] PRESET_LABELS = {"Research", "Shopping", "Errands", "Custom"};
    private static final String[] PRESETS = {"research", "shopping", "errands", "custom"};
    private final Activity activity;
    private final BrowserSessionHost host;
    private final Gateway gateway;
    private final BooleanSupplier hasStartPage;
    private final Runnable unregisterPromptForeground;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable promptFocusRecheck = this::recheckPromptFocus;
    private final TextView status;
    private final TextView notifications;
    private final LinearLayout controls;
    private final LinearLayout share;
    private final Button resume;
    private final Button stop;
    private LinearLayout setup;
    private View pageSelection;
    private java.util.concurrent.CompletableFuture<Boolean> knownChat;
    private Runnable companionFinished;
    private boolean resumed;
    private boolean topResumed = Build.VERSION.SDK_INT < 29;
    private boolean addedKeepOn;
    private boolean closed;
    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                main.removeCallbacks(promptFocusRecheck);
                dismissSetup();
                host.pause(Pause.LOCKED);
            }
        }
    };

    public BrowserSessionPane(Activity activity, Gateway gateway, Kit kit, BooleanSupplier hasStartPage) {
        super(activity);
        this.activity = activity;
        this.gateway = gateway;
        this.hasStartPage = hasStartPage;
        gateway.bindSiteAccessOwner(this::visibleAndUnlocked);
        setOrientation(VERTICAL);
        Clock clock = Clock.systemUTC();
        host = new BrowserSessionHost(gateway, this, kit, new ApprovalStore(clock), clock, main::post,
                (delay, run) -> {
                    main.postDelayed(run, delay);
                    return () -> main.removeCallbacks(run);
                });
        controls = new LinearLayout(activity);
        controls.addView(button("Watch with Claude", () -> setup(Mode.WATCH, null)));
        controls.addView(button("Let Claude drive", () -> setup(Mode.DRIVE, null)));
        addView(controls);
        status = new TextView(activity);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        addView(status);
        notifications = new TextView(activity);
        notifications.setText("Notifications are unavailable in this build. You can still start here.");
        notifications.setVisibility(GONE);
        addView(notifications);
        share = new LinearLayout(activity);
        share.setOrientation(VERTICAL);
        addView(share);
        LinearLayout actions = new LinearLayout(activity);
        resume = button("Give back to Claude", host::resume);
        stop = button("Stop", () -> OwnerPaymentSignals.stop(activity, host::stop));
        actions.addView(resume);
        actions.addView(stop);
        addView(actions);
        setState("", true, false, false);
        unregisterPromptForeground = TrustedBrowserPrompt.registerForeground(activity, this::foregroundForPicker);
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(screen, new IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED);
        } else {
            activity.registerReceiver(screen, new IntentFilter(Intent.ACTION_SCREEN_OFF));
        }
    }

    /** The Activity calls this for its own lifecycle, never for another app window. */
    public void setResumed(boolean value) {
        resumed = value;
        if (!resumed) leftBrowser();
    }

    /** The Activity forwards onTopResumedActivityChanged on Android 10 and later. */
    public void setTopResumed(boolean value) {
        topResumed = value;
        if (!value) leftBrowser();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (host == null) return;
        if (focused) main.removeCallbacks(promptFocusRecheck);
        else recheckPromptFocus();
    }

    private void recheckPromptFocus() {
        main.removeCallbacks(promptFocusRecheck);
        if (closed || visibleAndUnlocked()) return;
        if (gateway.siteAccessAuthenticating()) {
            main.postDelayed(promptFocusRecheck, PROMPT_FOCUS_RECHECK_MS);
        } else {
            leftBrowser();
        }
    }

    public void enteredPictureInPicture() {
        leftBrowser();
    }

    @Override public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        if (!visible && host != null) leftBrowser();
    }

    @Override protected void onDetachedFromWindow() {
        leftBrowser();
        super.onDetachedFromWindow();
    }

    private void leftBrowser() {
        main.removeCallbacks(promptFocusRecheck);
        if (!closed && TrustedBrowserPrompt.ownsFocus(activity)) {
            // This preserves the already-running step only. mayRoute, Start, Give back and
            // attachment approval still require visibleAndUnlocked in this Activity.
            main.postDelayed(promptFocusRecheck, PROMPT_FOCUS_RECHECK_MS);
            return;
        }
        if (pageSelection == null) dismissSetup();
        host.pause(Pause.BACKGROUND);
    }

    public void ownerTookOver() {
        main.removeCallbacks(promptFocusRecheck);
        if (pageSelection == null) dismissSetup();
        host.pause(Pause.TAKE_OVER);
    }

    /** The Kit calls this only for the owner's Keep here gesture on a Personal tab. */
    public boolean startCompanionWatch(Setup selection, Runnable finished) {
        if (selection.mode() != Mode.WATCH || selection.request() != null || setup != null
                || companionFinished != null || controls.getVisibility() != VISIBLE || !visibleAndUnlocked()
                || !hasStartPage.getAsBoolean()) return false;
        companionFinished = finished;
        host.start(selection);
        return true;
    }

    public java.util.concurrent.CompletableFuture<Boolean> confirmKnownChat() {
        var result = new java.util.concurrent.CompletableFuture<Boolean>();
        if (companionFinished == null || !visibleAndUnlocked() || setup != null) {
            result.complete(false);
        } else {
            knownChat = result;
            var form = setupForm("Allow this chat to watch this tab?");
            showSetup(form, "Not now", "Allow", () -> {
                knownChat = null;
                dismissSetup();
                result.complete(true);
            });
        }
        return result;
    }

    private void finishCompanion() {
        var finished = companionFinished;
        companionFinished = null;
        if (finished != null) {
            dismissSetup();
            finished.run();
        }
    }

    public void resumeSession() { host.resume(); }

    public void stopSession() {
        main.removeCallbacks(promptFocusRecheck);
        dismissSetup();
        host.stop();
    }

    public void sessionEnded() {
        main.removeCallbacks(promptFocusRecheck);
        dismissSetup();
        host.pause(Pause.EXPIRED);
    }

    public void setNotificationsAvailable(boolean available) {
        notifications.setVisibility(available ? GONE : VISIBLE);
    }

    public void guardReady() {
        setState("Confirm the session on this phone", false, false, true);
    }

    public void requestUnavailable(Throwable error) {
        Toast.makeText(activity, BrowserSessionHost.updateRequired(error) ? NEEDS_UPDATE : "This request is unavailable",
                Toast.LENGTH_SHORT).show();
    }

    public void request(AccessRequest request) {
        if (request.mode() == Mode.LOOKUP || !visibleAndUnlocked()) return;
        if ("chat_start".equals(request.flow())) {
            setup(request.mode(), request);
            return;
        }
        if (!"attach".equals(request.flow())) return;
        if (!host.requestAttach(request)) {
            Toast.makeText(activity, "This attach request is unavailable.", Toast.LENGTH_SHORT).show();
        } else if (!host.mayApproveAttach(request)) {
            Toast.makeText(activity, "Resume the session to review this chat.", Toast.LENGTH_SHORT).show();
        }
    }

    @Override public void reviewAttach(AccessRequest request) {
        if (!host.mayApproveAttach(request) || setup != null) return;
        var form = setupForm("Allow this chat to attach?");
        var client = new TextView(activity);
        client.setText(request.label());
        form.addView(client);
        showSetup(form, "Not now", "Allow", () -> {
            dismissSetup();
            host.approveAttach(request);
        });
    }

    @Override public boolean visibleAndUnlocked() {
        return hasWindowFocus() && foregroundForPicker();
    }

    private boolean foregroundForPicker() {
        var keyguard = activity.getSystemService(KeyguardManager.class);
        var power = activity.getSystemService(PowerManager.class);
        return !closed && resumed && topResumed && !activity.isInPictureInPictureMode() && !activity.isFinishing()
                && isShown() && isAttachedToWindow() && getWindowVisibility() == View.VISIBLE
                && keyguard != null && !keyguard.isKeyguardLocked() && !keyguard.isDeviceLocked()
                && power != null && power.isInteractive();
    }

    private void setup(Mode mode, AccessRequest request) {
        if (!visibleAndUnlocked() || setup != null || controls.getVisibility() != VISIBLE) return;
        var form = setupForm(mode == Mode.DRIVE ? "Let Claude drive" : "Watch with Claude");
        var client = new TextView(activity);
        client.setText(request == null ? "Attach a chat after starting" : request.label());
        form.addView(client);
        var pageNotice = new TextView(activity);
        pageNotice.setText("Start opens the selected page again in a session tab. Your personal tabs return when you stop.");
        form.addView(pageNotice);
        var task = new EditText(activity);
        task.setHint("Task");
        task.setFilters(new InputFilter[] { new InputFilter.LengthFilter(200) });
        if (request != null) task.setText(request.task());
        form.addView(task);
        var presetLabel = new TextView(activity);
        presetLabel.setText("Rules preset");
        form.addView(presetLabel);
        var presets = new RadioGroup(activity);
        presets.setOrientation(VERTICAL);
        for (int index = 0; index < PRESETS.length; index++) {
            var option = new RadioButton(activity);
            option.setId(View.generateViewId());
            option.setText(PRESET_LABELS[index]);
            option.setTag(PRESETS[index]);
            presets.addView(option);
            if (index == 0) presets.check(option.getId());
        }
        form.addView(presets);
        var duration = new TextView(activity);
        duration.setText("15 minutes");
        form.addView(duration);
        var history = new CheckBox(activity);
        history.setText("Allow history search");
        form.addView(history);
        showSetup(form, "Cancel", "Start", () -> {
            if (!requestAvailable(request)) return;
            if (!hasStartPage.getAsBoolean()) {
                choosePage(form, request);
                return;
            }
            if (task.getText().toString().trim().isEmpty()) {
                task.setError("Enter a task");
                return;
            }
            UUID requestId = request == null ? null : request.id();
            UUID clientId = request == null ? null : request.client();
            View preset = presets.findViewById(presets.getCheckedRadioButtonId());
            var selection = new Setup(mode, requestId, clientId, task.getText().toString(),
                    (String) preset.getTag(), history.isChecked());
            dismissSetup();
            host.start(selection);
        });
    }

    private boolean requestAvailable(AccessRequest request) {
        if (request == null || Instant.now().isBefore(request.expires())) return true;
        dismissSetup();
        requestUnavailable(null);
        return false;
    }

    private void choosePage(LinearLayout form, AccessRequest request) {
        var chooser = setupForm("Open an HTTPS page in this browser");
        var actions = new LinearLayout(activity);
        actions.addView(button("Cancel", this::dismissSetup));
        actions.addView(button("Continue setup", () -> {
            if (pageSelection != chooser || !visibleAndUnlocked() || !requestAvailable(request)) return;
            if (!hasStartPage.getAsBoolean()) return;
            clearPageSelection();
            form.setVisibility(VISIBLE);
        }));
        chooser.addView(actions);
        // The retained draft carries no consent. The owner must return and tap Start.
        pageSelection = chooser;
        form.setVisibility(GONE);
        controls.setVisibility(GONE);
        addView(chooser);
    }

    private void clearPageSelection() {
        if (pageSelection == null) return;
        removeView(pageSelection);
        pageSelection = null;
        controls.setVisibility(VISIBLE);
    }

    private LinearLayout setupForm(String title) {
        var form = new LinearLayout(activity);
        form.setOrientation(VERTICAL);
        int padding = Math.round(16 * getResources().getDisplayMetrics().density);
        form.setPadding(padding, padding, padding, padding);
        var heading = new TextView(activity);
        heading.setText(title);
        heading.setTextSize(18);
        form.addView(heading);
        return form;
    }

    private void showSetup(LinearLayout form, String cancel, String confirm, Runnable onConfirm) {
        var actions = new LinearLayout(activity);
        actions.addView(button(cancel, this::dismissSetup));
        actions.addView(button(confirm, () -> {
            if (setup == form && form.isShown() && visibleAndUnlocked()) onConfirm.run();
        }));
        form.addView(actions);
        // A confirmation is only accepted in the visible, unlocked browser's window.
        setup = form;
        addView(form);
    }

    private void dismissSetup() {
        var pending = knownChat;
        knownChat = null;
        if (pending != null) pending.complete(false);
        clearPageSelection();
        var form = setup;
        setup = null;
        if (form != null) removeView(form);
    }

    @Override public void prepare(Setup selection) { setState("Starting session…", false, false, true); }

    @Override public void active(Mode mode) {
        setState(mode == Mode.DRIVE ? "Claude is driving" : "Claude is watching", false,
                false, true);
    }

    @Override public void keepScreenOn(boolean on) {
        int flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
        if (on && (activity.getWindow().getAttributes().flags & flag) == 0) {
            activity.getWindow().addFlags(flag);
            addedKeepOn = true;
        } else if (!on && addedKeepOn) {
            activity.getWindow().clearFlags(flag);
            addedKeepOn = false;
        }
    }

    @Override public void attach(Attach line) {
        share.removeAllViews();
        if (line == null) return;
        var text = new TextView(activity);
        text.setText(line.line());
        share.addView(text);
        var buttons = new LinearLayout(activity);
        buttons.addView(button("Open Claude", () -> {
            if (!host.mayShare(line)) return;
            try {
                var link = new Intent(Intent.ACTION_VIEW, Uri.parse(line.claudeLink().toASCIIString()))
                        .addCategory(Intent.CATEGORY_BROWSABLE);
                var ownBrowser = new ComponentName(activity, activity.getClass());
                activity.startActivity(Intent.createChooser(link, null)
                        .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, new ComponentName[] {ownBrowser}));
            } catch (ActivityNotFoundException unavailable) {
                status.setText("Claude could not be opened. Copy the line to paste it into a chat.");
            }
        }));
        buttons.addView(button("Copy", () -> {
            if (!host.mayShare(line)) return;
            var clipboard = activity.getSystemService(ClipboardManager.class);
            if (clipboard == null) return;
            var clip = ClipData.newPlainText("Lemma attach line", line.line());
            var extras = new PersistableBundle();
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(extras);
            clipboard.setPrimaryClip(clip);
        }));
        share.addView(buttons);
    }

    @Override public void attachApproval(boolean approved) {
        Toast.makeText(activity, approved ? "Chat approved" : "This request could not be approved",
                Toast.LENGTH_SHORT).show();
    }

    @Override public void paused(Pause reason) {
        boolean ended = reason == Pause.EXPIRED;
        if (ended) finishCompanion();
        setState(ended ? "Session ended" : "You are driving", ended, !ended, !ended);
    }

    @Override public void unavailable(boolean canResume) {
        if (!canResume) finishCompanion();
        setState("This session is unavailable", !canResume, canResume, canResume);
    }

    @Override public void needsUpdate(boolean canResume) {
        if (!canResume) finishCompanion();
        setState(NEEDS_UPDATE, !canResume, canResume, canResume);
    }

    @Override public void attachNeedsUpdate() {
        Toast.makeText(activity, NEEDS_UPDATE, Toast.LENGTH_SHORT).show();
    }

    @Override public void idle() { finishCompanion(); setState("", true, false, false); }

    @Override public void close() {
        if (closed) return;
        closed = true;
        unregisterPromptForeground.run();
        main.removeCallbacks(promptFocusRecheck);
        dismissSetup();
        host.close();
        activity.unregisterReceiver(screen);
    }

    private void setState(String text, boolean launch, boolean canResume, boolean canStop) {
        status.setText(text);
        status.setVisibility(text.isEmpty() ? GONE : VISIBLE);
        controls.setVisibility(launch ? VISIBLE : GONE);
        resume.setVisibility(canResume ? VISIBLE : GONE);
        stop.setVisibility(canStop ? VISIBLE : GONE);
    }

    private Button button(String title, Runnable click) {
        Button button = new Button(activity);
        button.setText(title);
        button.setAllCaps(false);
        button.setOnClickListener(ignored -> click.run());
        return button;
    }
}
