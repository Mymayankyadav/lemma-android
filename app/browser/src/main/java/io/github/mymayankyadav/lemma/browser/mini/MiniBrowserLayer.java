package io.github.mymayankyadav.lemma.browser.mini;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.webkit.WebView;
import android.widget.PopupMenu;
import io.github.mymayankyadav.lemma.browser.R;
import java.lang.ref.WeakReference;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

/** An in-app sibling of the Capacitor WebView. All operations run on the owning Activity's UI thread. */
public final class MiniBrowserLayer implements AutoCloseable, MiniBrowserKit.Host {
    static final String SETTINGS = "lemma.mini_browser";
    private static final String RESTORE = "restore";
    private static final String MEMBERSHIP = "membership";
    private static final long OPTIONS_TAP_TIMEOUT_MS = 1_000;
    private static final WeakHashMap<Activity, WeakReference<MiniBrowserLayer>> INSTALLED = new WeakHashMap<>();
    private static final Pattern TUTOR_ROUTE = Pattern.compile("/p/[^/]+(?:/cp/[^/]+)?/tutor/*", Pattern.CASE_INSENSITIVE);
    private static final String FOCUS_TUTOR = """
            (expected => {
              if (window !== window.top || location.origin !== 'https://localhost' || location.href !== expected) return;
              const fields = document.querySelectorAll('.keyboard-composer form.composer textarea:not(:disabled):not([readonly]),' +
                  '.keyboard-composer form.composer [contenteditable="true"][role="textbox"]');
              for (const field of fields) {
                if (field.closest('[hidden],[inert]') || !field.getClientRects().length ||
                    getComputedStyle(field).visibility !== 'visible') continue;
                field.focus();
                return;
              }
            })
            """;

    private final Activity activity;
    private final WebView webView;
    private final ViewGroup originalParent;
    private final ViewGroup.LayoutParams originalParams;
    private final SharedPreferences settings;
    private final MiniBrowserWorkspace workspace;
    private final WorkspaceBrowserSafety safety;
    private final MiniBrowserHostState hostState = new MiniBrowserHostState();
    private final MiniOwnerActionGate ownerAction = new MiniOwnerActionGate();
    private final Runnable dispatchPendingAction = this::performPendingAction;
    private final Runnable expirePendingAction = this::cancelPendingAction;
    private final ViewTreeObserver.OnPreDrawListener verifyDocument;
    private final BroadcastReceiver screenChanges = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            setPhoneLocked(Intent.ACTION_SCREEN_OFF.equals(intent.getAction()) || phoneIsLocked());
        }
    };

    private MiniBrowserKit kit;
    private MiniBrowserKit.Snapshot snapshot;
    private Consumer<JSONObject> stateListener;
    private Consumer<String> contextReadyListener;
    private PopupMenu options;
    private boolean kitMenuOpen;
    private long kitMenuGeneration;
    private MenuContext optionsContext;
    private PendingAction pendingAction;
    private String lastEvent;
    private String lastWorkspaceLayout;
    private String savedMembership;
    private boolean restoring;
    private boolean restoreEnabled;
    private boolean wide;
    private boolean workspaceKeyboard;
    private boolean closed;

    private record MenuContext(MiniBrowserHostState.Page page, String selection) {}

    private record ActionTarget(String tabId, String pageUrl, String workspaceUrl, long workspaceDocument) {}

    private record PendingAction(int action, ActionTarget target, MenuContext context) {}

    public static MiniBrowserLayer install(Activity activity, WebView webView, boolean enabled) {
        return install(activity, webView, enabled, WorkspaceBrowserSafety::isWorkspaceUrl);
    }

    public static MiniBrowserLayer install(Activity activity, WebView webView, boolean enabled,
                                           Predicate<String> trustedWorkspaceUrl) {
        if (!enabled || webView == null || !(webView.getParent() instanceof ViewGroup parent)) return null;
        MiniBrowserLayer existing = find(activity);
        if (existing != null) return existing;
        var layer = new MiniBrowserLayer(activity, webView, parent, trustedWorkspaceUrl);
        layer.kit = MiniBrowserKitAdapter.create(activity, layer);
        if (layer.kit == null) return null;
        layer.mount();
        INSTALLED.put(activity, new WeakReference<>(layer));
        return layer;
    }

    public static MiniBrowserLayer find(Activity activity) {
        var reference = INSTALLED.get(activity);
        return reference == null ? null : reference.get();
    }

    private MiniBrowserLayer(Activity activity, WebView webView, ViewGroup parent, Predicate<String> trustedWorkspaceUrl) {
        this.activity = activity;
        this.webView = webView;
        this.originalParent = parent;
        this.originalParams = webView.getLayoutParams();
        settings = activity.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE);
        restoreEnabled = settings.getBoolean(RESTORE, true);
        savedMembership = settings.getString(MEMBERSHIP, "");
        workspace = new MiniBrowserWorkspace(activity, webView, new MiniBrowserWorkspace.Listener() {
            @Override
            public void onWorkspaceGeometry(boolean keyboard, boolean wide) { updateWorkspaceGeometry(keyboard, wide); }

            @Override
            public void onOwnerInput() { MiniBrowserLayer.this.onOwnerInput(); }
        });
        safety = new WorkspaceBrowserSafety(webView, trustedWorkspaceUrl, status -> {
            hostState.setWorkspaceSheet(status.obscured());
            workspace.setCapture(status.capture());
            applyObscuration();
        });
        verifyDocument = () -> {
            safety.verifyDocument();
            return true;
        };
    }

    private void mount() {
        restoring = true;
        try {
            kit.setOwnerFocused(false);
            kit.setAppVisible(false);
            kit.setObscured(true);
            int index = originalParent.indexOfChild(webView);
            originalParent.removeViewAt(index);
            workspace.mount(kit);
            originalParent.addView(workspace, index, originalParams);
            workspace.getViewTreeObserver().addOnPreDrawListener(verifyDocument);
            workspace.options().setOnClickListener(ignored -> showOptions());
            var filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            if (Build.VERSION.SDK_INT >= 33) {
                activity.registerReceiver(screenChanges, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                activity.registerReceiver(screenChanges, filter);
            }
            if (restoreEnabled && !savedMembership.isEmpty()) restoreMembership();
        } finally {
            restoring = false;
        }
        persistMembership();
    }

    private void restoreMembership() {
        var saved = MiniBrowserHostState.Membership.read(savedMembership);
        for (String id : saved.tabs()) kit.restore(id);
        if (saved.selected() != null) kit.select(saved.selected());
    }

    public void onResume() {
        if (closed) return;
        hostState.setResumed(true);
        setPhoneLocked(phoneIsLocked());
        kit.setOwnerFocused(activity.hasWindowFocus() && !hostState.isLocked());
        kit.setAppVisible(!hostState.isPictureInPicture());
        if (!hostState.isLocked() && !hostState.isPictureInPicture()) {
            kit.takeReturnedTab();
            safety.resume();
        }
        emitState(true);
    }

    public void onPause() {
        if (closed) return;
        hostState.setResumed(false);
        cancelPendingAction();
        dismissOptions();
        kit.setOwnerFocused(false);
        kit.setAppVisible(false);
        safety.close();
    }

    public void onStop() {
        if (!closed) persistMembership();
    }

    public void requestWatchAttachment(java.util.UUID request) {
        if (!closed) kit.requestWatchAttachment(request);
    }

    public void onWindowFocusChanged(boolean focused) {
        if (closed) return;
        kit.setOwnerFocused(focused && hostState.isResumed() && !hostState.isLocked());
        if (!focused) {
            // Either native menu can take window focus and hide Gecko's selection toolbar.
            if (options == null && !kitMenuOpen) {
                clearContextConsent();
                cancelPendingAction();
            } else hostState.clearConsent();
        } else {
            setPhoneLocked(phoneIsLocked());
            if (hostState.isResumed()) {
                schedulePendingAction();
                emitState(true);
            }
        }
    }

    public void onUserLeaveHint() {
        if (closed) return;
        clearContextConsent();
        cancelPendingAction();
        kit.onHostUserLeaveHint();
    }

    public void onPictureInPictureModeChanged(boolean enabled) {
        if (closed) return;
        kit.onPictureInPictureModeChanged(enabled);
        onPictureInPictureChanged(enabled);
    }

    public boolean handleKeyEvent(KeyEvent event) {
        if (closed || !hostState.canUseOwnerActions()) return false;
        if (kit.handleKeyEvent(event)) return true;
        if (event.getAction() == KeyEvent.ACTION_DOWN) onOwnerInput();
        return false;
    }

    private RunningLayer running;

    public void setRunningLayer(RunningLayer layer) {
        if (running != null) running.close();
        running = layer;
        workspace.running(layer == null ? null : layer.view());
    }

    public void lineFrame(JSONObject frame) {
        if (!closed && running != null && WorkspaceBrowserSafety.isWorkspaceUrl(webView.getUrl())) running.frame(frame);
    }

    /**
     * lemma-android #46: Back minimises a floating or docked mini browser to its bubble before the app handles
     * Back, the same as Escape on a keyboard. Returns false when there is no window to minimise.
     */
    public boolean handleBack() {
        if (running != null && running.back()) return true;
        if (closed || !backMinimises(snapshot, hostState.isResumed(), hostState.isLocked(),
                hostState.isPictureInPicture())) return false;
        long now = android.os.SystemClock.uptimeMillis();
        return kit.handleKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE, 0));
    }

    static boolean backMinimises(MiniBrowserKit.Snapshot snapshot, boolean resumed, boolean locked, boolean pip) {
        return resumed && !locked && !pip && snapshot != null && !snapshot.closed()
                && snapshot.mode() != MiniBrowserKit.Mode.BUBBLE && snapshot.mode() != MiniBrowserKit.Mode.FULL;
    }

    private void onOwnerInput() {
        if (kit == null || closed) return;
        if (options == null && !kitMenuOpen && pendingAction != null && isWatchAction(pendingAction.action())) cancelPendingAction();
        kit.onOwnerInput();
    }

    private boolean phoneIsLocked() {
        KeyguardManager keyguard = activity.getSystemService(KeyguardManager.class);
        PowerManager power = activity.getSystemService(PowerManager.class);
        return keyguard != null && keyguard.isKeyguardLocked() || power != null && !power.isInteractive();
    }

    private void setPhoneLocked(boolean locked) {
        if (closed || hostState.isLocked() == locked) return;
        hostState.setLocked(locked);
        kit.setPhoneLocked(locked);
        if (locked) {
            cancelPendingAction();
            dismissOptions();
            kit.setOwnerFocused(false);
            safety.close();
            if (!restoreEnabled) kit.closeBrowser();
            persistMembership();
        } else if (hostState.isResumed() && !hostState.isPictureInPicture()) {
            kit.setOwnerFocused(activity.hasWindowFocus());
            safety.resume();
        }
    }

    /** Called before a native sheet is attached and after it is dismissed. */
    public void setWorkspaceObscured(boolean obscured) {
        if (closed) return;
        hostState.setNativeSheet(obscured);
        applyObscuration();
    }

    public void setRestoreEnabled(boolean enabled) {
        if (closed || restoreEnabled == enabled) return;
        restoreEnabled = enabled;
        settings.edit().putBoolean(RESTORE, enabled).apply();
        persistMembership();
    }

    public void clearContextConsent() {
        hostState.clearConsent();
        if (optionsContext != null || kitMenuOpen) dismissOptions();
        else kitMenuGeneration++;
        if (pendingAction != null && pendingAction.context() != null) cancelPendingAction();
    }

    public void setContextReadyListener(Consumer<String> listener) { contextReadyListener = listener; }

    public void setStateListener(Consumer<JSONObject> listener) {
        stateListener = listener;
        emitState(true);
    }

    public String workspaceLayout() {
        return MiniBrowserHostLayout.dockFor(snapshot, hostState.canUseOwnerActions()).cssValue;
    }

    public void peek(JSONObject request, Consumer<JSONObject> reply) {
        var mode = MiniBrowserHostState.requestedMode(request.optString("mode"), wide);
        String address = request.optString("url");
        if (mode == null || address.trim().isEmpty()) { reply.accept(failure("invalid_request")); return; }
        if (!canControlKit(mode)) { reply.accept(failure("unavailable")); return; }
        String tabId = kit.open(address, mode);
        reply.accept(tabId == null ? failure("unavailable") : json("ok", true, "shown", true, "tabId", tabId));
    }

    public void set(JSONObject request, Consumer<JSONObject> reply) {
        var mode = MiniBrowserHostState.requestedMode(request.optString("mode"), wide);
        MiniBrowserKit.Size size = switch (request.optString("size")) {
            case "small" -> MiniBrowserKit.Size.SMALL;
            case "medium" -> MiniBrowserKit.Size.MEDIUM;
            case "large" -> MiniBrowserKit.Size.LARGE;
            default -> null;
        };
        if (mode == null || request.has("size") && size == null) { reply.accept(failure("invalid_request")); return; }
        if (!canControlKit(mode)) { reply.accept(failure("unavailable")); return; }
        reply.accept(kit.show(mode, size) ? json("ok", true) : failure("unavailable"));
    }

    private boolean canControlKit(MiniBrowserKit.Mode mode) {
        if (closed || !hostState.isResumed() || hostState.isLocked() || hostState.isPictureInPicture()) return false;
        return mode != MiniBrowserKit.Mode.FULL || hostState.canUseOwnerActions() && safety.ready();
    }

    public void closeBrowser(Consumer<JSONObject> reply) {
        if (!closed) {
            clearContextConsent();
            cancelPendingAction();
            kit.closeBrowser();
        }
        reply.accept(json("ok", true));
    }

    public void context(Consumer<JSONObject> reply) {
        var context = hostState.consume(shareablePage(), SystemClock.elapsedRealtime());
        if (context == null) {
            reply.accept(failure("consent_required"));
        } else if (context.selection() == null || context.selection().trim().isEmpty()) {
            reply.accept(json("ok", true, "title", context.page().title(), "url", context.page().url()));
        } else {
            reply.accept(json("ok", true, "title", context.page().title(), "url", context.page().url(),
                    "selection", context.selection()));
        }
    }

    @Override
    public void onSnapshot(MiniBrowserKit.Snapshot next) {
        if (closed) return;
        var previous = snapshot;
        snapshot = next;
        if (kitMenuOpen && previous != null && (!Objects.equals(previous.tabId(), next.tabId())
                || !Objects.equals(previous.url(), next.url()) || !previous.loading() && next.loading())) {
            dismissOptions();
        }
        var page = shareablePage();
        hostState.pageChanged(page);
        if (pendingAction != null) {
            if (!pendingAction.target().equals(actionTarget(pendingAction.action()))
                    || pendingAction.context() != null && !pendingAction.context().page().equals(page)) {
                cancelPendingAction();
            } else if (isWatchAction(pendingAction.action())) schedulePendingAction();
        }
        if (optionsContext != null && !optionsContext.page().equals(page)) dismissOptions();
        if (kit == null) return;
        workspace.render(next, hostState.isObscured(), hostState.isPictureInPicture());
        if (next.closed() || next.mode() == MiniBrowserKit.Mode.BUBBLE || next.mode() == MiniBrowserKit.Mode.FULL) {
            dismissOptions();
        }
        if (!restoring) persistMembership();
        emitState(false);
    }

    @Override
    public void focusWorkspace() {
        if (hostState.canUseOwnerActions()) webView.requestFocus();
    }

    @Override
    public boolean canFocusTutor() { return tutorAddress() != null; }

    private String tutorAddress() {
        if (closed || !hostState.canUseOwnerActions() || !safety.ready()) return null;
        String address = webView.getUrl();
        return hasTutorRoute(address) ? address : null;
    }

    static boolean hasTutorRoute(String address) {
        if (address == null) return false;
        try {
            String route = new URI(address).getRawFragment();
            return route != null && TUTOR_ROUTE.matcher(route.split("[?#]", 2)[0]).matches();
        } catch (URISyntaxException malformed) {
            return false;
        }
    }

    @Override
    public void focusTutor() {
        String address = tutorAddress();
        if (address == null) return;
        focusWorkspace();
        webView.evaluateJavascript(FOCUS_TUTOR + "(" + JSONObject.quote(address) + ")", null);
    }

    @Override
    public void onPictureInPictureChanged(boolean enabled) {
        if (closed || hostState.isPictureInPicture() == enabled) return;
        hostState.setPictureInPicture(enabled);
        if (enabled) {
            cancelPendingAction();
            dismissOptions();
        }
        applyObscuration();
        if (!enabled && hostState.isResumed() && !hostState.isLocked()) {
            kit.setAppVisible(true);
            safety.resume();
        }
    }

    private void updateWorkspaceGeometry(boolean keyboard, boolean wideLayout) {
        if (closed || kit == null) return;
        if (workspaceKeyboard != keyboard) {
            workspaceKeyboard = keyboard;
            kit.setWorkspaceKeyboardVisible(keyboard);
        }
        if (wide != wideLayout) {
            wide = wideLayout;
            kit.setWideLayout(wideLayout);
        }
    }

    private void applyObscuration() {
        if (closed || kit == null) return;
        boolean obscured = hostState.isObscured();
        if (obscured) {
            cancelPendingAction();
            dismissOptions();
        }
        kit.setObscured(obscured);
        workspace.render(snapshot, obscured, hostState.isPictureInPicture());
        emitState(false);
    }

    private void showOptions() {
        if (MiniLook.enabled(activity) || !canUseWindowActions() || !activity.hasWindowFocus() || options != null) return;
        var page = shareablePage();
        // Read the current selection while Gecko still has the action toolbar. The popup takes focus.
        optionsContext = page == null ? null : new MenuContext(page, kit.selection(page.tabId()));
        var menu = new PopupMenu(activity, workspace.options());
        if (optionsContext != null) {
            menu.getMenu().add(0, R.string.mini_host_send_tutor, 0, R.string.mini_host_send_tutor);
            menu.getMenu().add(0, R.string.mini_host_send_notes, 1, R.string.mini_host_send_notes);
        }
        menu.getMenu().add(0, R.string.mini_host_open_adjacent, 2, R.string.mini_host_open_adjacent);
        int watch = snapshot.watchAttached() ? R.string.mini_host_resume_watch : R.string.mini_host_start_watch;
        menu.getMenu().add(0, watch, 3, watch).setEnabled(actionTarget(watch) != null);
        menu.setOnMenuItemClickListener(item -> chooseOption(item.getItemId()));
        menu.setOnDismissListener(dismissed -> {
            if (options == dismissed) {
                options = null;
                optionsContext = null;
                schedulePendingAction();
            }
        });
        options = menu;
        menu.show();
    }

    private boolean chooseOption(int action) {
        return chooseOption(action, optionsContext);
    }

    private boolean chooseOption(int action, MenuContext menuContext) {
        ActionTarget target = actionTarget(action);
        if (target == null) return false;
        MenuContext context = null;
        if (action == R.string.mini_host_send_tutor || action == R.string.mini_host_send_notes) {
            context = menuContext;
            if (context == null || !context.page().equals(shareablePage())) return false;
        }
        cancelPendingAction();
        pendingAction = new PendingAction(action, target, context);
        ownerAction.arm(target, SystemClock.elapsedRealtime(), OPTIONS_TAP_TIMEOUT_MS);
        workspace.postDelayed(expirePendingAction, OPTIONS_TAP_TIMEOUT_MS);
        return true;
    }

    @Override
    public List<MiniBrowserKit.HostRow> menuRows(String tabId) {
        if (!MiniLook.enabled(activity) || !canUseWindowActions() || !activity.hasWindowFocus()
                || !snapshot.tabId().equals(tabId)) return List.of();
        var page = shareablePage();
        // The kit dismisses its menu before running a row. Capture the selection here, not on the tap.
        MenuContext context = page == null ? null : new MenuContext(page, kit.selection(page.tabId()));
        optionsContext = context;
        long generation = ++kitMenuGeneration;
        String pageUrl = snapshot.url();
        boolean loading = snapshot.loading();
        List<MiniBrowserKit.HostRow> rows = new ArrayList<>();
        for (int action : MiniHostRows.actions(context != null, snapshot.watchAttached())) {
            ActionTarget target = actionTarget(action);
            boolean enabled = MiniHostRows.enabled(action, target != null);
            rows.add(new MiniBrowserKit.HostRow(activity.getString(action), enabled, () -> {
                if (!enabled || generation != kitMenuGeneration || !MiniLook.enabled(activity)
                        || target == null || !target.equals(actionTarget(action))
                        || !Objects.equals(pageUrl, snapshot.url()) || loading != snapshot.loading()) return;
                // Consume this menu's rows once. Both menu paths use the same pending-action machinery.
                kitMenuGeneration++;
                optionsContext = null;
                if (chooseOption(action, context)) schedulePendingAction();
            }));
        }
        return rows;
    }

    @Override
    public void onMenuShown(boolean shown) {
        kitMenuOpen = shown;
        if (!shown) {
            if (pendingAction == null) optionsContext = null;
            schedulePendingAction();
            // A selected row runs synchronously after the close callback; a dismissed menu's rows
            // must not survive into a later UI event.
            long generation = kitMenuGeneration;
            workspace.post(() -> {
                if (!kitMenuOpen && generation == kitMenuGeneration) kitMenuGeneration++;
            });
        }
    }

    private boolean canUseWindowActions() {
        return !closed && hostState.canUseOwnerActions()
                && snapshot != null && !snapshot.closed() && snapshot.tabId() != null && snapshot.layout() != null
                && snapshot.layout().browser() != null && !snapshot.layout().dockCollapsed()
                && snapshot.mode() != MiniBrowserKit.Mode.BUBBLE && snapshot.mode() != MiniBrowserKit.Mode.FULL;
    }

    private MiniBrowserHostState.Page shareablePage() {
        if (!canUseWindowActions() || snapshot.loading() || snapshot.url() == null
                || snapshot.url().trim().isEmpty() || !safety.ready()) return null;
        return new MiniBrowserHostState.Page(snapshot.tabId(), snapshot.title() == null ? "" : snapshot.title(),
                snapshot.url(), webView.getUrl(), safety.documentEpoch());
    }

    private static boolean isWatchAction(int action) {
        return action == R.string.mini_host_start_watch || action == R.string.mini_host_resume_watch;
    }

    private ActionTarget actionTarget(int action) {
        if (!canUseWindowActions() || !safety.ready()) return null;
        String address = isWatchAction(action) ? snapshot.url() : null;
        // A Watch tap belongs to the current document, including when it reloads at the same address.
        if (isWatchAction(action) && (snapshot.loading() || address == null || address.isEmpty())) return null;
        return new ActionTarget(snapshot.tabId(), address, webView.getUrl(), safety.documentEpoch());
    }

    private void schedulePendingAction() {
        if (pendingAction == null) return;
        workspace.removeCallbacks(dispatchPendingAction);
        workspace.post(dispatchPendingAction);
    }

    private void cancelPendingAction() {
        pendingAction = null;
        ownerAction.cancel();
        workspace.removeCallbacks(dispatchPendingAction);
        workspace.removeCallbacks(expirePendingAction);
    }

    private void performPendingAction() {
        PendingAction pending = pendingAction;
        if (pending == null) return;
        int action = pending.action();
        var decision = ownerAction.poll(actionTarget(action), options == null && !kitMenuOpen && activity.hasWindowFocus(),
                !isWatchAction(action) || kit.watchPageVisible(), SystemClock.elapsedRealtime());
        if (decision == MiniOwnerActionGate.Decision.WAIT) return;
        cancelPendingAction();
        if (decision != MiniOwnerActionGate.Decision.RUN) return;
        if (action == R.string.mini_host_send_tutor) authorizeContext("tutor", pending.context());
        else if (action == R.string.mini_host_send_notes) authorizeContext("notes", pending.context());
        else if (action == R.string.mini_host_open_adjacent) kit.openInSeparateWindow();
        else if (action == R.string.mini_host_start_watch) kit.attachWatchFromOwner();
        else if (action == R.string.mini_host_resume_watch) kit.resumeWatchFromOwner();
    }

    private void authorizeContext(String destination, MenuContext expected) {
        var page = shareablePage();
        if (page != null && expected != null && page.equals(expected.page())
                && hostState.authorize(page, expected.selection(), SystemClock.elapsedRealtime())
                && contextReadyListener != null) contextReadyListener.accept(destination);
    }

    private void dismissOptions() {
        kitMenuOpen = false;
        kitMenuGeneration++;
        optionsContext = null;
        if (options != null) options.dismiss();
    }

    private void persistMembership() {
        String next = "";
        if (restoreEnabled && snapshot != null && !snapshot.closed()) {
            next = MiniBrowserHostState.Membership.of(snapshot.tabIds(), snapshot.tabId()).encode();
        }
        if (Objects.equals(savedMembership, next)) return;
        savedMembership = next;
        settings.edit().putString(MEMBERSHIP, next).apply();
    }

    private void emitState(boolean force) {
        if (stateListener == null || closed) return;
        JSONObject event = state();
        String encoded = event.toString();
        String layout = workspaceLayout();
        if (!force && encoded.equals(lastEvent) && layout.equals(lastWorkspaceLayout)) return;
        lastEvent = encoded;
        lastWorkspaceLayout = layout;
        stateListener.accept(event);
    }

    private JSONObject state() {
        if (snapshot == null || snapshot.closed() || snapshot.tabId() == null) {
            return json("mode", JSONObject.NULL, "tabId", JSONObject.NULL, "title", JSONObject.NULL,
                    "url", JSONObject.NULL, "loading", false, "claude", "none");
        }
        String wireMode = MiniBrowserHostState.wireMode(snapshot.mode());
        return json("mode", wireMode, "tabId", snapshot.tabId(), "title", snapshot.title() == null ? "" : snapshot.title(),
                "url", snapshot.url() == null ? "" : snapshot.url(), "loading", snapshot.loading(),
                "claude", snapshot.watchAttached() ? "watch" : "none");
    }

    private static JSONObject failure(String error) { return json("ok", false, "error", error); }

    private static JSONObject json(Object... pairs) {
        var json = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) json.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException invalid) {
            throw new IllegalArgumentException(invalid);
        }
        return json;
    }

    @Override
    public void close() {
        setRunningLayer(null);
        if (closed) return;
        persistMembership();
        closed = true;
        INSTALLED.remove(activity);
        clearContextConsent();
        cancelPendingAction();
        dismissOptions();
        safety.close();
        activity.unregisterReceiver(screenChanges);
        if (workspace.getViewTreeObserver().isAlive()) workspace.getViewTreeObserver().removeOnPreDrawListener(verifyDocument);
        try {
            kit.close();
        } finally {
            int index = originalParent.indexOfChild(workspace);
            workspace.removeView(webView);
            if (index >= 0) {
                originalParent.removeViewAt(index);
                originalParent.addView(webView, index, originalParams);
                webView.setVisibility(View.VISIBLE);
            }
        }
    }
}
