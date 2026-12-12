package io.github.mymayankyadav.lemma.browser.mini;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.View;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * lemma-android #58 (AB58): Today and a relaunch were one blank colour while the UI dump still had the page. With no
 * mini browser page showing, nothing native may draw over the workspace WebView, and with only the bubble, only the
 * bubble draws. Each check draws the native layer in software and counts the pixels it would paint.
 */
public final class MiniBlankPanelInstrumentation {
    // No network: the page only has to exist as a Personal tab that the relaunch restores.
    private static final String UNREACHABLE = "https://example.invalid/lemma-58";

    private MiniBlankPanelInstrumentation() {}

    public static boolean run(Instrumentation instrumentation) throws Exception {
        try {
            Class.forName("org.lemma.browser.shell.mini.MiniBrowserView");
        } catch (ClassNotFoundException pinnedKitWithoutMini) {
            return false;
        }
        // A tab that an earlier fixture handed back would open on resume. A cold start has none.
        instrumentation.runOnMainSync(PersonalBrowserSession.INSTANCE::takeReturned);

        var cold = start(instrumentation, false, true);
        try {
            MiniBrowserLayer layer = awaitUncovered(instrumentation, cold);
            requireNothingDrawn(instrumentation, layer, "a cold start with no mini tab");
            String tabId = ui(instrumentation, () -> {
                var reply = new AtomicReference<JSONObject>();
                layer.peek(request("url", UNREACHABLE, "mode", "float", "from", "tutor"), reply::set);
                return reply.get() == null ? null : reply.get().optString("tabId", null);
            });
            require(tabId != null, "The fixture could not open a floating mini page");
            await(instrumentation, () -> shows(layer, MiniBrowserKit.Mode.FLOAT) && nativeLayer(layer).isShown(),
                    "The floating mini page did not draw in the native layer");
        } finally {
            finish(instrumentation, cold);
        }

        var relaunch = start(instrumentation, true, false);
        try {
            MiniBrowserLayer layer = awaitUncovered(instrumentation, relaunch);
            await(instrumentation, () -> shows(layer, MiniBrowserKit.Mode.BUBBLE) && nativeLayer(layer).isShown(),
                    "The relaunch did not restore the mini tab as its bubble");
            instrumentation.waitForIdleSync();
            int painted = ui(instrumentation, () -> paintedOutside(nativeLayer(layer), bubbleFrame(layer)));
            require(painted == 0, "lemma-android #58: with only the restored bubble, the native layer painted "
                    + painted + " pixels outside the bubble. A kit panel covers the workspace: the kit's floating "
                    + "companion frame is shown before any window was placed (see docs/current/A33.md).");
            ui(instrumentation, () -> {
                layer.closeBrowser(ignored -> {});
                return null;
            });
            await(instrumentation, () -> !shows(layer, MiniBrowserKit.Mode.BUBBLE), "The restored bubble did not close");
            requireNothingDrawn(instrumentation, layer, "closing the restored mini tab");
        } finally {
            finish(instrumentation, relaunch);
        }
        return true;
    }

    private static MiniBrowserHostInstrumentation.FixtureActivity start(Instrumentation instrumentation,
                                                                       boolean restore, boolean keep) {
        var intent = new Intent(instrumentation.getTargetContext(), MiniBrowserHostInstrumentation.FixtureActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(MiniBrowserHostInstrumentation.FixtureActivity.RESTORE_MEMBERSHIP, restore)
                .putExtra(MiniBrowserHostInstrumentation.FixtureActivity.KEEP_MEMBERSHIP, keep);
        return (MiniBrowserHostInstrumentation.FixtureActivity) instrumentation.startActivitySync(intent);
    }

    /** The next fixture must not start while this one's kit still owns the shared Personal tabs. */
    private static void finish(Instrumentation instrumentation, Activity activity) {
        instrumentation.runOnMainSync(activity::finish);
        long deadline = SystemClock.uptimeMillis() + 15_000;
        while (!activity.isDestroyed() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50);
        instrumentation.waitForIdleSync();
        require(activity.isDestroyed(), "The mini browser fixture did not close");
    }

    /** Waits until no workspace or native sheet covers the layer, when the old code always showed it. */
    private static MiniBrowserLayer awaitUncovered(Instrumentation instrumentation,
                                                   MiniBrowserHostInstrumentation.FixtureActivity fixture) {
        await(instrumentation, () -> fixture.layer != null && fixture.hasWindowFocus()
                && !((MiniBrowserHostState) declared(fixture.layer, "hostState")).isObscured(),
                "The workspace document never uncovered the mini browser layer");
        instrumentation.waitForIdleSync();
        return fixture.layer;
    }

    private static void requireNothingDrawn(Instrumentation instrumentation, MiniBrowserLayer layer, String when) {
        instrumentation.waitForIdleSync();
        int painted = ui(instrumentation, () -> paintedOutside(nativeLayer(layer), null));
        require(painted == 0, "lemma-android #58: after " + when + " the native layer painted " + painted
                + " pixels over the workspace with no mini page showing");
    }

    private static boolean shows(MiniBrowserLayer layer, MiniBrowserKit.Mode mode) {
        var snapshot = (MiniBrowserKit.Snapshot) declared(layer, "snapshot");
        return snapshot != null && snapshot.mode() == mode && snapshot.layout() != null
                && snapshot.layout().browser() != null;
    }

    private static View nativeLayer(MiniBrowserLayer layer) {
        return (View) ((MiniBrowserKit) declared(layer, "kit")).view().getParent();
    }

    /** The bubble's frame in the native layer, where the kit view sits at the origin. */
    private static Rect bubbleFrame(MiniBrowserLayer layer) {
        var frame = ((MiniBrowserKit.Snapshot) declared(layer, "snapshot")).layout().browser();
        float density = nativeLayer(layer).getResources().getDisplayMetrics().density;
        int edge = Math.round(2 * density);
        return new Rect(Math.round(frame.left() * density) - edge, Math.round(frame.top() * density) - edge,
                Math.round((frame.left() + frame.width()) * density) + edge,
                Math.round((frame.top() + frame.height()) * density) + edge);
    }

    /** Pixels the layer paints outside {@code allowed} (anywhere, if null). A hidden layer paints none. */
    private static int paintedOutside(View layer, Rect allowed) {
        if (!layer.isShown() || layer.getWidth() == 0 || layer.getHeight() == 0) return 0;
        Bitmap bitmap = Bitmap.createBitmap(layer.getWidth(), layer.getHeight(), Bitmap.Config.ARGB_8888);
        try {
            layer.draw(new Canvas(bitmap));
            int width = bitmap.getWidth();
            int[] row = new int[width];
            int painted = 0;
            for (int y = 0; y < bitmap.getHeight(); y++) {
                bitmap.getPixels(row, 0, width, 0, y, width, 1);
                for (int x = 0; x < width; x++) {
                    if (Color.alpha(row[x]) != 0 && (allowed == null || !allowed.contains(x, y))) painted++;
                }
            }
            return painted;
        } finally {
            bitmap.recycle();
        }
    }

    private static JSONObject request(Object... pairs) {
        var json = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) json.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException invalid) {
            throw new IllegalArgumentException(invalid);
        }
        return json;
    }

    private static Object declared(Object target, String name) {
        try {
            var field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (ReflectiveOperationException missing) {
            throw new AssertionError("MiniBrowserLayer has no field " + name, missing);
        }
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
}
