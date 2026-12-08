package io.github.mymayankyadav.lemma.browser.mini;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.content.res.Resources;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.TextView;
import io.github.mymayankyadav.lemma.browser.BrowserEntryInstrumentation;
import io.github.mymayankyadav.lemma.browser.R;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessApprovalSheet;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;

/** Runs the real native layer and B39 against a local, no-network workspace document. */
public final class MiniBrowserHostInstrumentation {
    private static final String WORKSPACE_URL = "https://localhost/lemma/a24-fixture";
    private static final String WORKSPACE = """
            <!doctype html><meta name="viewport" content="width=device-width, initial-scale=1">
            <title>A24 workspace</title>
            <style>
              .v7-capture { position: fixed; bottom: 6px; left: 50%; translate: -50% 0; min-height: 56px; }
              dialog { position: fixed; inset: 0; box-sizing: border-box; margin: 0; width: 100%; height: 100%;
                       max-width: none; max-height: none; }
              dialog button { position: absolute; top: 72%; left: 50%; transform: translate(-50%, -50%); min-height: 48px; }
            </style>
            <button id="capture" class="v7-capture" onclick="document.getElementById('approval').showModal()">Capture</button>
            <dialog id="approval" role="alertdialog" data-v7-layer="overlay" data-surface-role="S3">
              <p>Approve this site?</p>
              <button id="approve" onclick="this.closest('dialog').close(); document.title='Approval tapped'">Approve</button>
            </dialog>
            <dialog id="payment" role="dialog" aria-modal="true" data-v7-layer="overlay" data-surface-role="S5">
              <p>Review payment</p>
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
        try (var server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            var requests = new Thread(() -> BrowserEntryInstrumentation.serveFixture(server), "mini-browser-host-fixture");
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
            var page = new JSONObject().put("url", pageUrl).put("mode", "float").put("from", "tutor");
            JSONObject opened = ui(instrumentation, () -> {
                fixture.layer.setStateListener(state::set);
                var result = new AtomicReference<JSONObject>();
                fixture.layer.peek(page, result::set);
                return result.get();
            });
            require(opened.optBoolean("shown"), "The real Personal MiniBrowserView declined the fixture page");
            String tabId = opened.getString("tabId");
            await(instrumentation, () -> miniCard(fixture) != null && !state.get().optBoolean("loading")
                    && "Browser entry test".equals(state.get().optString("title")),
                    "The floating B39 browser did not render the loopback page");
            assertOwnerContext(instrumentation, fixture, pageUrl);
            assertCaptureAndWebSheets(instrumentation, fixture, state, tabId);
            assertNativeSheet(instrumentation, fixture);
            assertRealWebViewDocking(instrumentation, fixture);
            require(tabId.equals(state.get().optString("tabId")), "The workspace layout changed the active Personal tab");
        } finally {
            instrumentation.runOnMainSync(fixture::finish);
            instrumentation.waitForIdleSync();
        }
    }

    private static void assertOwnerContext(Instrumentation instrumentation, FixtureActivity fixture, String pageUrl) {
        require("consent_required".equals(context(instrumentation, fixture).optString("error")),
                "A workspace call shared page context without an Owner tap");
        var destination = new AtomicReference<String>();
        instrumentation.runOnMainSync(() -> fixture.layer.setContextReadyListener(destination::set));
        Rect options = ui(instrumentation, () -> screenBounds(((MiniBrowserWorkspace) fixture.web.getParent()).options()));
        require(!options.isEmpty(), "The mini browser owner menu was not placed");
        tap(instrumentation, options.centerX(), options.centerY());
        Rect send = awaitMenuItem(instrumentation, "Send to tutor");
        tap(instrumentation, send.centerX(), send.centerY());
        await(instrumentation, () -> "tutor".equals(destination.get()), "The native Send selection did not authorize Tutor context");
        JSONObject authorized = context(instrumentation, fixture);
        require(authorized.optBoolean("ok") && pageUrl.equals(authorized.optString("url"))
                && "Browser entry test".equals(authorized.optString("title")),
                "The explicit Send tap did not authorize the selected page");
        require("consent_required".equals(context(instrumentation, fixture).optString("error")),
                "The explicit Send tap authorized more than one context call");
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

    private static void assertRealWebViewDocking(Instrumentation instrumentation, FixtureActivity fixture) throws Exception {
        int fullWidth = ui(instrumentation, fixture.web::getWidth);
        int fullHeight = ui(instrumentation, fixture.web::getHeight);
        var request = new JSONObject().put("mode", "dock").put("size", "medium");
        instrumentation.runOnMainSync(() -> fixture.layer.set(request, result -> require(result.optBoolean("ok"), "Docking failed")));
        await(instrumentation, () -> {
            if ("dock-bottom".equals(fixture.layer.workspaceLayout())) return fixture.web.getHeight() < fullHeight;
            if ("dock-side".equals(fixture.layer.workspaceLayout())) return fixture.web.getWidth() < fullWidth;
            return false;
        }, "Docking did not resize the native WebView frame");
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_ESCAPE);
        await(instrumentation, () -> "none".equals(fixture.layer.workspaceLayout()) && fixture.web.getWidth() == fullWidth
                && fixture.web.getHeight() == fullHeight, "Escape did not restore the workspace allocation");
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
        var position = new JSONArray(js(instrumentation, fixture, "(() => { const r=document.getElementById('" + id
                + "').getBoundingClientRect(); return [(r.left+r.right)/(2*innerWidth),(r.top+r.bottom)/(2*innerHeight)]; })()"));
        double x = position.getDouble(0), y = position.getDouble(1);
        Rect workspace = ui(instrumentation, () -> screenBounds(fixture.web));
        return new int[]{workspace.left + (int) (x * workspace.width()), workspace.top + (int) (y * workspace.height())};
    }

    private static Rect awaitMenuItem(Instrumentation instrumentation, String label) {
        var automation = instrumentation.getUiAutomation();
        long deadline = SystemClock.uptimeMillis() + 5_000;
        while (SystemClock.uptimeMillis() < deadline) {
            var root = automation.getRootInActiveWindow();
            if (root != null) {
                for (var node : root.findAccessibilityNodeInfosByText(label)) {
                    if (label.contentEquals(node.getText() == null ? "" : node.getText())) {
                        var bounds = new Rect();
                        node.getBoundsInScreen(bounds);
                        if (!bounds.isEmpty()) return bounds;
                    }
                }
            }
            SystemClock.sleep(50);
        }
        throw new AssertionError("Could not find the native owner menu item " + label);
    }

    private static void tap(Instrumentation instrumentation, float x, float y) {
        long down = SystemClock.uptimeMillis();
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0);
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            instrumentation.sendPointerSync(event);
            event.recycle();
        }
    }

    private static String js(Instrumentation instrumentation, FixtureActivity fixture, String script) throws Exception {
        var response = new CompletableFuture<String>();
        instrumentation.runOnMainSync(() -> fixture.web.evaluateJavascript(script, response::complete));
        return response.get(5, TimeUnit.SECONDS);
    }

    private static void await(Instrumentation instrumentation, BooleanSupplier condition, String message) {
        long deadline = SystemClock.uptimeMillis() + 12_000;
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

    public static final class FixtureActivity extends Activity {
        private Resources flagged;
        FrameLayout content;
        WebView web;
        MiniBrowserLayer layer;
        boolean resumed;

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
            getSharedPreferences(MiniBrowserLayer.SETTINGS, MODE_PRIVATE).edit().clear().apply();
            getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            content = new FrameLayout(this);
            web = new WebView(this);
            web.getSettings().setJavaScriptEnabled(true);
            content.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            setContentView(content);
            web.loadDataWithBaseURL(WORKSPACE_URL, WORKSPACE, "text/html", "UTF-8", WORKSPACE_URL);
            MiniBrowserKitAdapter.prepare(this, () -> {
                if (isFinishing() || isDestroyed()) return;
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
            if (layer != null) layer.onWindowFocusChanged(focused);
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent event) {
            return layer != null && layer.handleKeyEvent(event) || super.dispatchKeyEvent(event);
        }

        @Override
        public void onDestroy() {
            if (layer != null) layer.close();
            content.removeView(web);
            web.destroy();
            getSharedPreferences(MiniBrowserLayer.SETTINGS, MODE_PRIVATE).edit().clear().apply();
            super.onDestroy();
        }
    }
}
