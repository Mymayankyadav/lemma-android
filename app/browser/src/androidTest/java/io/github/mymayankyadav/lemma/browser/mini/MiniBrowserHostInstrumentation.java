package io.github.mymayankyadav.lemma.browser.mini;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.content.res.Resources;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import io.github.mymayankyadav.lemma.browser.BrowserActivity;
import io.github.mymayankyadav.lemma.browser.BrowserEntryInstrumentation;
import io.github.mymayankyadav.lemma.browser.R;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessApprovalSheet;
import java.io.ByteArrayInputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.geckoview.BasicSelectionActionDelegate;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSession.SelectionActionDelegate;
import org.mozilla.geckoview.GeckoView;

/** Runs the real native layer and B39 against a local, no-network workspace document. */
public final class MiniBrowserHostInstrumentation {
    private static final String WORKSPACE_URL = "https://localhost/lemma/";
    private static final String SELECTION_TEXT = "ReferenceExcerpt";
    private static final String PAGE = """
            <!doctype html><meta name="viewport" content="width=device-width, initial-scale=1">
            <title>Browser entry test</title>
            <style>html, body { height:100%; margin:0 } body { display:grid; place-items:center; font:24px sans-serif }</style>
            <p>ReferenceExcerpt</p>
            """;
    private static final String WORKSPACE = """
            <!doctype html><meta name="viewport" content="width=device-width, initial-scale=1">
            <title>A24 workspace</title>
            <style>
              :root { --v7-safe-bottom: 16px; }
              .v7-pinned-dock { position: fixed; inset: auto 12px calc(12px + var(--v7-safe-bottom));
                                border: 1px solid transparent; }
              .v7-dock-row { height: 64px; display: flex; align-items: center; padding-inline: 4px; }
              .v7-tabbar { flex: 1; min-width: 0; }
              .v7-capture { box-sizing: border-box; flex: none; width: 48px; height: 48px; }
              dialog { position: fixed; inset: 0; box-sizing: border-box; margin: 0; width: 100%; height: 100%;
                       max-width: none; max-height: none; }
              dialog button { position: absolute; top: 68%; left: 50%; transform: translate(-50%, -50%); min-height: 48px; }
            </style>
            <div class="keyboard-composer" hidden><form class="composer">
              <textarea id="tutor-answer" inputmode="none" onfocus="document.title='Tutor composer focused'"></textarea>
            </form></div>
            <div class="v7-dock-fade" aria-hidden="true"></div>
            <div class="v7-pinned-dock v7-dock" data-surface-role="S1" data-v7-layer="overlay"
                 data-inset="page" data-v7-navigation="true" role="complementary" aria-label="App controls">
              <div class="v7-dock-row">
                <nav class="v7-tabbar" aria-label="Main navigation"><a href="/lemma/">Today</a></nav>
                <button id="capture" class="v7-capture" type="button" aria-label="Capture" aria-haspopup="dialog"
                        onclick="document.getElementById('approval').showModal()">Capture</button>
              </div>
            </div>
            <dialog id="approval" class="v7-sheet v7-sheet-full" aria-labelledby="approval-title"
                    data-v7-layer="overlay" data-surface-role="S3">
              <h2 id="approval-title">Approve this site?</h2>
              <button id="approve" onclick="this.closest('dialog').close(); document.title='Approval tapped'">Approve</button>
            </dialog>
            <dialog id="payment" class="v7-sheet" aria-labelledby="payment-title"
                    data-v7-layer="overlay" data-surface-role="S5">
              <h2 id="payment-title">Review payment</h2>
              <button id="cancel" onclick="this.closest('dialog').close(); document.title='Payment canceled'">Cancel</button>
            </dialog>
            """;

    private MiniBrowserHostInstrumentation() {}

    public static boolean run(Instrumentation instrumentation) throws Exception {
        try {
            Class.forName("org.lemma.browser.shell.mini.MiniBrowserView");
        } catch (ClassNotFoundException pinnedKitWithoutMini) {
            return false;
        }
        MiniWatchAssetsInstrumentation.verify(instrumentation.getTargetContext().getAssets());
        try (var server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            var requests = new Thread(() -> BrowserEntryInstrumentation.serveFixture(server, PAGE), "mini-browser-host-fixture");
            requests.setDaemon(true);
            requests.start();
            exercise(instrumentation, "http://127.0.0.1:" + server.getLocalPort() + "/mini-host");
        }
        return true;
    }

    private static void exercise(Instrumentation instrumentation, String pageUrl) throws Exception {
        var intent = new Intent(instrumentation.getTargetContext(), FixtureActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        var fixture = (FixtureActivity) instrumentation.startActivitySync(intent);
        try {
            await(instrumentation, () -> fixture.layer != null && fixture.hasWindowFocus(), "The browser host was not installed");
            var state = new AtomicReference<JSONObject>();
            var loadingTab = new AtomicReference<String>();
            var page = new JSONObject().put("url", pageUrl).put("mode", "float").put("from", "tutor");
            JSONObject opened = ui(instrumentation, () -> {
                fixture.layer.setStateListener(event -> {
                    if (event.optBoolean("loading")) loadingTab.set(event.optString("tabId"));
                    state.set(event);
                });
                var result = new AtomicReference<JSONObject>();
                fixture.layer.peek(page, result::set);
                return result.get();
            });
            require(opened.optBoolean("shown"), "The real Personal MiniBrowserView declined the fixture page");
            String tabId = opened.getString("tabId");
            await(instrumentation, () -> miniCard(fixture) != null && !state.get().optBoolean("loading")
                    && "Browser entry test".equals(state.get().optString("title")),
                    "The floating B39 browser did not render the loopback page");
            assertOwnerContext(instrumentation, fixture, state, loadingTab, pageUrl, tabId);
            assertCaptureAndWebSheets(instrumentation, fixture, state, tabId);
            assertNativeSheet(instrumentation, fixture);
            assertAskTutor(instrumentation, fixture, "/p/example/tutor?from=mini");
            assertRealWebViewDocking(instrumentation, fixture, state, tabId);
            require(tabId.equals(state.get().optString("tabId")), "The workspace layout changed the active Personal tab");
        } finally {
            instrumentation.runOnMainSync(fixture::finishWithTrace);
            instrumentation.waitForIdleSync();
        }
    }

    private static void assertOwnerContext(Instrumentation instrumentation, FixtureActivity fixture,
                                           AtomicReference<JSONObject> state, AtomicReference<String> loadingTab,
                                           String pageUrl, String tabId) {
        GeckoView gecko = ui(instrumentation, () -> visibleGecko(fixture.content));
        require(gecko != null && ui(instrumentation, () -> gecko.getSession() != null),
                "The fixture page has no visible GeckoView session");
        selectGeckoText(instrumentation, gecko);
        require("consent_required".equals(context(instrumentation, fixture).optString("error")),
                "A workspace call shared page context without an Owner tap");
        require(!state.get().has("selection"), "The browser state event delivered selected text");
        var destination = new AtomicReference<String>();
        instrumentation.runOnMainSync(() -> fixture.layer.setContextReadyListener(destination::set));
        Rect send = sendRow(instrumentation, fixture, "Send to tutor", new SendTrace("floatTutor"));
        require(destination.get() == null && "consent_required".equals(context(instrumentation, fixture).optString("error")),
                "Opening the Options menu granted consent without the Send tap");
        tap(instrumentation, send.centerX(), send.centerY());
        await(instrumentation, () -> "tutor".equals(destination.get()), "The native Send menu did not authorize Tutor context");
        JSONObject authorized = context(instrumentation, fixture);
        boolean ok = authorized.optBoolean("ok");
        boolean page = pageUrl.equals(authorized.optString("url"));
        boolean title = "Browser entry test".equals(authorized.optString("title"));
        boolean selection = SELECTION_TEXT.equals(authorized.optString("selection"));
        require(ok && page && title && selection,
                "The explicit Send tap did not authorize the selected Gecko text and page"
                        + " (ok=" + ok + ", page=" + page + ", title=" + title + ", selection=" + selection + ")");
        require("consent_required".equals(context(instrumentation, fixture).optString("error")),
                "The explicit Send tap authorized more than one context call");

        selectGeckoText(instrumentation, gecko);
        sendContext(instrumentation, fixture, destination, "Send to notes", "notes", null);
        String nextPage = pageUrl + "?after-selection";
        GeckoSession session = ui(instrumentation, gecko::getSession);
        instrumentation.runOnMainSync(() -> {
            // Ignore the listener's initial replay and any loads before this single navigation.
            // Gecko can report loading before the location changes, even between two test polls.
            loadingTab.set(null);
            session.loadUri(nextPage);
        });
        long deadline = SystemClock.uptimeMillis() + 12_000;
        await(instrumentation, () -> nextPage.equals(state.get().optString("url")) && !state.get().optBoolean("loading"),
                "The browser did not load the next document in the same tab", deadline);
        require("consent_required".equals(context(instrumentation, fixture).optString("error")),
                "A grant for selected text survived browser navigation");

        // Check refusal immediately above. Only the fresh Send waits for a settled destination.
        // Changes to the captured page can dismiss an open menu, including a late title change.
        var previous = new AtomicReference<Rect>();
        var lastState = new AtomicReference<JSONObject>();
        await(instrumentation, () -> {
            JSONObject snapshot = state.get();
            Rect bounds = tabId.equals(loadingTab.get())
                    ? destinationOptions(fixture, snapshot, tabId, session, nextPage) : null;
            Rect last = previous.getAndSet(bounds);
            return lastState.getAndSet(snapshot) == snapshot && bounds != null && bounds.equals(last);
        }, "The next document did not present focused, stable Options in the same tab", deadline);
        JSONObject beforeMenu = state.get();
        int losses = fixture.focusLosses;
        try {
            sendContext(instrumentation, fixture, destination, "Send to tutor", "tutor", null);
        } catch (AssertionError failure) {
            android.util.Log.w("MiniBrowserHost", "Post-navigation Send failed (focus left host="
                    + (fixture.focusLosses != losses) + ", state event=" + (state.get() != beforeMenu)
                    + ", destination still ready=" + ui(instrumentation, () ->
                    destinationOptions(fixture, state.get(), tabId, session, nextPage) != null) + ")");
            throw failure;
        }
        JSONObject navigated = context(instrumentation, fixture);
        require(navigated.optBoolean("ok") && nextPage.equals(navigated.optString("url")) && !navigated.has("selection")
                        && "Browser entry test".equals(navigated.optString("title")),
                "An earlier Gecko selection followed a new document under a fresh Send tap");
    }

    private static Rect destinationOptions(FixtureActivity fixture, JSONObject state, String tabId,
                                           GeckoSession session, String nextPage) {
        if (!nextPage.equals(state.optString("url")) || state.optBoolean("loading")
                || !"Browser entry test".equals(state.optString("title"))
                || !tabId.equals(state.optString("tabId")) || !fixture.resumed || !fixture.hasWindowFocus()) return null;
        GeckoView visible = visibleGecko(fixture.content);
        if (visible == null || visible.getSession() != session) return null;
        var options = ((MiniBrowserWorkspace) fixture.web.getParent()).options();
        var clip = new Rect();
        if (!options.isAttachedToWindow() || !options.hasWindowFocus() || !options.isShown()
                || !options.isEnabled() || !options.isClickable() || !options.getLocalVisibleRect(clip)
                || !clip.contains(options.getWidth() / 2, options.getHeight() / 2)) return null;
        return screenBounds(options);
    }

    private static void selectGeckoText(Instrumentation instrumentation, GeckoView gecko) {
        float[] center = ui(instrumentation, () -> {
            int[] location = new int[2];
            gecko.getLocationOnScreen(location);
            return new float[]{location[0] + gecko.getWidth() * gecko.getScaleX() / 2,
                    location[1] + gecko.getHeight() * gecko.getScaleY() / 2};
        });
        long down = SystemClock.uptimeMillis();
        pointer(instrumentation, down, MotionEvent.ACTION_DOWN, center[0], center[1]);
        SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + 250L);
        pointer(instrumentation, down, MotionEvent.ACTION_UP, center[0], center[1]);
        await(instrumentation, () -> {
            // Options captures the selection before its popup takes focus. Wait for the
            // same copyable, non-editable selection that MiniSelection can read at that point.
            GeckoSession session = gecko.getSession();
            if (!gecko.hasWindowFocus() || session == null
                    || !(session.getSelectionActionDelegate() instanceof BasicSelectionActionDelegate delegate)) return false;
            var selection = delegate.getSelection();
            int blocked = SelectionActionDelegate.FLAG_IS_COLLAPSED | SelectionActionDelegate.FLAG_IS_EDITABLE
                    | SelectionActionDelegate.FLAG_IS_PASSWORD;
            return selection != null && SELECTION_TEXT.equals(selection.text) && (selection.flags & blocked) == 0
                    && selection.isActionAvailable(SelectionActionDelegate.ACTION_COPY);
        }, "The native touch did not make a real text selection in Gecko");
    }

    private static GeckoView visibleGecko(View view) {
        if (!view.isShown()) return null;
        if (view instanceof GeckoView gecko && gecko.getWidth() > 0 && gecko.getHeight() > 0) return gecko;
        if (view instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                var found = visibleGecko(group.getChildAt(index));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void openOwnerOptions(Instrumentation instrumentation, FixtureActivity fixture) {
        openOwnerOptions(instrumentation, fixture, null);
    }

    private static void openOwnerOptions(Instrumentation instrumentation, FixtureActivity fixture, SendTrace trace) {
        Rect options = ui(instrumentation, () -> {
            var anchor = ((MiniBrowserWorkspace) fixture.web.getParent()).options();
            Rect bounds = screenBounds(anchor);
            if (trace != null) {
                fixture.pendingSend = trace;
                trace.arm(fixture, anchor, bounds);
            }
            return bounds;
        });
        require(!options.isEmpty(), "The mini browser owner menu was not placed");
        tap(instrumentation, options.centerX(), options.centerY());
    }

    private static void sendContext(Instrumentation instrumentation, FixtureActivity fixture,
                                    AtomicReference<String> destination, String label, String expected, SendTrace trace) {
        destination.set(null);
        Rect send = sendRow(instrumentation, fixture, label, trace);
        tap(instrumentation, send.centerX(), send.centerY());
        await(instrumentation, () -> expected.equals(destination.get()), "The native " + label + " did not authorize context");
    }

    private static Rect sendRow(Instrumentation instrumentation, FixtureActivity fixture, String label, SendTrace trace) {
        openOwnerOptions(instrumentation, fixture, trace);
        if (trace != null) trace.tapping = false;
        Rect row = awaitMenuItem(instrumentation, label, null, trace);
        if (trace != null) fixture.pendingSend = null;
        return row;
    }

    private static JSONObject context(Instrumentation instrumentation, FixtureActivity fixture) {
        return ui(instrumentation, () -> {
            var result = new AtomicReference<JSONObject>();
            fixture.layer.context(result::set);
            return result.get();
        });
    }

    private static void assertCaptureAndWebSheets(Instrumentation instrumentation, FixtureActivity fixture,
                                                  AtomicReference<JSONObject> state, String tabId) throws Exception {
        int[] capture = buttonCenter(instrumentation, fixture, "capture");
        Rect browser = ui(instrumentation, () -> screenBounds(miniCard(fixture)));
        require(!browser.contains(capture[0], capture[1]), "The browser overlaps the workspace Capture control");
        tap(instrumentation, capture[0], capture[1]);
        await(instrumentation, () -> miniCard(fixture) == null, "The workspace's approval did not hide the browser");
        require("true".equals(js(instrumentation, fixture, "document.getElementById('approval').open")),
                "The Capture touch did not reach the visible workspace approval");
        int[] approval = buttonCenter(instrumentation, fixture, "approve");
        require(browser.contains(approval[0], approval[1]), "The approval fixture did not intersect the floating browser's prior frame");
        tap(instrumentation, approval[0], approval[1]);
        await(instrumentation, () -> miniCard(fixture) != null, "The browser did not reappear when approval closed");
        require("\"Approval tapped\"".equals(js(instrumentation, fixture, "document.title")), "The approval did not receive its tap");

        js(instrumentation, fixture, "document.getElementById('payment').showModal()");
        await(instrumentation, () -> miniCard(fixture) == null, "The payment sheet did not take priority over the browser");
        int[] cancel = buttonCenter(instrumentation, fixture, "cancel");
        tap(instrumentation, cancel[0], cancel[1]);
        await(instrumentation, () -> miniCard(fixture) != null, "The browser did not reappear when the payment closed");
        require("\"Payment canceled\"".equals(js(instrumentation, fixture, "document.title")), "The payment sheet did not receive its tap");
        require(tabId.equals(state.get().optString("tabId")), "A temporary sheet replaced the selected browser session");
    }

    private static void assertNativeSheet(Instrumentation instrumentation, FixtureActivity fixture) {
        SiteAccessApprovalSheet sheet = ui(instrumentation, () -> {
            var approval = new SiteAccessApprovalSheet(fixture.content, fixture.layer::setWorkspaceObscured);
            approval.show("https://example.invalid", "A24 native approval", () -> true, ignored -> new CompletableFuture<>());
            return approval;
        });
        await(instrumentation, () -> miniCard(fixture) == null && textShown(fixture.content, "A24 native approval"),
                "The native approval was not visible above the mini browser");
        require(ui(instrumentation, sheet::dismiss), "The native approval did not dismiss");
        await(instrumentation, () -> miniCard(fixture) != null, "The mini browser did not reappear after the native approval");
    }

    private static void assertRealWebViewDocking(Instrumentation instrumentation, FixtureActivity fixture,
                                                AtomicReference<JSONObject> state, String tabId) throws Exception {
        int fullWidth = ui(instrumentation, fixture.web::getWidth);
        int fullHeight = ui(instrumentation, fixture.web::getHeight);
        var request = new JSONObject().put("mode", "dock").put("size", "medium");
        dock(instrumentation, fixture, request, fullWidth, fullHeight);
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_ESCAPE);
        await(instrumentation, () -> "bubble".equals(state.get().optString("mode")) && fixture.web.getWidth() == fullWidth
                && fixture.web.getHeight() == fullHeight, "Escape did not restore the workspace allocation");

        dock(instrumentation, fixture, request, fullWidth, fullHeight);
        assertAskTutor(instrumentation, fixture, "/p/example/cp/first/tutor");
        assertDockedControls(instrumentation, fixture, state, tabId);
    }

    private static void assertAskTutor(Instrumentation instrumentation, FixtureActivity fixture, String route) throws Exception {
        js(instrumentation, fixture, "document.title='A24 workspace';"
                + "document.querySelector('.keyboard-composer').hidden=false;location.hash=" + JSONObject.quote(route));
        await(instrumentation, () -> fixture.layer.canFocusTutor() && find(fixture.content, "Ask") != null,
                "The native Tutor option was unavailable on " + route);
        Rect ask = ui(instrumentation, () -> screenBounds(find(fixture.content, "Ask")));
        tap(instrumentation, ask.centerX(), ask.centerY());
        Rect tutor = awaitMenuItem(instrumentation, "Ask the tutor here", "Ask Claude about this page");
        tap(instrumentation, tutor.centerX(), tutor.centerY());
        await(instrumentation, () -> "Tutor composer focused".equals(fixture.web.getTitle()),
                "The Tutor menu tap did not focus the workspace composer on " + route);
        require("true".equals(js(instrumentation, fixture, "document.activeElement.id==='tutor-answer'")),
                "The Tutor choice did not leave the real workspace field focused");
        js(instrumentation, fixture, "document.activeElement.blur();document.querySelector('.keyboard-composer').hidden=true");
    }

    private static void dock(Instrumentation instrumentation, FixtureActivity fixture, JSONObject request,
                             int fullWidth, int fullHeight) {
        instrumentation.runOnMainSync(() -> fixture.layer.set(request, result -> require(result.optBoolean("ok"), "Docking failed")));
        await(instrumentation, () -> {
            if ("dock-bottom".equals(fixture.layer.workspaceLayout())) return fixture.web.getHeight() < fullHeight;
            if ("dock-side".equals(fixture.layer.workspaceLayout())) return fixture.web.getWidth() < fullWidth;
            return false;
        }, "Docking did not resize the native WebView frame");
    }

    private static void assertDockedControls(Instrumentation instrumentation, FixtureActivity fixture,
                                             AtomicReference<JSONObject> state, String tabId) throws Exception {
        String layout = ui(instrumentation, fixture.layer::workspaceLayout);
        Rect capture = awaitDockedCapture(instrumentation, fixture);
        if ("dock-bottom".equals(layout)) {
            Rect card = ui(instrumentation, () -> screenBounds(miniCard(fixture)));
            float density = ui(instrumentation, () -> fixture.getResources().getDisplayMetrics().density);
            int target = Math.round(48 * density);
            int gap = Math.round(4 * density);
            var preferred = new Rect(card.right - target, card.top - gap - target, card.right, card.top - gap);
            require(Rect.intersects(preferred, capture), "The phone fixture did not reproduce the Core Capture overlap");
        }

        Rect allocation = ui(instrumentation, () -> screenBounds(fixture.web));
        GeckoSession original = ui(instrumentation, () -> visibleGecko(fixture.content).getSession());
        require(original != null && ui(instrumentation, original::isOpen), "The docked browser has no live Gecko session");
        String pageUrl = state.get().optString("url");
        var destination = new AtomicReference<String>();
        instrumentation.runOnMainSync(() -> fixture.layer.setContextReadyListener(destination::set));
        for (String target : new String[]{"tutor", "notes"}) {
            sendContext(instrumentation, fixture, destination, "Send to " + target, target,
                    "notes".equals(target) ? new SendTrace("dockNotes") : null);
            JSONObject shared = context(instrumentation, fixture);
            require(shared.optBoolean("ok") && pageUrl.equals(shared.optString("url")), "Docked Send to " + target + " lost the active page");
            require(ui(instrumentation, () -> layout.equals(fixture.layer.workspaceLayout()) && allocation.equals(screenBounds(fixture.web))),
                    "Docked Send to " + target + " changed the workspace allocation");
        }

        tap(instrumentation, capture.centerX(), capture.centerY());
        await(instrumentation, () -> miniCard(fixture) == null, "The docked Capture tap did not open its approval sheet");
        require("true".equals(js(instrumentation, fixture, "document.getElementById('approval').open")),
                "The docked Options button intercepted the Capture tap");
        Rect approve = buttonBounds(instrumentation, fixture, "approve");
        tap(instrumentation, approve.centerX(), approve.centerY());
        await(instrumentation, () -> {
            GeckoView returned = visibleGecko(fixture.content);
            return returned != null && returned.getSession() == original && layout.equals(fixture.layer.workspaceLayout())
                    && allocation.equals(screenBounds(fixture.web)) && tabId.equals(state.get().optString("tabId"));
        }, "Dismissing the Capture sheet did not restore the same docked session and workspace allocation");
        openDockedInSeparateWindow(instrumentation, fixture, state, tabId, original);
    }

    private static void openDockedInSeparateWindow(Instrumentation instrumentation, FixtureActivity fixture,
                                                    AtomicReference<JSONObject> state, String tabId, GeckoSession original) {
        await(instrumentation, () -> {
            var options = ((MiniBrowserWorkspace) fixture.web.getParent()).options();
            return options.isShown() && options.getWidth() > 0;
        }, "Docked Options did not reappear after Capture");
        var monitor = instrumentation.addMonitor(BrowserActivity.class.getName(), null, false);
        Activity launched = null;
        try {
            openOwnerOptions(instrumentation, fixture);
            Rect action = awaitMenuItem(instrumentation, "Open in a separate window");
            tap(instrumentation, action.centerX(), action.centerY());
            launched = monitor.waitForActivityWithTimeout(12_000);
            require(launched instanceof BrowserActivity, "The separate-window action did not launch the full BrowserActivity");
            Activity full = launched;
            int flags = ui(instrumentation, () -> fixture.browserLaunch == null ? 0 : fixture.browserLaunch.getFlags());
            int required = Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT;
            require((flags & required) == required, "The docked separate-window action omitted Android's adjacent launch flags");
            await(instrumentation, () -> {
                View content = full.findViewById(android.R.id.content);
                if (content == null) return false;
                GeckoView gecko = visibleGecko(content);
                JSONObject selected = state.get();
                return gecko != null && gecko.getSession() == original && original.isOpen()
                        && "full".equals(selected.optString("mode")) && tabId.equals(selected.optString("tabId"));
            }, "The full browser did not render the same live session transferred from the dock");
        } finally {
            instrumentation.removeMonitor(monitor);
            if (launched != null) instrumentation.runOnMainSync(launched::finish);
        }
    }

    private static View miniCard(FixtureActivity fixture) { return find(fixture.content, "Mini browser"); }

    private static View find(View root, String description) {
        if (root.isShown() && root.getWidth() > 0 && description.contentEquals(root.getContentDescription() == null
                ? "" : root.getContentDescription())) return root;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), description);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static boolean textShown(View root, String text) {
        if (root instanceof TextView label && root.isShown() && text.contentEquals(label.getText())) return true;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) if (textShown(group.getChildAt(i), text)) return true;
        }
        return false;
    }

    private static Rect screenBounds(View view) {
        int[] location = new int[2];
        view.getLocationOnScreen(location);
        return new Rect(location[0], location[1], location[0] + view.getWidth(), location[1] + view.getHeight());
    }

    private static int[] buttonCenter(Instrumentation instrumentation, FixtureActivity fixture, String id) throws Exception {
        Rect bounds = buttonBounds(instrumentation, fixture, id);
        return new int[]{bounds.centerX(), bounds.centerY()};
    }

    private static Rect awaitDockedCapture(Instrumentation instrumentation, FixtureActivity fixture) throws Exception {
        // Composer blur and docking resize the visual viewport asynchronously. Compare the
        // live Capture bounds with Options, and use that same measured target for the tap.
        long deadline = SystemClock.uptimeMillis() + 12_000;
        String blocked = "no measurement";
        while (SystemClock.uptimeMillis() < deadline) {
            Rect capture = buttonBounds(instrumentation, fixture, "capture", deadline);
            blocked = ui(instrumentation, () -> {
                var options = ((MiniBrowserWorkspace) fixture.web.getParent()).options();
                if (!options.isShown() || options.getWidth() <= 0) return "Options not displayed";
                if (visibleGecko(fixture.content) == null) return "Gecko not visible";
                if (capture.isEmpty()) return "empty Capture bounds";
                Rect button = screenBounds(options);
                return Rect.intersects(button, capture) ? "Options " + button + " overlaps Capture " + capture : null;
            });
            if (blocked == null) return capture;
            SystemClock.sleep(50);
        }
        throw new AssertionError("The docked Options button did not move clear of Capture (" + blocked + ")");
    }

    private static Rect buttonBounds(Instrumentation instrumentation, FixtureActivity fixture, String id) throws Exception {
        return buttonBounds(instrumentation, fixture, id, SystemClock.uptimeMillis() + 5_000);
    }

    private static Rect buttonBounds(Instrumentation instrumentation, FixtureActivity fixture, String id,
                                     long deadline) throws Exception {
        var position = new JSONArray(js(instrumentation, fixture, "(() => { const r=document.getElementById('" + id
                + "').getBoundingClientRect(), v=window.visualViewport;"
                + "const x=v?v.offsetLeft:0, y=v?v.offsetTop:0, w=v?v.width:innerWidth, h=v?v.height:innerHeight;"
                + "return [(r.left-x)/w,(r.top-y)/h,(r.right-x)/w,(r.bottom-y)/h]; })()", deadline));
        Rect workspace = ui(instrumentation, () -> screenBounds(fixture.web));
        return new Rect(workspace.left + (int) Math.floor(position.getDouble(0) * workspace.width()),
                workspace.top + (int) Math.floor(position.getDouble(1) * workspace.height()),
                workspace.left + (int) Math.ceil(position.getDouble(2) * workspace.width()),
                workspace.top + (int) Math.ceil(position.getDouble(3) * workspace.height()));
    }

    private static Rect awaitMenuItem(Instrumentation instrumentation, String label) {
        return awaitMenuItem(instrumentation, label, null);
    }

    private static Rect awaitMenuItem(Instrumentation instrumentation, String label, String companion) {
        return awaitMenuItem(instrumentation, label, companion, null);
    }

    private static Rect awaitMenuItem(Instrumentation instrumentation, String label, String companion, SendTrace trace) {
        var automation = instrumentation.getUiAutomation();
        long deadline = SystemClock.uptimeMillis() + 5_000;
        // A popup can publish accessibility nodes before its rows finish moving. Require
        // both Ask choices in the same window and stable bounds before the single touch.
        Rect previous = null;
        int window = -1;
        String missing = label;
        boolean sawRow = false;
        boolean changedWindow = false;
        boolean missingRoot = false;
        while (SystemClock.uptimeMillis() < deadline) {
            if (trace != null) trace.poll();
            var root = automation.getRootInActiveWindow();
            if (root != null && root.refresh()) {
                boolean paired = companion == null || menuBounds(root, companion, null) != null;
                missing = paired ? label : companion;
                Rect bounds = paired ? menuBounds(root, label, trace) : null;
                sawRow |= bounds != null;
                changedWindow |= window != -1 && window != root.getWindowId();
                if (bounds != null) {
                    boolean sameWindow = window == root.getWindowId();
                    if (sameWindow && bounds.equals(previous)) {
                        if (trace != null) trace.outcome = "";
                        return bounds;
                    }
                    if (trace != null) trace.valid(previous == null, sameWindow);
                }
                previous = bounds;
                window = root.getWindowId();
            } else {
                missingRoot = true;
                if (trace != null) trace.reason = root == null ? "NO_ROOT" : "ROOT_STALE";
                previous = null;
            }
            SystemClock.sleep(50);
        }
        if (trace != null) trace.timeout();
        throw new AssertionError("Could not find the native owner menu item " + missing
                + " (active root=" + (window != -1) + ", missing or stale root=" + missingRoot
                + ", window changed=" + changedWindow + ", saw row=" + sawRow + ")");
    }

    private static Rect menuBounds(AccessibilityNodeInfo root, String label, SendTrace trace) {
        for (var node : root.findAccessibilityNodeInfosByText(label)) {
            // Keep the original short circuit, including the second read for non-null text.
            if (!node.refresh()) {
                if (trace != null) trace.reject(0);
            } else if (!node.isVisibleToUser()) {
                if (trace != null) trace.reject(1);
            } else if (!node.isEnabled()) {
                if (trace != null) trace.reject(2);
            } else if (!label.contentEquals(node.getText() == null ? "" : node.getText())) {
                if (trace != null) trace.reject(3);
            } else {
                var bounds = new Rect();
                node.getBoundsInScreen(bounds);
                if (!bounds.isEmpty()) return bounds;
                if (trace != null) trace.reject(4);
            }
        }
        return null;
    }

    // A41: observe only the first floating Tutor and the later docked Notes attempt.
    // The instrumentation thread counts existing lookup results. Only the fixture UI
    // thread samples host state. A volatile outcome carries the timeout through unwind.
    private static final class SendTrace {
        private final String phase;
        private int polls;
        private String reason = "NO_POLL";
        private final int[] rejects = new int[5]; // refresh, hidden, disabled, text, empty
        private int lastReject = -1;
        private int starts, windows, moves;
        private volatile String outcome;
        private volatile boolean tapping;

        SendTrace(String phase) { this.phase = phase; }

        void poll() {
            if (polls < 999) polls++;
            reason = "EMPTY";
            lastReject = -1;
        }

        void reject(int index) {
            if (rejects[index] < 999) rejects[index]++;
            lastReject = index;
            reason = "REJECTED";
        }

        void valid(boolean start, boolean sameWindow) {
            lastReject = -1;
            if (start) {
                reason = "START";
                if (starts < 999) starts++;
            } else if (!sameWindow) {
                reason = "WINDOW";
                if (windows < 999) windows++;
            } else {
                reason = "MOVED";
                if (moves < 999) moves++;
            }
        }

        void timeout() {
            outcome = phase + " polls=" + polls + " final=" + reason + " last="
                    + (lastReject < 0 ? "NONE" : "RHDTE".substring(lastReject, lastReject + 1))
                    + " RHDTE=" + java.util.Arrays.toString(rejects)
                    + " start/window/move=" + starts + "/" + windows + "/" + moves;
        }

        private String anchor = "?", initial = "?", popup = "?", items = "?";
        private char down = '-', up = '-';
        private boolean lost, regained, cleared, replaced;
        private PopupMenu seen;

        private static char flag(boolean value) { return value ? '1' : '0'; }

        void arm(FixtureActivity fixture, View view, Rect bounds) {
            tapping = true;
            try {
                anchor = "" + flag(fixture.hasWindowFocus()) + flag(view.isAttachedToWindow())
                        + flag(view.isShown()) + flag(view.isEnabled()) + flag(view.isClickable())
                        + flag(!bounds.isEmpty());
            } catch (RuntimeException ignored) { /* Keep unknown. */ }
            sample(fixture);
            initial = popup;
        }

        void dispatch(FixtureActivity fixture, MotionEvent event, boolean handled) {
            try {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) down = flag(handled);
                else if (action == MotionEvent.ACTION_UP) up = flag(handled);
                else return;
                sample(fixture);
            } catch (RuntimeException ignored) { /* Never affect dispatch. */ }
        }

        void focus(FixtureActivity fixture, boolean focused) {
            if (!focused) lost = true;
            else if (lost) regained = true;
            sample(fixture);
        }

        // Last observed menu items (Tutor, Notes). Uppercase means visible,
        // E/e enabled and D/d disabled. '-' means missing, '?' unknown.
        // The model can outlive a popup. These flags do not imply rendered rows.
        private static char item(PopupMenu menu, int id) {
            var row = menu.getMenu().findItem(id);
            if (row == null) return '-';
            boolean visible = row.isVisible();
            return row.isEnabled() ? (visible ? 'E' : 'e') : (visible ? 'D' : 'd');
        }

        private void sample(FixtureActivity fixture) {
            try {
                var field = MiniBrowserLayer.class.getDeclaredField("options");
                field.setAccessible(true);
                var current = (PopupMenu) field.get(fixture.layer);
                popup = current == null ? "0" : "1";
                if (current == null) {
                    if (seen != null) cleared = true;
                    return;
                }
                if (seen != null && seen != current) replaced = true;
                seen = current;
                items = "" + item(current, R.string.mini_host_send_tutor) + item(current, R.string.mini_host_send_notes);
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                popup = "?";
                items = "?";
            }
        }

        void report(FixtureActivity fixture) {
            String result = outcome;
            if (result == null || result.isEmpty()) return;
            try {
                sample(fixture);
                Log.w("A41Send", result + " anchor=" + anchor + " down/up=" + down + up
                        + " focus=" + flag(lost) + flag(regained) + " popup=" + initial + popup
                        + flag(seen != null) + flag(cleared) + flag(replaced) + " items=" + items);
            } catch (RuntimeException ignored) { /* Keep the original failure and cleanup. */ }
        }
    }

    private static void tap(Instrumentation instrumentation, float x, float y) {
        long down = SystemClock.uptimeMillis();
        pointer(instrumentation, down, MotionEvent.ACTION_DOWN, x, y);
        pointer(instrumentation, down, MotionEvent.ACTION_UP, x, y);
    }

    private static void pointer(Instrumentation instrumentation, long down, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        instrumentation.sendPointerSync(event);
        event.recycle();
    }

    private static String js(Instrumentation instrumentation, FixtureActivity fixture, String script) throws Exception {
        return js(instrumentation, fixture, script, SystemClock.uptimeMillis() + 5_000);
    }

    private static String js(Instrumentation instrumentation, FixtureActivity fixture, String script,
                             long deadline) throws Exception {
        var response = new CompletableFuture<String>();
        instrumentation.runOnMainSync(() -> fixture.web.evaluateJavascript(script, response::complete));
        return response.get(Math.min(5_000, deadline - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS);
    }

    private static void await(Instrumentation instrumentation, BooleanSupplier condition, String message) {
        await(instrumentation, condition, message, SystemClock.uptimeMillis() + 12_000);
    }

    private static void await(Instrumentation instrumentation, BooleanSupplier condition, String message, long deadline) {
        while (SystemClock.uptimeMillis() < deadline) {
            if (ui(instrumentation, condition::getAsBoolean)) return;
            SystemClock.sleep(50);
        }
        throw new AssertionError(message);
    }

    private static <T> T ui(Instrumentation instrumentation, Supplier<T> supplier) {
        var result = new AtomicReference<T>();
        instrumentation.runOnMainSync(() -> result.set(supplier.get()));
        return result.get();
    }

    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }

    /**
     * Answers the workspace address from memory, as Capacitor's local server answers https://localhost/lemma/ in the
     * app (capacitor.config.json: androidScheme https, appStartPath /lemma/), so the workspace is a real navigation.
     * A loadDataWithBaseURL document is not the same: WebView.getUrl() keeps returning its history URL after
     * location.hash changes, so MiniBrowserLayer.canFocusTutor() could never see the Core's Tutor hash routes.
     */
    private static final class WorkspaceServer extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            if (!request.isForMainFrame() || !"GET".equals(request.getMethod())
                    || !WORKSPACE_URL.equals(request.getUrl().toString())) {
                return null;
            }
            return new WebResourceResponse("text/html", "UTF-8",
                    new ByteArrayInputStream(WORKSPACE.getBytes(StandardCharsets.UTF_8)));
        }
    }

    public static final class FixtureActivity extends Activity {
        /** Start with the mini membership that the last fixture kept, as a relaunch does (lemma-android #58). */
        static final String RESTORE_MEMBERSHIP = "io.github.mymayankyadav.lemma.browser.test.RESTORE_MEMBERSHIP";
        /** Keep this fixture's mini membership for the next launch. */
        static final String KEEP_MEMBERSHIP = "io.github.mymayankyadav.lemma.browser.test.KEEP_MEMBERSHIP";
        private Resources flagged;
        FrameLayout content;
        WebView web;
        MiniBrowserLayer layer;
        Intent browserLaunch;
        boolean resumed;
        volatile int focusLosses;
        private volatile SendTrace pendingSend;

        @Override
        public boolean dispatchTouchEvent(MotionEvent event) {
            boolean handled = super.dispatchTouchEvent(event);
            SendTrace trace = pendingSend;
            if (trace != null && trace.tapping) trace.dispatch(this, event, handled);
            return handled;
        }

        private void finishWithTrace() {
            SendTrace trace = pendingSend;
            if (trace != null) trace.report(this);
            pendingSend = null;
            finish();
        }

        @Override
        @SuppressWarnings("deprecation")
        public Resources getResources() {
            if (flagged == null) {
                Resources base = super.getResources();
                flagged = new Resources(base.getAssets(), base.getDisplayMetrics(), base.getConfiguration()) {
                    @Override public boolean getBoolean(int id) {
                        return id == R.bool.lemma_mini_browser_enabled || super.getBoolean(id);
                    }
                };
            }
            return flagged;
        }

        @Override
        public void onCreate(Bundle saved) {
            super.onCreate(saved);
            if (!getIntent().getBooleanExtra(RESTORE_MEMBERSHIP, false)) {
                getSharedPreferences(MiniBrowserLayer.SETTINGS, MODE_PRIVATE).edit().clear().apply();
            }
            getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            content = new FrameLayout(this);
            web = new WebView(this);
            web.getSettings().setJavaScriptEnabled(true);
            content.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            setContentView(content);
            web.setWebViewClient(new WorkspaceServer());
            web.loadUrl(WORKSPACE_URL);
            MiniBrowserKitAdapter.prepare(this, ready -> {
                if (!ready || isFinishing() || isDestroyed()) return;
                layer = MiniBrowserLayer.install(this, web, true);
                if (layer != null && resumed) layer.onResume();
            });
        }

        @Override
        public void onResume() {
            super.onResume();
            resumed = true;
            if (layer != null) layer.onResume();
        }

        @Override
        public void onPause() {
            resumed = false;
            if (layer != null) layer.onPause();
            super.onPause();
        }

        @Override
        public void onWindowFocusChanged(boolean focused) {
            super.onWindowFocusChanged(focused);
            if (!focused) focusLosses++;
            if (layer != null) layer.onWindowFocusChanged(focused);
            SendTrace trace = pendingSend;
            if (trace != null && trace.outcome == null) trace.focus(this, focused);
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent event) {
            return layer != null && layer.handleKeyEvent(event) || super.dispatchKeyEvent(event);
        }

        @Override
        public void startActivity(Intent intent) {
            if (intent.getComponent() != null && BrowserActivity.class.getName().equals(intent.getComponent().getClassName())) {
                browserLaunch = new Intent(intent);
            }
            super.startActivity(intent);
        }

        @Override
        public void onDestroy() {
            if (layer != null) layer.close();
            content.removeView(web);
            web.destroy();
            if (!getIntent().getBooleanExtra(KEEP_MEMBERSHIP, false)) {
                getSharedPreferences(MiniBrowserLayer.SETTINGS, MODE_PRIVATE).edit().clear().apply();
            }
            super.onDestroy();
        }
    }
}
