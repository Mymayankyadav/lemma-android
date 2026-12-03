package io.github.mymayankyadav.lemma.canary;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.webkit.WebView;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Installed only with the companion test APK. The canary exposes no recovery-test hook. */
public final class RecoveryInstrumentation extends Instrumentation {
    private String scenario;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        scenario = arguments.getString("scenario", "");
        start();
    }

    @Override public void onStart() {
        var report = new Bundle();
        try {
            exerciseBack();
            report.putString("stream", "\nPASS recovery Back with " + scenario + " handler\n");
            finish(Activity.RESULT_OK, report);
        } catch (RuntimeException | AssertionError | InterruptedException error) {
            report.putString("stream", "\n" + error + "\n");
            finish(Activity.RESULT_CANCELED, report);
        }
    }

    private void exerciseBack() throws InterruptedException {
        String disableHandler = switch (scenario) {
            case "missing" -> "delete window.lemmaCanaryBack; typeof window.lemmaCanaryBack === 'undefined'";
            case "failed" -> "window.lemmaCanaryBack = () => { throw Error('Synthetic recovery'); }; true";
            default -> throw new AssertionError("Expected a synthetic missing or failed handler");
        };
        var intent = new Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClass(getTargetContext(), MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        var activity = (MainActivity) startActivitySync(intent);
        var view = activity.getBridge().getWebView();
        waitUntil(() -> onMain(activity::hasWindowFocus), "Canary did not gain window focus");
        waitUntil(() -> evaluatesTrue(view, "typeof window.lemmaCanaryBack === 'function'"),
            "Core Back handler did not mount");
        require(evaluate(view, "location.hash = '#/projects'; true"), "Could not open a non-Today route");
        waitUntil(() -> evaluatesTrue(view, "document.querySelector('h1')?.textContent.trim() === 'Paths'"),
            "Paths did not load");
        require(evaluate(view, disableHandler), "Could not set the synthetic recovery state");

        sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        waitUntil(() -> onMain(() -> activity.getWindow().getDecorView().getWindowVisibility() != View.VISIBLE),
            "Back did not leave the foreground in recovery");
        if (!onMain(() -> !activity.isFinishing() && !activity.isDestroyed()
                && view.getUrl() != null && view.getUrl().endsWith("#/projects"))) {
            throw new AssertionError("Recovery Back finished the Activity or changed its route");
        }
    }

    private boolean onMain(BooleanSupplier condition) {
        var result = new AtomicBoolean();
        runOnMainSync(() -> result.set(condition.getAsBoolean()));
        return result.get();
    }

    private static void waitUntil(BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + 45_000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(150);
        }
        throw new AssertionError(message);
    }

    private boolean evaluatesTrue(WebView view, String script) {
        try {
            return "true".equals(evaluate(view, script));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while checking WebView", error);
        }
    }

    private static void require(String result, String message) {
        if (!"true".equals(result)) throw new AssertionError(message);
    }

    private String evaluate(WebView view, String script) throws InterruptedException {
        var result = new AtomicReference<String>();
        var done = new CountDownLatch(1);
        runOnMainSync(() -> view.evaluateJavascript(script, value -> {
            result.set(value);
            done.countDown();
        }));
        if (!done.await(8, TimeUnit.SECONDS)) throw new AssertionError("WebView did not evaluate the test script");
        return result.get();
    }
}
