package io.github.mymayankyadav.lemma.canary;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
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
import android.view.WindowInsets;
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

public final class AppearanceInstrumentation extends RecoveryInstrumentation {
    private static final String PACKAGE = "io.github.mymayankyadav.lemma.canary.preflight";
    private static final String SETTINGS = "#/settings?section=appearance";
    private static final String PREVIEW = "Open native appearance preview";
    private static final String WARM_GRAPHITE = "button[aria-label='Warm Graphite']";
    private static final String AUTO = "button:has([data-preview='auto'])";
    private JSONObject palettes;
    private AppearanceActivity activity;

    @Override protected String defaultScenario() { return "regression"; }

    @Override protected Class<AppearanceActivity> launcher() { return AppearanceActivity.class; }

    @Override public void onStart() {
        if (List.of("missing", "failed", "dirty-pad").contains(scenario)) {
            super.onStart();
            return;
        }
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
            if (scenario.startsWith("workflow-")) {
                new NativeWorkflowsInstrumentation(this, activity).run(scenario.substring("workflow-".length()));
            } else if ("pad-restore".equals(scenario)) {
                new PadRestoreInstrumentation(this, activity).run();
            } else if ("pad-restore-reopen".equals(scenario)) {
                new PadRestoreInstrumentation(this, activity).reopen();
            } else if ("pad-save".equals(scenario)) {
                new PadSaveInstrumentation(this, activity).run();
                retirePadSaveTask();
            } else if ("split-touch".equals(scenario)) {
                splitEntryAndTouches();
            } else {
                require("regression".equals(scenario), "Unknown appearance test scenario");
                regression();
            }
            result.putString("stream", "\nAPPEARANCE_PASS\n");
            status = Activity.RESULT_OK;
        } catch (Exception | AssertionError failure) {
            result.putString("stream", "\n" + android.util.Log.getStackTraceString(failure) + "\n");
        } finally {
            if (activity != null && !onMain(activity::isDestroyed)) runOnMainSync(activity::finish);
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

    private void retirePadSaveTask() {
        int taskId = onMain(activity::getTaskId);
        var manager = getTargetContext().getSystemService(ActivityManager.class);
        require(manager != null && taskId >= 0, "Could not identify the Save As task for teardown");
        runOnMainSync(activity::finishAndRemoveTask);
        waitFor("Save As activity destruction and task removal " + taskId, () -> onMain(activity::isDestroyed)
            && manager.getAppTasks().stream().noneMatch(task -> task.getTaskInfo().taskId == taskId));
        report("PAD_SAVE_TASK_RETIRED task=" + taskId);
    }

    private void regression() throws Exception {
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
    }

    private void splitEntryAndTouches() throws Exception {
        waitFor("foreground launcher", () -> onMain(activity::hasWindowFocus));
        click("a[href='#/settings']", null);
        waitFor("bare split Settings with an Appearance entry", () -> truthUnchecked("""
            location.hash === '#/settings' && innerWidth >= 840 &&
            !!document.querySelector('main.v7-settings[data-split] .v7-settings-pane') &&
            [...document.querySelectorAll(".v7-settings-pane a[href='#/settings?section=appearance']")]
              .some(link => link.textContent.trim() === 'Open Appearance')
            """));
        require(truth("""
            ![...document.querySelectorAll('.v7-settings-pane button')]
              .some(button => !button.disabled && button.textContent.trim() === 'Open native appearance preview')
            """), "Bare Settings offered an enabled native preview");
        waitFor("native-owned bare Settings document", () -> truthUnchecked("!!window.lemmaAppearanceGeneration"));
        require(truth("""
            window.lemmaAppearance.postMessage('1|' + window.lemmaAppearanceGeneration + '|day|warm'); true
            """), "Could not exercise the bare-route native gate");
        assertClosed("a valid appearance payload on the bare Settings route");
        click(".v7-settings-pane a[href='#/settings?section=appearance']", "Open Appearance");
        waitFor("split-pane link reached canonical Appearance", () -> truthUnchecked(
            "location.hash === " + JSONObject.quote(SETTINGS)));
        openPreview();
        rendered("auto", "warm", "warm-graphite", false);
        report("APPEARANCE_SPLIT bare_settings_link canonical_preview bare_route_denied");

        systemNight(false);
        rendered("auto", "warm", "warm-paper", false);
        backToSettings();
        touchCoreRadio(WARM_GRAPHITE, "warm-graphite", "night");
        openPreview();
        rendered("night", "warm", "warm-graphite", false);
        report("APPEARANCE_TOUCH warm_graphite trusted_touch persisted_night_warm native_warm_graphite");
        backToSettings();

        touchCoreRadio(AUTO, "auto", "auto");
        openPreview();
        rendered("auto", "warm", "warm-paper", false);
        systemNight(true);
        rendered("auto", "warm", "warm-graphite", false);
        report("APPEARANCE_TOUCH auto trusted_touch persisted_auto_warm native_follows_system");
        backToSettings();
    }

    record WebGeometry(Rect visible, int x, int y, int width, int height) {}

    WebGeometry visibleWebView() {
        return onMain(() -> {
            WebView view = activity.getBridge().getWebView();
            if (!activity.hasWindowFocus() || !view.isShown()) return null;
            var area = new Rect();
            if (!view.getGlobalVisibleRect(area)) return null;
            var rootOrigin = new int[2];
            view.getRootView().getLocationOnScreen(rootOrigin);
            area.offset(rootOrigin[0], rootOrigin[1]);
            var origin = new int[2];
            view.getLocationOnScreen(origin);
            return new WebGeometry(area, origin[0], origin[1], view.getWidth(), view.getHeight());
        });
    }

    void waitForDrawnWebView(String subject) throws InterruptedException {
        waitFor("visible foreground WebView for " + subject, () -> visibleWebView() != null);
        var drawn = new CountDownLatch(1);
        runOnMainSync(() -> activity.getBridge().getWebView().postVisualStateCallback(0,
            new WebView.VisualStateCallback() {
                @Override public void onComplete(long requestId) { drawn.countDown(); }
            }));
        require(drawn.await(10, TimeUnit.SECONDS), "No drawn WebView frame for " + subject);
    }

    private void touchCoreRadio(String selector, String name, String expectedMode) throws Exception {
        String query = JSONObject.quote(selector);
        waitFor("scroll the named " + name + " radio", () -> truthUnchecked("""
            (() => {
              const button=document.querySelector(%s);
              if (!button || button.disabled || button.closest('[inert]')) return false;
              button.scrollIntoView({block:'center',inline:'nearest',behavior:'instant'});
              return true;
            })()
            """.formatted(query)));
        waitForDrawnWebView(name);
        String probe = """
            (() => {
              const button=document.querySelector(%s), v=window.visualViewport;
              if (!button || !v) return {available:false};
              const r=button.getBoundingClientRect();
              const left=Math.max(r.left,0), right=Math.min(r.right,v.width);
              const top=Math.max(r.top,0), bottom=Math.min(r.bottom,v.height);
              const geometry={rect:[r.left,r.top,r.right,r.bottom],
                viewport:[v.width,v.height,v.offsetLeft,v.offsetTop,v.scale],
                layoutWidth:innerWidth,dpr:devicePixelRatio};
              if (right<=left || bottom<=top) return geometry;
              for (const fx of [.5,.25,.75]) for (const fy of [.5,.25,.75]) {
                const x=left+(right-left)*fx,y=top+(bottom-top)*fy;
                const hit=document.elementFromPoint(x,y);
                if (button.contains(hit)) return {...geometry, point:[x,y], hit:hit.tagName};
              }
              return geometry;
            })()
            """.formatted(query);
        var sample = new AtomicReference<JSONObject>();
        var screen = new AtomicReference<WebGeometry>();
        try {
            waitFor("settled owned hit on " + name, () -> {
                try {
                    var measurement = new JSONObject(evaluate(probe));
                    var previous = sample.getAndSet(measurement);
                    var area = visibleWebView();
                    var previousArea = screen.getAndSet(area);
                    return previous != null && measurement.has("point") && measurement.toString().equals(previous.toString())
                        && area != null && area.equals(previousArea);
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
            });
        } catch (AssertionError failure) {
            throw new AssertionError(failure.getMessage() + " geometry=" + sample.get() + " WebView=" + screen.get(), failure);
        }
        var geometry = sample.get();
        var area = screen.get();
        var viewport = geometry.getJSONArray("viewport");
        double pixelRatio = geometry.getDouble("dpr");
        require(viewport.getDouble(2) == 0 && viewport.getDouble(3) == 0 && viewport.getDouble(4) == 1
                && Math.abs(geometry.getDouble("layoutWidth") * pixelRatio - area.width()) <= 3,
            "Unexpected viewport mapping for " + name + " geometry=" + geometry + " WebView=" + area);
        var point = geometry.getJSONArray("point");
        int x = (int) Math.round(area.x() + point.getDouble(0) * pixelRatio);
        int y = (int) Math.round(area.y() + point.getDouble(1) * pixelRatio);
        require(area.visible().contains(x, y), "Mapped point falls outside the visible WebView: " + area);

        require(truth("""
            (() => {
              const button=document.querySelector(%s);
              if (!button) return false;
              window.appearanceTouchProbe?.abort();
              const observer=new AbortController(), hits={};
              window.appearanceTouchProbe=observer;
              window.appearanceTouchHits=hits;
              for (const kind of ['pointerdown','click']) document.addEventListener(kind,event=>{
                hits[kind]={owned:button.contains(event.target), trusted:event.isTrusted,
                  type:event.pointerType||'', tag:event.target.tagName, point:[event.clientX,event.clientY]};
              },{capture:true,signal:observer.signal});
              return true;
            })()
            """.formatted(query)), "Could not observe the owned touch on " + name);
        try {
            require(area.equals(visibleWebView()), "The measured WebView moved before the Android touch");
            dispatchFingerTap(x, y);
            waitFor("trusted Android touch and activation of " + name, () -> truthUnchecked("""
                (() => {
                  const {pointerdown:down,click}=window.appearanceTouchHits||{};
                  return down?.owned===true && down.trusted && down.type==='touch' && click?.owned===true && click.trusted;
                })()
                """));
            expectCoreChoice(expectedMode, "warm");
            report("APPEARANCE_HIT " + name + " webview=" + area + " geometry=" + geometry
                + " pixels=[" + x + "," + y + "] events=" + evaluate("window.appearanceTouchHits"));
        } catch (AssertionError failure) {
            throw new AssertionError(failure.getMessage() + " WebView=" + area + " geometry=" + geometry
                + " pixels=[" + x + "," + y + "] events=" + evaluate("window.appearanceTouchHits")
                + " Android=" + androidTouchState(), failure);
        } finally {
            evaluate("window.appearanceTouchProbe?.abort(); delete window.appearanceTouchProbe; delete window.appearanceTouchHits");
        }
    }

    String androidTouchState() throws Exception {
        String insets = onMain(() -> {
            var decor = activity.getWindow().getDecorView();
            var view = activity.getBridge().getWebView();
            var root = decor.getRootWindowInsets();
            return "windowFocus=" + decor.hasWindowFocus() + ", webViewFocus=" + view.hasFocus()
                + ", imeVisible=" + (root != null && root.isVisible(WindowInsets.Type.ime()))
                + ", imeBottom=" + (root == null ? -1 : root.getInsets(WindowInsets.Type.ime()).bottom);
        });
        var state = new StringBuilder(insets);
        for (String line : shell("dumpsys window windows").split("\n")) {
            String detail = line.trim();
            if (detail.startsWith("mCurrentFocus=") || detail.startsWith("mImeInputTarget=")
                || detail.startsWith("mImeLayeringTarget=") || detail.startsWith("mImeControlTarget=")) {
                state.append(", ").append(detail);
            }
        }
        return state.toString();
    }

    void dispatchFingerTap(int x, int y) {
        var finger = new MotionEvent.PointerProperties();
        finger.id = 0;
        finger.toolType = MotionEvent.TOOL_TYPE_FINGER;
        var coords = new MotionEvent.PointerCoords();
        coords.x = x;
        coords.y = y;
        coords.pressure = 1;
        coords.size = 1;
        long downTime = SystemClock.uptimeMillis();
        for (int action : new int[] { MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP }) {
            var event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 1,
                new MotionEvent.PointerProperties[] {finger}, new MotionEvent.PointerCoords[] {coords},
                0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
            try {
                require(getUiAutomation().injectInputEvent(event, true), "Android refused the touchscreen event " + action);
            } finally {
                event.recycle();
            }
            if (action == MotionEvent.ACTION_DOWN) {
                SystemClock.sleep(50);
                coords.pressure = 0;
            }
        }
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
        chooseCoreAppearance("button:has([data-preview='auto'])", "auto", family);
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
        waitFor("native observation of the Paths route", () -> onMain(() -> {
            String url = activity.getBridge().getWebView().getUrl();
            return url != null && url.endsWith("#/projects");
        }));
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

    void touch(float x, float y) {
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
        // Invoke the actual Settings control in the installed document. The assertions
        // below observe Core persistence and the separate native render.
        waitFor("activate the Core appearance radio " + selector, () -> truthUnchecked("""
            (() => {
              const control=document.querySelector(%s);
              if(!control || control.disabled || !control.getClientRects().length || control.closest('[inert]'))
                return false;
              control.click();
              return true;
            })()
            """.formatted(JSONObject.quote(selector))));
        expectCoreChoice(mode, family);
    }

    private void expectCoreChoice(String mode, String family) throws Exception {
        String preference = """
            (() => {
              const choice=JSON.parse(localStorage.getItem('lemma.ui')||'{}');
              return [choice.mode||null,choice.family||'warm'];
            })()
            """;
        String expected = new JSONArray(List.of(mode, family)).toString();
        try {
            waitFor("Core stored " + mode + "/" + family,
                () -> truthUnchecked("JSON.stringify(" + preference + ") === " + JSONObject.quote(expected)));
            waitFor("Core painted the selected mode " + mode, () -> truthUnchecked(
                "document.documentElement.dataset.appearanceMode === " + JSONObject.quote(mode)
                + " && !document.documentElement.hasAttribute('data-v7-theme-turn')"));
        } catch (AssertionError failure) {
            throw new AssertionError(failure.getMessage() + ". Core stored " + evaluate(preference), failure);
        }
    }

    void click(String selector, String text) throws Exception {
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

    String evaluate(String script) throws Exception {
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

    boolean truth(String script) throws Exception {
        return "true".equals(evaluate(script));
    }

    boolean truthUnchecked(String script) {
        try {
            return truth(script);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    <T> T onMain(Supplier<T> read) {
        var result = new AtomicReference<T>();
        runOnMainSync(() -> result.set(read.get()));
        return result.get();
    }

    String shell(String command) throws Exception {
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

    static void waitFor(String label, java.util.function.BooleanSupplier condition) {
        long limit = SystemClock.elapsedRealtime() + 25_000;
        do {
            if (condition.getAsBoolean()) return;
            SystemClock.sleep(100);
        } while (SystemClock.elapsedRealtime() < limit);
        throw new AssertionError("Timed out waiting for " + label);
    }

    static void require(boolean valid, String why) {
        if (!valid) throw new AssertionError(why);
    }

    void report(String value) {
        var state = new Bundle();
        state.putString("stream", value + "\n");
        sendStatus(0, state);
    }
}
