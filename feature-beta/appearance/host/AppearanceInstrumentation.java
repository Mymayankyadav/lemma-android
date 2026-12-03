package io.github.mymayankyadav.lemma.canary;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.ViewGroup;
import android.webkit.WebView;
import io.github.mymayankyadav.lemma.theme.CanaryAppearanceView;
import io.github.mymayankyadav.lemma.theme.R;
import io.github.mymayankyadav.lemma.tokens.LemmaColors;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.json.JSONArray;
import org.json.JSONObject;

public final class AppearanceInstrumentation extends Instrumentation {
    private static final String PACKAGE = "io.github.mymayankyadav.lemma.canary.preflight";
    private static final String SETTINGS = "#/settings?section=appearance";
    private static final String PREVIEW = "Open native appearance preview";
    private JSONObject palettes;
    private AppearanceActivity activity;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override public void onStart() {
        var result = new Bundle();
        int status = Activity.RESULT_CANCELED;
        String original = null;
        try {
            require(PACKAGE.equals(getTargetContext().getPackageName()), "Wrong installed package");
            try (var input = getContext().getAssets().open("core-palettes.json")) {
                palettes = new JSONObject(new String(input.readAllBytes(), StandardCharsets.UTF_8)).getJSONObject("palettes");
            }
            original = shell("cmd uimode night").trim().replaceFirst(".* ", "");
            systemNight(true);
            activity = (AppearanceActivity) startActivitySync(new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setClassName(PACKAGE, AppearanceActivity.class.getName())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            settings();
            verifyFonts();
            openPreview();
            rendered("auto", "warm", "warm-graphite", false);
            screenshot("warm-graphite");
            systemNight(false);
            rendered("auto", "warm", "warm-paper", false);
            screenshot("warm-paper");
            verifyContrastVariants("auto", "warm", "warm-paper");
            backToSettings();

            verifyFamily("Warm Graphite", "warm", "warm-graphite", "warm-paper");
            verifyFamily("Warm Graphite OLED", "warm-oled", "warm-graphite-oled", "warm-paper");
            verifyFamily("Catppuccin Latte Dark", "catppuccin", "catppuccin-latte-dark", "catppuccin-latte");
            verifyFamily("Catppuccin Latte Dark OLED", "catppuccin-oled", "catppuccin-latte-dark-oled", "catppuccin-latte");
            report("APPEARANCE_PALETTES four_auto_families six_palettes twelve_variants 96_contrast_pairs");

            selectFamily("Catppuccin Latte Dark OLED", "catppuccin-oled");
            assertRecreation();
            settings();
            openPreview();
            rendered("night", "catppuccin-oled", "catppuccin-latte-dark-oled", false);
            backToSettings();
            denyMalformedAndStale();
            report("APPEARANCE_LAUNCHER fresh_auto_warm_night settings_to_native explicit_modes recreation_restore");
            result.putString("stream", "\nAPPEARANCE_PASS\n");
            status = Activity.RESULT_OK;
        } catch (Exception | AssertionError failure) {
            result.putString("stream", "\n" + android.util.Log.getStackTraceString(failure) + "\n");
        } finally {
            if (activity != null) runOnMainSync(activity::finish);
            if (List.of("yes", "no", "auto", "custom").contains(original == null ? "" : original)) {
                try {
                    shell("cmd uimode night " + original);
                } catch (Exception failure) {
                    result.putString("stream", "\nCould not restore disposable device Night mode\n");
                    status = Activity.RESULT_CANCELED;
                }
            }
        }
        finish(status, result);
    }

    private void settings() throws Exception {
        if (!truth("location.hash === " + JSONObject.quote(SETTINGS))) {
            click("a[href='#/settings']", null);
            click("a[href='#/settings?section=appearance']", null);
        }
        waitFor("Appearance route", () -> truthUnchecked("location.hash === " + JSONObject.quote(SETTINGS)));
    }

    private void openPreview() throws Exception {
        click("button", PREVIEW);
        waitFor("native Compose view", () -> preview() != null);
    }

    private void backToSettings() throws Exception {
        sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        waitFor("Android Back to Appearance", () -> preview() == null
            && truthUnchecked("location.hash === " + JSONObject.quote(SETTINGS)));
    }

    private void selectFamily(String title, String family) throws Exception {
        chooseCoreAppearance("button[aria-label=" + JSONObject.quote(title) + "]", "night", family);
    }

    private void verifyFamily(String title, String family, String night, String day) throws Exception {
        selectFamily(title, family);
        openPreview();
        verifyContrastVariants("night", family, night);
        backToSettings();
        systemNight(true);
        chooseCoreAppearance("button:has([data-preview='day'])", "day", family);
        openPreview();
        if ("catppuccin".equals(family)) verifyContrastVariants("day", family, day);
        else rendered("day", family, day, false);
        backToSettings();
        chooseCoreAuto(family);
        openPreview();
        rendered("auto", family, night, false);
        systemNight(false);
        rendered("auto", family, day, false);
        backToSettings();
    }

    private void verifyContrastVariants(String mode, String family, String palette) throws Exception {
        var standard = rendered(mode, family, palette, false);
        assertContrast(standard);
        tap("contrast");
        var high = rendered(mode, family, palette, true);
        assertContrast(high);
    }

    private CanaryAppearanceView.Rendered rendered(String mode, String family, String palette, boolean high)
            throws Exception {
        final String id = palette + (high ? "-high" : "");
        try {
            waitFor("native " + mode + "/" + family + "/" + id, () -> {
                var current = preview();
                var state = current == null ? null : onMain(current::getRendered);
                return state != null && mode.equals(state.getMode()) && family.equals(state.getFamily())
                    && id.equals(state.getPalette());
            });
        } catch (AssertionError failure) {
            var current = preview();
            var state = current == null ? null : onMain(current::getRendered);
            String observed = state == null ? "no native preview" :
                state.getMode() + "/" + state.getFamily() + "/" + state.getPalette();
            throw new AssertionError(failure.getMessage() + ". Native preview rendered " + observed, failure);
        }
        var state = onMain(preview()::getRendered);
        var expected = palettes.getJSONObject(id);
        for (var entry : colors(state.getColors()).entrySet()) {
            require(entry.getValue().intValue() == Color.parseColor(expected.getString(entry.getKey())),
                id + " differs from exact Core reference for " + entry.getKey());
        }
        return state;
    }

    private static LinkedHashMap<String, Long> colors(LemmaColors c) {
        var values = new LinkedHashMap<String, Long>();
        values.put("surface.page", c.getSurfacePage());
        values.put("surface.raised", c.getSurfaceRaised());
        values.put("text.primary", c.getTextPrimary());
        values.put("text.secondary", c.getTextSecondary());
        values.put("text.tertiary", c.getTextTertiary());
        values.put("text.on-action", c.getTextOnAction());
        values.put("action.bg", c.getActionBg());
        values.put("action.hover", c.getActionHover());
        values.put("action.pressed", c.getActionPressed());
        values.put("focus.ring", c.getFocusRing());
        values.put("border.default", c.getBorderDefault());
        values.put("border.strong", c.getBorderStrong());
        values.put("link.fg", c.getLinkFg());
        return values;
    }

    private static void assertContrast(CanaryAppearanceView.Rendered state) {
        var c = state.getColors();
        checkContrast(c.getTextPrimary(), c.getSurfacePage(), 4.5, state);
        checkContrast(c.getTextSecondary(), c.getSurfaceRaised(), 4.5, state);
        checkContrast(c.getLinkFg(), c.getSurfacePage(), 4.5, state);
        checkContrast(c.getTextOnAction(), c.getActionBg(), 4.5, state);
        checkContrast(c.getTextOnAction(), c.getActionHover(), 4.5, state);
        checkContrast(c.getTextOnAction(), c.getActionPressed(), 4.5, state);
        checkContrast(c.getFocusRing(), c.getSurfacePage(), 3, state);
        checkContrast(c.getBorderDefault(), c.getSurfaceRaised(), 3, state);
    }

    private static void checkContrast(long a, long b, double threshold, CanaryAppearanceView.Rendered state) {
        double first = luminance(a);
        double second = luminance(b);
        require((Math.max(first, second) + .05) / (Math.min(first, second) + .05) >= threshold,
            state.getPalette() + " contrast failed for " + Long.toHexString(a) + "/" + Long.toHexString(b));
    }

    private static double luminance(long color) {
        require(color >>> 24 == 255, "Contrast role must be opaque");
        return .2126 * channel(color >>> 16) + .7152 * channel(color >>> 8) + .0722 * channel(color);
    }

    private static double channel(long value) {
        double component = (value & 255) / 255.0;
        return component <= .04045 ? component / 12.92 : Math.pow((component + .055) / 1.055, 2.4);
    }

    private void denyMalformedAndStale() throws Exception {
        String before = new JSONArray("[" + evaluate("window.lemmaAppearanceGeneration") + "]").getString(0);
        String valid = "1|" + before + "|day|warm";
        String page = "https://localhost/lemma/?demo=1" + SETTINGS;
        String document = AppearanceRequest.document(page);
        require(AppearanceRequest.read(valid, Uri.parse(AppearanceActivity.ORIGIN), true, page, document, before) != null,
            "Negative test control did not pass decoder");
        require(AppearanceRequest.read(valid, Uri.parse("https://foreign.invalid"), true, page, document, before) == null
                && AppearanceRequest.read(valid, Uri.parse(AppearanceActivity.ORIGIN), false, page, document, before) == null
                && AppearanceRequest.read(valid, Uri.parse(AppearanceActivity.ORIGIN), true, page, document, null) == null,
            "Foreign origin, iframe or unavailable transport passed the installed admission check");
        for (String input : List.of("", valid + "|extra", "2" + valid.substring(1), valid + "\n",
                "1|" + before + "|bogus|warm", "1|" + before + "|day|bogus",
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdefx")) {
            send(input);
        }
        require(truth("""
            (() => {
              window.appearanceFrameBlocked = false;
              window.addEventListener('securitypolicyviolation', event => {
                if (event.effectiveDirective === 'frame-src') window.appearanceFrameBlocked = true;
              });
              const frame=document.createElement('iframe');
              frame.setAttribute('sandbox','');
              frame.src='https://foreign.invalid/';
              document.body.append(frame);
              return true;
            })()
            """), "Failed to exercise the foreign synthetic frame");
        waitFor("CSP rejected the foreign frame", () -> truthUnchecked("window.appearanceFrameBlocked === true"));
        require(truth("!document.querySelector('iframe[sandbox]')?.contentDocument"), "Frame became same-origin");
        assertClosed("malformed messages and blocked frame");

        require(truth("location.hash='#/projects'; true"), "Could not navigate off Appearance");
        send(valid);
        assertClosed("outside Appearance");
        require(truth("location.hash=" + JSONObject.quote(SETTINGS) + "; true"), "Could not revisit Appearance");
        require(truth("location.reload(); true"), "Could not reload the document");
        waitFor("fresh generation", () -> truthUnchecked(
            "!!window.lemmaAppearanceGeneration && window.lemmaAppearanceGeneration !== " + JSONObject.quote(before)));
        send(valid);
        assertClosed("stale same-origin document generation");
        openPreview();
        backToSettings();
        report("APPEARANCE_DENIAL malformed oversized unknown wrong_route foreign_origin foreign_frame stale_generation unavailable");
    }

    private void send(String payload) throws Exception {
        require(truth("window.lemmaAppearance.postMessage(" + JSONObject.quote(payload) + "); true"),
            "Could not exercise installed appearance transport");
    }

    private void assertClosed(String cause) {
        long deadline = SystemClock.elapsedRealtime() + 500;
        do {
            require(preview() == null, "Unexpected native preview after " + cause);
            SystemClock.sleep(75);
        } while (SystemClock.elapsedRealtime() < deadline);
    }

    private void assertRecreation() throws Exception {
        var first = activity;
        var replacement = new AtomicReference<AppearanceActivity>();
        var application = first.getApplication();
        var observer = new Application.ActivityLifecycleCallbacks() {
            public void onActivityResumed(Activity resumed) {
                if (resumed instanceof AppearanceActivity appearance && resumed != first) replacement.set(appearance);
            }
            public void onActivityCreated(Activity a, Bundle b) {}
            public void onActivityStarted(Activity a) {}
            public void onActivityPaused(Activity a) {}
            public void onActivityStopped(Activity a) {}
            public void onActivitySaveInstanceState(Activity a, Bundle b) {}
            public void onActivityDestroyed(Activity a) {}
        };
        runOnMainSync(() -> {
            application.registerActivityLifecycleCallbacks(observer);
            first.recreate();
        });
        try {
            waitFor("new resumed Activity", () -> replacement.get() != null);
            activity = replacement.get();
        } finally {
            runOnMainSync(() -> application.unregisterActivityLifecycleCallbacks(observer));
        }
    }

    private void verifyFonts() {
        var ids = List.of(R.font.body_regular, R.font.body_semibold, R.font.display_medium, R.font.display_italic,
            R.font.math_regular, R.font.math_italic, R.font.numbers_regular);
        var probes = List.of("Study review 42", "iii", "WWW", "f(x) = x + 1");
        var paint = new Paint();
        paint.setTextSize(36);
        var metrics = new HashSet<List<Float>>();
        var fallback = probes.stream().map(paint::measureText).collect(Collectors.toList());
        for (int id : ids) {
            paint.setTypeface(activity.getResources().getFont(id));
            var found = probes.stream().map(paint::measureText).collect(Collectors.toList());
            require(!fallback.equals(found) && metrics.add(found), "Font missing or duplicate");
        }
        require(paint.measureText("iii") == paint.measureText("WWW"), "Numbers font was not monospaced");
        report("APPEARANCE_FONTS seven_distinct_faces");
    }

    private void screenshot(String id) throws Exception {
        var view = preview();
        waitFor("paint sample placement", () -> onMain(() -> view.sampleRegion("action")) != null);
        waitForIdleSync();
        var result = new AtomicReference<Integer>();
        var copied = new CountDownLatch(1);
        Bitmap bitmap = onMain(() -> {
            var window = activity.getWindow();
            var decor = window.getDecorView();
            var image = Bitmap.createBitmap(decor.getWidth(), decor.getHeight(), Bitmap.Config.ARGB_8888);
            PixelCopy.request(window, image, code -> {
                result.set(code);
                copied.countDown();
            }, new Handler(Looper.getMainLooper()));
            return image;
        });
        try {
            require(copied.await(20, TimeUnit.SECONDS) && result.get() == PixelCopy.SUCCESS, "PixelCopy failed");
            List<String> shapes = List.of("page", "panel", "action");
            List<String> roles = List.of("surface.page", "surface.raised", "action.bg");
            double[] fractions = {.02, .92, .90};
            for (int index = 0; index < roles.size(); index++) {
                String shape = shapes.get(index);
                var area = onMain(() -> view.sampleRegion(shape));
                int x = (int) (area.left + area.width() * fractions[index]);
                int y = index == 0 ? area.top + area.height() / 8 : area.centerY();
                require(bitmap.getPixel(x, y) == Color.parseColor(palettes.getJSONObject(id).getString(roles.get(index))),
                    id + " screenshot differs for " + roles.get(index));
            }
            var directory = activity.getExternalFilesDir(null);
            require(directory != null, "No disposable screenshot directory");
            try (var output = new java.io.FileOutputStream(new java.io.File(directory, id + ".png"))) {
                require(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output), "Screenshot encoding failed");
            }
        } finally {
            bitmap.recycle();
        }
        report("APPEARANCE_SCREENSHOT " + id + " page_panel_action_match");
    }

    private void tap(String role) throws Exception {
        var view = preview();
        waitFor("touch bounds for " + role, () -> onMain(() -> view.sampleRegion(role)) != null);
        var area = onMain(() -> view.sampleRegion(role));
        int[] origin = new int[2];
        runOnMainSync(() -> activity.getWindow().getDecorView().getLocationOnScreen(origin));
        touch(area.centerX() + origin[0], area.centerY() + origin[1]);
    }

    private void touch(float x, float y) {
        long start = SystemClock.uptimeMillis();
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            var event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0);
            try {
                event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                sendPointerSync(event);
            } finally {
                event.recycle();
            }
        }
    }

    private void chooseCoreAppearance(String selector, String mode, String family) throws Exception {
        String query = JSONObject.quote(selector);
        require(truth("""
            (() => {
              const control=document.querySelector(%s);
              if(!control || control.disabled) return false;
              control.scrollIntoView({block:'center',behavior:'instant'});
              return true;
            })()
            """.formatted(query)), "Could not locate the Core appearance radio " + selector);
        var point = new AtomicReference<String>();
        waitFor("visible Core appearance radio " + selector, () -> {
            try {
                point.set(evaluate("""
                    (() => {
                      const control=document.querySelector(%s);
                      if(!control || control.disabled) return null;
                      const rect=control.getBoundingClientRect();
                      const left=Math.max(0,rect.left), right=Math.min(innerWidth,rect.right);
                      const top=Math.max(0,rect.top), bottom=Math.min(innerHeight,rect.bottom);
                      if(right>left && bottom>top){
                        for(const horizontal of [.5,.25,.75]) for(const vertical of [.5,.25,.75]){
                          const x=left+(right-left)*horizontal, y=top+(bottom-top)*vertical;
                          if(control.contains(document.elementFromPoint(x,y)))return [x,y,innerWidth];
                        }
                      }
                      control.scrollIntoView({block:'center',behavior:'instant'});
                      return null;
                    })()
                    """.formatted(query)));
                return point.get() != null && point.get().startsWith("[");
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        });
        var coords = new JSONArray(point.get());
        int[] origin = new int[2];
        int width = onMain(() -> {
            WebView view = activity.getBridge().getWebView();
            view.getLocationOnScreen(origin);
            return view.getWidth();
        });
        double scale = width / coords.getDouble(2);
        touch((float) (origin[0] + coords.getDouble(0) * scale), (float) (origin[1] + coords.getDouble(1) * scale));
        expectCoreChoice(mode, family);
    }

    private void chooseCoreAuto(String family) throws Exception {
        runOnMainSync(() -> activity.getBridge().getWebView().requestFocus());
        waitFor("selected Day radio keyboard focus", () -> truthUnchecked("""
            (() => {
              const control=document.querySelector("button[aria-checked=true]:has([data-preview=day])");
              if(!control || control.disabled) return false;
              control.focus();
              return document.activeElement === control;
            })()
            """));
        // Core's roving radio keyboard action moves from Day to Auto and applies the choice.
        sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT);
        expectCoreChoice("auto", family);
    }

    private void expectCoreChoice(String mode, String family) throws Exception {
        String preference = """
            (() => {
              const choice=JSON.parse(localStorage.getItem('lemma.ui')||'{}');
              return [choice.mode||'auto',choice.family||'warm'];
            })()
            """;
        String expected = new JSONArray(List.of(mode, family)).toString();
        try {
            waitFor("Core stored " + mode + "/" + family,
                () -> truthUnchecked("JSON.stringify(" + preference + ") === " + JSONObject.quote(expected)));
        } catch (AssertionError failure) {
            throw new AssertionError(failure.getMessage() + ". Core stored " + evaluate(preference), failure);
        }
    }

    private void click(String selector, String text) throws Exception {
        String script = """
            (() => {
              const label = %s;
              const control = [...document.querySelectorAll(%s)].find(node =>
                node.getClientRects().length && !node.closest('[inert]') && !node.disabled &&
                (!label || node.textContent.trim() === label));
              const target = control instanceof HTMLLabelElement ? control.control : control;
              target?.focus();
              return !!target && document.activeElement === target;
            })()
            """.formatted(text == null ? "null" : JSONObject.quote(text), JSONObject.quote(selector));
        waitFor("focus " + (text == null ? selector : text), () -> truthUnchecked(script));
        sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER);
    }

    private CanaryAppearanceView preview() {
        return onMain(() -> {
            ViewGroup parent = activity.findViewById(android.R.id.content);
            for (int index = 0; index < parent.getChildCount(); index++) {
                if (parent.getChildAt(index) instanceof CanaryAppearanceView view) return view;
            }
            return null;
        });
    }

    private String evaluate(String script) throws Exception {
        var result = new AtomicReference<String>();
        var ready = new CountDownLatch(1);
        runOnMainSync(() -> {
            WebView view = activity.getBridge().getWebView();
            view.evaluateJavascript(script, value -> {
                result.set(value);
                ready.countDown();
            });
        });
        require(ready.await(10, TimeUnit.SECONDS), "WebView did not evaluate test observation");
        return result.get();
    }

    private boolean truth(String script) throws Exception {
        return "true".equals(evaluate(script));
    }

    private boolean truthUnchecked(String script) {
        try {
            return truth(script);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private <T> T onMain(Supplier<T> read) {
        var result = new AtomicReference<T>();
        runOnMainSync(() -> result.set(read.get()));
        return result.get();
    }

    private String shell(String command) throws Exception {
        try (var input = new ParcelFileDescriptor.AutoCloseInputStream(getUiAutomation().executeShellCommand(command))) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private void systemNight(boolean wanted) throws Exception {
        String mode = wanted ? "yes" : "no";
        shell("cmd uimode night " + mode);
        require(shell("cmd uimode night").trim().endsWith(" " + mode), "Android did not apply Night mode " + mode);
        if (activity != null) {
            int expected = wanted ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO;
            waitFor("Android Activity Night configuration " + mode, () -> onMain(() ->
                (activity.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == expected));
        }
    }

    private static void waitFor(String label, java.util.function.BooleanSupplier condition) {
        long limit = SystemClock.elapsedRealtime() + 25_000;
        do {
            if (condition.getAsBoolean()) return;
            SystemClock.sleep(100);
        } while (SystemClock.elapsedRealtime() < limit);
        throw new AssertionError("Timed out waiting for " + label);
    }

    private static void require(boolean valid, String why) {
        if (!valid) throw new AssertionError(why);
    }

    private void report(String value) {
        var state = new Bundle();
        state.putString("stream", value + "\n");
        sendStatus(0, state);
    }
}
