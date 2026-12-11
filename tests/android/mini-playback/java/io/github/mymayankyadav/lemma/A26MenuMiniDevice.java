package io.github.mymayankyadav.lemma;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.Rect;
import android.net.Uri;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityNodeInfo;
import io.github.mymayankyadav.lemma.browser.BrowserActivity;
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserLayer;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/** Both actions originate in a real Gecko link menu and finish in the installed MainActivity. */
final class A26MenuMiniDevice {
    private A26MenuMiniDevice() {}

    static void run(MiniPlaybackInstrumentation test, String source, String destination) {
        test.getUiAutomation();
        var cold = test.addMonitor(MainActivity.class.getName(), null, false);
        MainActivity workspace = null;
        Activity browser = null;
        try {
            var state = new AtomicReference<JSONObject>();
            String previousTab = null;
            for (String mode : new String[] {"float", "dock"}) {
                browser = test.startActivitySync(new Intent(Intent.ACTION_VIEW, Uri.parse(source))
                    .setClass(test.getTargetContext(), BrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                tapLabel(test, "A26 reference link", true);
                tapLabel(test, "Expand menu", false);
                tapLabel(test, mode.equals("float") ? "Preview" : "Open in mini browser", false);

                if (workspace == null) {
                    workspace = (MainActivity) test.waitForMonitorWithTimeout(cold, 12_000);
                    if (workspace == null) throw new AssertionError("Preview never opened the cold workspace");
                    MainActivity first = workspace;
                    var layer = test.await("The cold workspace never mounted its A24 layer", () -> MiniBrowserLayer.find(first));
                    test.ui(() -> { layer.setStateListener(state::set); return null; });
                }
                MainActivity destinationActivity = workspace;
                Activity sourceActivity = browser;
                String tab = test.await("The menu did not hand the link to the " + mode + " mini browser", () -> {
                    JSONObject shown = state.get();
                    return destinationActivity.hasWindowFocus() && sourceActivity.isDestroyed()
                        && shown != null && mode.equals(shown.optString("mode")) && destination.equals(shown.optString("url"))
                        && "A26 destination".equals(shown.optString("title")) ? shown.optString("tabId") : null;
                });
                if (tab.isEmpty() || tab.equals(previousTab)) throw new AssertionError("Expected a new Personal tab");
                previousTab = tab;
                browser = null;
            }
        } finally {
            test.removeMonitor(cold);
            Activity full = browser;
            MainActivity main = workspace;
            test.ui(() -> {
                if (full != null && !full.isDestroyed()) full.finish();
                if (main != null && !main.isDestroyed()) main.finish();
                return null;
            });
        }
    }

    private static void tapLabel(Instrumentation test, String text, boolean hold) {
        long deadline = SystemClock.uptimeMillis() + 12_000;
        while (SystemClock.uptimeMillis() < deadline) {
            Rect bounds = labelBounds(test, text);
            if (bounds != null) {
                long down = SystemClock.uptimeMillis();
                for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
                    if (action == MotionEvent.ACTION_UP && hold) SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + 250L);
                    var event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0);
                    event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                    try { test.sendPointerSync(event); } finally { event.recycle(); }
                }
                return;
            }
            SystemClock.sleep(60);
        }
        throw new AssertionError("Visible browser control missing: " + text);
    }

    @SuppressWarnings("deprecation")
    private static Rect labelBounds(Instrumentation test, String text) {
        AccessibilityNodeInfo root = test.getUiAutomation().getRootInActiveWindow();
        if (root == null) return null;
        try {
            return TextUtils.equals(root.getPackageName(), test.getTargetContext().getPackageName())
                ? visibleLabel(root, text) : null;
        } finally { root.recycle(); }
    }

    /** Gecko publishes virtual child nodes. Its provider has no platform text-search implementation. */
    @SuppressWarnings("deprecation")
    private static Rect visibleLabel(AccessibilityNodeInfo node, String text) {
        if (node.isVisibleToUser() && (TextUtils.equals(text, node.getText())
                || TextUtils.equals(text, node.getContentDescription()))) {
            var bounds = new Rect();
            node.getBoundsInScreen(bounds);
            if (!bounds.isEmpty()) return bounds;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            var child = node.getChild(i);
            if (child == null) continue;
            try {
                var match = visibleLabel(child, text);
                if (match != null) return match;
            } finally { child.recycle(); }
        }
        return null;
    }
}
