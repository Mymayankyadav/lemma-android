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

import io.github.mymayankyadav.lemma.browser.session.SetupDrawerPolicy.Departure;
import io.github.mymayankyadav.lemma.browser.session.V12PaneLook.Role;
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
    private final V12PaneLook look;
    private LinearLayout setup;
    private TextView setupNotice;
    private View pageSelection;
    private java.util.concurrent.CompletableFuture<Boolean> knownChat;
    private Runnable companionFinished;
    private boolean resumed;
    private boolean minimised;
    private boolean topResumed = Build.VERSION.SDK_INT < 29;
    private boolean addedKeepOn;
    private boolean closed;
    // A32: the kit's v12 look. launchShown is the state the Watch and Drive buttons show in either look.
    private boolean v12;
    private boolean line;
    private boolean sessionSurface;
    private boolean canResume;
    private boolean canStop;
    private boolean launchShown = true;
    private boolean launchReported = true;
    private boolean notificationsUnavailable;
    private boolean raised;
    private Runnable launchChanged;
    public interface TaskChoice {
        String title();
        boolean select(Setup selection);
    }
    private java.util.function.Supplier<TaskChoice> taskChoice = () -> null;
    private java.util.function.BooleanSupplier taskPrompt = () -> false;

    public void taskHost(java.util.function.Supplier<TaskChoice> choice, java.util.function.BooleanSupplier prompt) {
        taskChoice = choice;
        taskPrompt = prompt;
    }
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
        look = new V12PaneLook(activity);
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
        status = look.role(new TextView(activity), Role.STATUS);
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
        // A32: in the v12 look Give back to Claude is the filled accent button and Stop a tonal button.
        look.role(actions, Role.ROW);
        look.role(resume, Role.PRIMARY);
        look.role(stop, Role.TONAL);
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
        if (!resumed) leftBrowser(Departure.ACTIVITY_PAUSED);
    }

    /** The Activity forwards onTopResumedActivityChanged on Android 10 and later. */
    public void setTopResumed(boolean value) {
        topResumed = value;
        if (!value) leftBrowser(Departure.NOT_TOP_RESUMED);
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
        if (gateway.siteAccessAuthenticating() || (foregroundForPicker() && taskPrompt.getAsBoolean())) {
            main.postDelayed(promptFocusRecheck, PROMPT_FOCUS_RECHECK_MS);
        } else {
            leftBrowser(Departure.WINDOW_FOCUS_LOST);
        }
    }

    public void enteredPictureInPicture() {
        leftBrowser(Departure.PICTURE_IN_PICTURE);
    }

    @Override public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        if (!visible && host != null) leftBrowser(Departure.VISIBILITY_LOST);
    }

    @Override protected void onDetachedFromWindow() {
        leftBrowser(Departure.DETACHED);
        super.onDetachedFromWindow();
    }

    private void leftBrowser(Departure departure) {
        main.removeCallbacks(promptFocusRecheck);
        if (!closed && TrustedBrowserPrompt.ownsFocus(activity)) {
            // This preserves the already-running step only. mayRoute, Start, Give back and
            // attachment approval still require visibleAndUnlocked in this Activity.
            main.postDelayed(promptFocusRecheck, PROMPT_FOCUS_RECHECK_MS);
            return;
        }
        // A34: the session pauses on every departure; the setup form (and the task typed into it) goes only when the
        // owner really left, not when the keyboard took the window's focus for a moment.
        if (pageSelection == null && SetupDrawerPolicy.dismissesSetup(departure)) dismissSetup();
        host.pause(Pause.BACKGROUND);
    }

    /** Close the foreground gate synchronously, before the first frame or the Android activity handoff. */
    public UUID minimise() {
        minimised = true;
        main.removeCallbacks(promptFocusRecheck);
        host.pause(Pause.MINIMISED);
        // A permission sheet may already have paused the same session before the owner chose this action.
        var pending = host.pendingSession();
        if (pending != null) {
            resume.setText("Carry on");
            status.setText("Claude is paused. Nothing happened meanwhile.");
            drawSession();
        }
        return pending;
    }

    public boolean hasSession() { return host.pendingSession() != null; }

    public boolean waitingForOwner() { return taskPrompt.getAsBoolean() || attachApprovalShowing(); }

    private boolean attachApprovalShowing() { return share.getVisibility() == VISIBLE && share.getChildCount() > 0; }

    public boolean waitingFor(UUID id) { return minimised && id != null && id.equals(host.pendingSession()); }

    public void returned() { minimised = false; drawSession(); changed(); }

    public void ownerTookOver() {
        main.removeCallbacks(promptFocusRecheck);
        if (pageSelection == null) dismissSetup();
        host.pause(Pause.TAKE_OVER);
    }

    /** The Kit calls this only for the owner's Keep here gesture on a Personal tab. */
    public boolean startCompanionWatch(Setup selection, Runnable finished) {
        if (selection.mode() != Mode.WATCH || selection.request() != null || setup != null
                || companionFinished != null || !launchShown || !visibleAndUnlocked()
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
        notificationsUnavailable = !available;
        showNotifications();
        changed();
    }

    /** A32: the Activity passes the kit's v12 look. With it on the pane has no buttons and takes no space at rest. */
    public void setV12Look(boolean on) { setLook(on, false); }

    public void setLook(boolean on, boolean lineRequested) {
        boolean next = on && lineRequested;
        if (v12 == on && line == next) return;
        v12 = on;
        line = next;
        look.setLine(line);
        if (on && launchShown && status.getVisibility() == VISIBLE) {
            // A line left by an ended session in the earlier look: nothing stays on screen at rest.
            status.setText("");
            status.setVisibility(GONE);
        }
        showLaunch(launchShown);
        showNotifications();
        look.apply(this, on);
        drawSession();
        look.surface(this, v12 && holdsContent());
        changed();
    }

    /** A32: the Menu's Watch with Claude and Let Claude drive rows open the same setup as the pane's buttons. */
    public void startSetup(Mode mode) {
        setup(mode, null);
    }

    /** A32: true while a tap on Watch with Claude or Let Claude drive would open setup. */
    public boolean launchAvailable() {
        return launchShown && setup == null && !closed;
    }

    /** A32: runs on the activity thread whenever {@link #launchAvailable()} changes. */
    public void setOnLaunchChanged(Runnable listener) {
        launchChanged = listener;
    }

    private void showNotifications() {
        notifications.setVisibility(notificationsUnavailable && !v12 ? VISIBLE : GONE);
        if (setupNotice != null) setupNotice.setVisibility(notificationsUnavailable && v12 ? VISIBLE : GONE);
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
        var client = look.role(new TextView(activity), Role.BODY);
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

    public boolean foregroundForPicker() {
        var keyguard = activity.getSystemService(KeyguardManager.class);
        var power = activity.getSystemService(PowerManager.class);
        return !closed && !minimised && resumed && topResumed && !activity.isInPictureInPictureMode() && !activity.isFinishing()
                && isShown() && isAttachedToWindow() && getWindowVisibility() == View.VISIBLE
                && keyguard != null && !keyguard.isKeyguardLocked() && !keyguard.isDeviceLocked()
                && power != null && power.isInteractive();
    }

    private void setup(Mode mode, AccessRequest request) {
        if (!visibleAndUnlocked() || setup != null || !launchShown) return;
        var form = setupForm(mode == Mode.DRIVE ? "Let Claude drive" : "Watch with Claude");
        var client = look.role(new TextView(activity), Role.MUTED);
        client.setText(request == null ? "Attach a chat after starting" : request.label());
        form.addView(client);
        var pageNotice = look.role(new TextView(activity), Role.MUTED);
        pageNotice.setText("Start opens the selected page again in a session tab. Your personal tabs return when you stop.");
        form.addView(pageNotice);
        var task = look.role(new EditText(activity), Role.FIELD);
        task.setHint("Task");
        task.setFilters(new InputFilter[] { new InputFilter.LengthFilter(200) });
        if (request != null) task.setText(request.task());
        form.addView(task);
        var group = mode == Mode.DRIVE ? taskChoice.get() : null;
        var useTask = look.role(new CheckBox(activity), Role.CHOICE);
        if (group != null) {
            useTask.setText("Use Drive task · " + group.title());
            useTask.setSaveEnabled(false);
            form.addView(useTask);
        }
        var presetLabel = look.role(new TextView(activity), Role.LABEL);
        presetLabel.setText("Rules preset");
        form.addView(presetLabel);
        var presets = new RadioGroup(activity);
        presets.setOrientation(VERTICAL);
        for (int index = 0; index < PRESETS.length; index++) {
            var option = look.role(new RadioButton(activity), Role.CHOICE);
            option.setId(View.generateViewId());
            option.setText(PRESET_LABELS[index]);
            option.setTag(PRESETS[index]);
            presets.addView(option);
            if (index == 0) presets.check(option.getId());
        }
        form.addView(presets);
        var duration = look.role(new TextView(activity), Role.BODY);
        duration.setText("15 minutes");
        form.addView(duration);
        var history = look.role(new CheckBox(activity), Role.CHOICE);
        history.setText("Allow history search");
        form.addView(history);
        // A32: in the v12 look the notifications line belongs to this form, shown only when they are unavailable.
        var notice = look.role(new TextView(activity), Role.MUTED);
        notice.setText(notifications.getText());
        form.addView(notice);
        setupNotice = notice;
        showNotifications();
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
            if (group != null && useTask.isChecked() && !group.select(selection)) {
                task.setError("That Drive task is no longer available");
                return;
            }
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
        var actions = look.role(new LinearLayout(activity), Role.ROW);
        actions.addView(look.role(button("Cancel", this::dismissSetup), Role.OUTLINE));
        actions.addView(look.role(button("Continue setup", () -> {
            if (pageSelection != chooser || !visibleAndUnlocked() || !requestAvailable(request)) return;
            if (!hasStartPage.getAsBoolean()) return;
            clearPageSelection();
            form.setVisibility(VISIBLE);
            changed();
        }), Role.PRIMARY));
        chooser.addView(actions);
        // The retained draft carries no consent. The owner must return and tap Start.
        pageSelection = chooser;
        form.setVisibility(GONE);
        showLaunch(false);
        addView(chooser);
        if (v12) look.apply(chooser, true);
        changed();
    }

    private void clearPageSelection() {
        if (pageSelection == null) return;
        removeView(pageSelection);
        pageSelection = null;
        showLaunch(true);
    }

    private LinearLayout setupForm(String title) {
        var form = look.role(new LinearLayout(activity), Role.FORM);
        form.setOrientation(VERTICAL);
        int padding = Math.round(16 * getResources().getDisplayMetrics().density);
        form.setPadding(padding, padding, padding, padding);
        var heading = look.role(new TextView(activity), Role.HEADING);
        heading.setText(title);
        heading.setTextSize(18);
        form.addView(heading);
        return form;
    }

    private void showSetup(LinearLayout form, String cancel, String confirm, Runnable onConfirm) {
        var actions = look.role(new LinearLayout(activity), Role.ROW);
        actions.addView(look.role(button(cancel, this::dismissSetup), Role.OUTLINE));
        actions.addView(look.role(button(confirm, () -> {
            if (setup == form && form.isShown() && visibleAndUnlocked()) onConfirm.run();
        }), Role.PRIMARY));
        form.addView(actions);
        // A confirmation is only accepted in the visible, unlocked browser's window.
        setup = form;
        addView(form);
        if (v12) look.apply(form, true);
        changed();
    }

    private void dismissSetup() {
        var pending = knownChat;
        knownChat = null;
        if (pending != null) pending.complete(false);
        clearPageSelection();
        var form = setup;
        setup = null;
        setupNotice = null;
        if (form != null) removeView(form);
        changed();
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
        if (line == null) {
            changed();
            return;
        }
        var text = look.role(new TextView(activity), Role.BODY);
        text.setText(line.line());
        share.addView(text);
        var buttons = look.role(new LinearLayout(activity), Role.ROW);
        buttons.addView(look.role(button("Open Claude", () -> {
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
        }), Role.TONAL));
        buttons.addView(look.role(button("Copy", () -> {
            if (!host.mayShare(line)) return;
            var clipboard = activity.getSystemService(ClipboardManager.class);
            if (clipboard == null) return;
            var clip = ClipData.newPlainText("Lemma attach line", line.line());
            var extras = new PersistableBundle();
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(extras);
            clipboard.setPrimaryClip(clip);
        }), Role.OUTLINE));
        share.addView(buttons);
        if (v12) look.apply(share, true);
        changed();
    }

    @Override public void attachApproval(boolean approved) {
        Toast.makeText(activity, approved ? "Chat approved" : "This request could not be approved",
                Toast.LENGTH_SHORT).show();
    }

    @Override public void paused(Pause reason) {
        boolean ended = reason == Pause.EXPIRED;
        if (ended) finishCompanion();
        resume.setText("Give back to Claude");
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
        if (v12 && launch && !text.isEmpty()) {
            // A32: in the v12 look nothing stays on screen at rest, so an ended or failed session is a toast.
            if (foregroundForPicker()) Toast.makeText(activity, text, Toast.LENGTH_SHORT).show();
            text = "";
        }
        if (launch) sessionSurface = false;
        status.setText(text);
        this.canResume = canResume;
        this.canStop = canStop;
        showLaunch(launch);
        drawSession();
        changed();
    }

    /** Only a live kit surface with its own Stop can take over the actions.
     * The pane itself stays attached for the foreground and unlock checks. */
    public void sessionSurface(boolean ready) {
        sessionSurface = ready;
        drawSession();
        changed();
    }

    private void drawSession() {
        boolean owns = line && sessionSurface && !launchShown && !minimised;
        status.setVisibility(owns || status.getText().length() == 0 ? GONE : VISIBLE);
        resume.setVisibility(canResume && !owns ? VISIBLE : GONE);
        stop.setVisibility(canStop && !owns ? VISIBLE : GONE);
    }

    private void showLaunch(boolean shown) {
        launchShown = shown;
        controls.setVisibility(shown && !v12 ? VISIBLE : GONE);
    }

    /** A32: keeps the v12 sheet in step with what the pane holds and tells the Activity when launch changes. */
    private void changed() {
        boolean holds = v12 && holdsContent();
        if (holds != raised) {
            raised = holds;
            look.surface(this, holds);
        }
        boolean available = launchAvailable();
        if (available == launchReported) return;
        launchReported = available;
        if (launchChanged != null) launchChanged.run();
    }

    private boolean holdsContent() {
        for (int index = 0; index < getChildCount(); index++) {
            if (shows(getChildAt(index))) return true;
        }
        return false;
    }

    private static boolean shows(View view) {
        if (view.getVisibility() != VISIBLE) return false;
        if (!(view instanceof android.view.ViewGroup group)) return true;
        for (int index = 0; index < group.getChildCount(); index++) {
            if (shows(group.getChildAt(index))) return true;
        }
        return false;
    }

    private Button button(String title, Runnable click) {
        Button button = new Button(activity);
        button.setText(title);
        button.setAllCaps(false);
        button.setOnClickListener(ignored -> click.run());
        return button;
    }
}
