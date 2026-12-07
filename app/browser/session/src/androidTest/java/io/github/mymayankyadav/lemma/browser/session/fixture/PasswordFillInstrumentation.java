package io.github.mymayankyadav.lemma.browser.session.fixture;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContextWrapper;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.autofill.AutofillManager;
import io.github.mymayankyadav.lemma.browser.securefill.AndroidPasswordFill;
import io.github.mymayankyadav.lemma.browser.session.BrowserSafetyPolicy;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import kotlin.Unit;
import org.mozilla.geckoview.Autofill;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.GeckoView;

/** Checks the host request boundary on a real Gecko password field without a selected vault. */
public final class PasswordFillInstrumentation extends Instrumentation {
    private static final String TEST_PACKAGE = "io.github.mymayankyadav.lemma.browser.test";
    private boolean checkInstalledGuard;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        checkInstalledGuard = arguments != null && "postcheck".equals(arguments.getString("mode"));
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
            activity = startActivitySync(new Intent(target, BrowserSessionPresetInstrumentation.FixtureActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            if (checkInstalledGuard) {
                InstalledGuardPostCheck.verify(this, activity);
                result.putString("stream", "A19_INSTALLED_SECURE_FILL_NETWORK_POSTCHECK_PASS");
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
            var focused = new AtomicInteger(-1);
            long timeout = SystemClock.uptimeMillis() + 15_000;
            do {
                runOnMainSync(() -> {
                    var autofill = session.getAutofillSession();
                    var field = autofill.getFocused();
                    if (gecko[0].hasWindowFocus() && gecko[0].isFocused() && field != null
                            && field.getHint() == Autofill.Hint.PASSWORD && !field.getScreenRect().isEmpty()) {
                        var data = autofill.getFocusedData();
                        if (data != null) focused.set(data.getId());
                    }
                });
                if (focused.get() == -1) SystemClock.sleep(25);
            } while (focused.get() == -1 && SystemClock.uptimeMillis() < timeout);
            if (focused.get() == -1) throw new AssertionError("No focused native password field in the disposable Gecko tab");

            runOnMainSync(() -> {
                var fill = new AndroidPasswordFill(activity, () -> gecko[0], id -> "t1".equals(id) ? session : null);
                try {
                    int before = lookups.get();
                    int id = focused.get();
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
}
