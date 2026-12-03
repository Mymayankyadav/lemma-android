package io.github.mymayankyadav.lemma.canary;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.webkit.WebView;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;

/** Installed only with the companion test APK. The canary exposes no recovery-test hook. */
public class RecoveryInstrumentation extends Instrumentation {
    protected String scenario;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        scenario = arguments.getString("scenario", defaultScenario());
        start();
    }

    protected String defaultScenario() { return ""; }

    protected Class<? extends MainActivity> launcher() { return MainActivity.class; }

    @Override public void onStart() {
        var report = new Bundle();
        try {
            String result = switch (scenario) {
                case "dirty-pad" -> {
                    checkDirtyPad();
                    yield "PASS Android Back preserves a dirty Pad on Keep editing and discards on confirmation";
                }
                case "missing", "failed" -> {
                    checkRecovery();
                    yield "PASS recovery Back with " + scenario + " handler";
                }
                default -> throw new AssertionError("Expected a synthetic Back scenario");
            };
            report.putString("stream", "\n" + result + "\n");
            finish(Activity.RESULT_OK, report);
        } catch (RuntimeException | AssertionError | InterruptedException error) {
            report.putString("stream", "\n" + error + "\n");
            finish(Activity.RESULT_CANCELED, report);
        }
    }

    private MainActivity launchCanary() throws InterruptedException {
        var intent = new Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClass(getTargetContext(), launcher())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        var activity = (MainActivity) startActivitySync(intent);
        var view = activity.getBridge().getWebView();
        waitUntil(() -> onMain(activity::hasWindowFocus), "Canary did not gain window focus");
        waitUntil(() -> evaluatesTrue(view, "typeof window.lemmaCanaryBack === 'function'"),
            "Core Back handler did not mount");
        return activity;
    }

    private void checkRecovery() throws InterruptedException {
        String disableHandler = "missing".equals(scenario)
            ? "delete window.lemmaCanaryBack; typeof window.lemmaCanaryBack === 'undefined'"
            : "window.lemmaCanaryBack = () => { throw Error('Synthetic recovery'); }; true";
        var activity = launchCanary();
        var view = activity.getBridge().getWebView();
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

    private void checkDirtyPad() throws InterruptedException {
        var activity = launchCanary();
        var view = activity.getBridge().getWebView();
        click(view, "a[href='#/settings']", null);
        click(view, "a[href='#/settings?section=data']", null);
        click(view, "a[href='#/pad']", "Open saved notes");
        click(view, "button[aria-label^='Path:']", null);
        click(view, "label.v7-radio-row, button[role=option]", "Real Analysis");
        waitUntil(() -> evaluatesTrue(view, "location.hash === '#/pad?path=real-analysis'"),
            "Selecting Real Analysis did not open its checkpoint chooser");
        String previous = evaluate(view, "location.hash");
        click(view, "button[aria-label^='Checkpoint:']", null);
        click(view, "label.v7-radio-row, button[role=option]", "CP4 · Compactness");
        waitUntil(() -> evaluatesTrue(view, "!!document.querySelector('textarea.local-pad-paper')"),
            "Pad editor did not load");
        String value = "Synthetic installed Pad Back draft";
        require(evaluate(view, String.format(Locale.ROOT, """
            (() => {
              const field = document.querySelector('textarea.local-pad-paper');
              const setter = Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value').set;
              setter.call(field, %s);
              field.dispatchEvent(new Event('input', {bubbles: true}));
              return true;
            })()
            """, JSONObject.quote(value))), "Could not enter the synthetic Pad draft");

        sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        waitUntil(() -> evaluatesTrue(view, """
            document.querySelector('dialog[open]')?.textContent.includes('Save your Pad before leaving?') === true
            """), "Android Back did not show the dirty Pad confirmation");
        click(view, "dialog[open] button", "Keep editing");
        waitUntil(() -> evaluatesTrue(view, String.format(Locale.ROOT, """
            !document.querySelector('dialog[open]') &&
              document.querySelector('textarea.local-pad-paper')?.value === %s &&
              location.hash === '#/pad?path=real-analysis&checkpoint=CP4'
            """, JSONObject.quote(value))), "Keep editing did not preserve the Pad value and route");

        sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        click(view, "dialog[open] button", "Discard and leave");
        try {
            waitUntil(() -> evaluatesTrue(view, String.format(Locale.ROOT, """
                location.hash === %s && !document.querySelector('#root textarea.local-pad-paper')
                """, previous)), "Discard did not return to the previous Pad route");
        } catch (AssertionError error) {
            String observed = evaluate(view, """
                JSON.stringify({
                  route: location.hash,
                  historyIndex: history.state?.idx,
                  hasEditor: !!document.querySelector('#root textarea.local-pad-paper'),
                  hasDialog: !!document.querySelector('dialog[open]')
                })
                """);
            throw new AssertionError(error.getMessage() + ". Previous route " + previous + ". Observed " + observed);
        }
        click(view, "button[aria-label^='Checkpoint:']", null);
        click(view, "label.v7-radio-row, button[role=option]", "CP4 · Compactness");
        waitUntil(() -> evaluatesTrue(view, "document.querySelector('#root textarea.local-pad-paper')?.value === ''"),
            "The discarded synthetic draft reappeared when the checkpoint reopened");
    }

    private void click(WebView view, String selector, String label) throws InterruptedException {
        String script = String.format(Locale.ROOT, """
            (() => {
              const label = %s;
              const control = Array.from(document.querySelectorAll(%s)).find(node =>
                node.getClientRects().length && !node.closest('[inert]') &&
                (!label || node.textContent.trim() === label));
              if (!control) return false;
              const target = control instanceof HTMLLabelElement ? control.control : control;
              target?.focus();
              return document.activeElement === target;
            })()
            """, label == null ? "null" : JSONObject.quote(label), JSONObject.quote(selector));
        waitUntil(() -> evaluatesTrue(view, script), "Could not activate " + (label == null ? selector : label));
        sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER);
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
