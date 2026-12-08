package io.github.mymayankyadav.lemma.browser.session.fixture;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.ContextWrapper;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.autofill.AutofillManager;
import io.github.mymayankyadav.lemma.browser.securefill.AndroidPasswordFill;
import io.github.mymayankyadav.lemma.browser.session.BrowserSafetyPolicy;
import io.github.mymayankyadav.lemma.browser.session.TrustedBrowserPrompt;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import kotlin.Unit;
import org.mozilla.geckoview.Autofill;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.GeckoView;

/** Exercises the Android host's request and picker ownership on a real Gecko password field. */
public final class PasswordFillInstrumentation extends Instrumentation {
    private static final String TEST_PACKAGE = "io.github.mymayankyadav.lemma.browser.test";
    private String mode;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        mode = arguments == null ? "" : arguments.getString("mode", "");
        start();
    }

    @Override public void onStart() {
        var result = new Bundle();
        int status = Activity.RESULT_CANCELED;
        Activity activity = null;
        try {
            var target = getTargetContext();
            if (!TEST_PACKAGE.equals(getContext().getPackageName()) || !TEST_PACKAGE.equals(target.getPackageName())) {
                throw new AssertionError("The password fixture must run inside the Canary browser test APK");
            }
            var fixture = (BrowserSessionPresetInstrumentation.FixtureActivity) startActivitySync(
                    new Intent(target, BrowserSessionPresetInstrumentation.FixtureActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            activity = fixture;
            if ("postcheck".equals(mode)) {
                InstalledGuardPostCheck.verify(this, activity);
                result.putString("stream", "A19_INSTALLED_SECURE_FILL_NETWORK_POSTCHECK_PASS");
            } else if ("picker".equals(mode)) {
                verifyPicker(fixture);
                result.putString("stream", "A19_PASSWORD_PICKER_PASS");
            } else {
                verify(activity);
                result.putString("stream", "A19_PASSWORD_MANAGER_UNAVAILABLE_AND_STALE_TARGET_PASS");
            }
            status = Activity.RESULT_OK;
        } catch (Exception | AssertionError failed) {
            result.putString("stream", failed.toString());
        } finally {
            if (activity != null) runOnMainSync(activity::finish);
            finish(status, result);
        }
    }

    private void verify(Activity activity) {
        // Run this fixture on API 30 as well as 36: default-off session admission must not call Set.copyOf.
        var disabled = BrowserSafetyPolicy.denied();
        if (disabled.allowsCode("https://fixture.invalid") || disabled.allowsPassword("https://fixture.invalid")) {
            throw new AssertionError("Default-off browser safety opened secret authority");
        }
        var lookups = new AtomicInteger();
        String service = activity.getSystemServiceName(AutofillManager.class);
        var services = new ContextWrapper(activity) {
            @Override public Object getSystemService(String name) {
                if (!name.equals(service)) return super.getSystemService(name);
                lookups.incrementAndGet();
                return null;
            }
        };
        var gecko = new GeckoView[1];
        var session = new GeckoSession(new GeckoSessionSettings.Builder().usePrivateMode(true).build());
        try {
            runOnMainSync(() -> {
                gecko[0] = new GeckoView(services);
                gecko[0].setAutofillEnabled(false);
                gecko[0].setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
                activity.setContentView(gecko[0]);
                session.open(GeckoRuntime.getDefault(activity.getApplicationContext()));
                gecko[0].setSession(session);
                gecko[0].requestFocus();
                session.loadUri("data:text/html," + Uri.encode("<!doctype html><form><label>Password "
                        + "<input type=password autocomplete=current-password autofocus></label></form>"));
            });
            int id = waitForPassword(gecko[0], session);

            runOnMainSync(() -> {
                var fill = new AndroidPasswordFill(activity, () -> gecko[0], tab -> "t1".equals(tab) ? session : null);
                try {
                    int before = lookups.get();
                    var pending = new CompletableFuture<Unit>();
                    var ended = CompletableFuture.completedFuture(Unit.INSTANCE);
                    if (fill.request("t2", id, () -> true, () -> true, pending).toCompletableFuture().join()
                            || fill.request("t1", id + 1, () -> true, () -> true, pending).toCompletableFuture().join()
                            || fill.request("t1", id, () -> false, () -> true, pending).toCompletableFuture().join()
                            || fill.request("t1", id, () -> true, () -> false, pending).toCompletableFuture().join()
                            || fill.request("t1", id, () -> true, () -> true, ended).toCompletableFuture().join()
                            || lookups.get() != before) {
                        throw new AssertionError("A stale, disabled or ended request reached Android Autofill");
                    }
                    if (fill.request("t1", id, () -> true, () -> true, pending).toCompletableFuture().join()
                            || lookups.get() != before + 1) {
                        throw new AssertionError("Unavailable Autofill must refuse after checking the exact Gecko field");
                    }
                    pending.complete(Unit.INSTANCE);
                } finally {
                    fill.close();
                }
            });
        } finally {
            runOnMainSync(session::close);
        }
    }

    private void verifyPicker(BrowserSessionPresetInstrumentation.FixtureActivity activity) throws Exception {
        var service = new ComponentName(activity, FixturePasswordVault.class);
        var gecko = new GeckoView[1];
        var fill = new AndroidPasswordFill[1];
        var unregister = new AutoCloseable[1];
        var rendered = new AtomicBoolean();
        var promptOwnsFocus = new AtomicBoolean();
        var finished = new CompletableFuture<Unit>();
        var session = new GeckoSession(new GeckoSessionSettings.Builder().usePrivateMode(true).build());
        try {
            runOnMainSync(() -> {
                var manager = activity.getSystemService(AutofillManager.class);
                if (manager == null || !manager.isEnabled() || !service.equals(manager.getAutofillServiceComponentName())) {
                    throw new AssertionError("The disposable test Autofill service must be selected");
                }
                gecko[0] = new GeckoView(activity);
                gecko[0].setAutofillEnabled(false);
                gecko[0].setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
                activity.showPickerPage(gecko[0]);
                session.setContentDelegate(new GeckoSession.ContentDelegate() {
                    @Override public void onTitleChange(GeckoSession source, String title) {
                        if ("picker-filled".equals(title)) rendered.set(true);
                    }
                });
                session.open(GeckoRuntime.getDefault(activity.getApplicationContext()));
                gecko[0].setSession(session);
                gecko[0].requestFocus();
                String page = "<!doctype html><form><label>Password <input type=password autocomplete=current-password "
                        + "autofocus oninput=\"if(this.value==='" + FixturePasswordVault.VALUE
                        + "')document.title='picker-filled'\"></label></form>";
                session.loadUri("data:text/html," + Uri.encode(page));
            });
            int id = waitForPassword(gecko[0], session);
            runOnMainSync(() -> {
                fill[0] = new AndroidPasswordFill(activity, () -> gecko[0], tab -> "t1".equals(tab) ? session : null);
                unregister[0] = TrustedBrowserPrompt.register(activity, fill[0]::trustedPromptHasFocus);
                if (!fill[0].request("t1", id, () -> true, () -> true, finished).toCompletableFuture().join()) {
                    throw new AssertionError("The exact Gecko password field did not reach Android Autofill");
                }
            });
            var automation = getUiAutomation();
            var accessibility = automation.getServiceInfo();
            accessibility.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            automation.setServiceInfo(accessibility);
            waitFor(() -> {
                runOnMainSync(() -> promptOwnsFocus.set(!activity.hasWindowFocus() && TrustedBrowserPrompt.ownsFocus(activity)));
                if (!promptOwnsFocus.get()) return false;
                for (var window : automation.getWindows()) {
                    if (pickDataset(window.getRoot())) return true;
                }
                return false;
            }, "The standard Autofill dropdown did not take trusted focus or allow dataset selection");
            waitFor(rendered::get, "The selected Android dataset did not fill the Gecko password field");
        } finally {
            runOnMainSync(() -> {
                finished.complete(Unit.INSTANCE);
                if (fill[0] != null) fill[0].close();
                if (session.isOpen()) session.close();
            });
            if (unregister[0] != null) unregister[0].close();
        }
    }

    private static boolean pickDataset(AccessibilityNodeInfo root) {
        if (root == null) return false;
        for (var option : root.findAccessibilityNodeInfosByText(FixturePasswordVault.LABEL)) {
            for (var node = option; node != null; node = node.getParent()) {
                if (node.isClickable() && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
            }
        }
        return false;
    }

    private int waitForPassword(GeckoView gecko, GeckoSession session) {
        var focused = new AtomicInteger(-1);
        waitFor(() -> {
            runOnMainSync(() -> {
                var autofill = session.getAutofillSession();
                var field = autofill.getFocused();
                var data = autofill.getFocusedData();
                if (gecko.hasWindowFocus() && gecko.isFocused() && field != null && data != null
                        && field.getHint() == Autofill.Hint.PASSWORD && !field.getScreenRect().isEmpty()) {
                    focused.set(data.getId());
                }
            });
            return focused.get() != -1;
        }, "No focused native password field in the disposable Gecko tab");
        return focused.get();
    }

    private static void waitFor(BooleanSupplier ready, String failure) {
        long deadline = SystemClock.uptimeMillis() + 15_000;
        do {
            if (ready.getAsBoolean()) return;
            SystemClock.sleep(25);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError(failure);
    }
}
