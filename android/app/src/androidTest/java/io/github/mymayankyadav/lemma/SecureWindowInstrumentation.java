package io.github.mymayankyadav.lemma;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.Bundle;
import android.os.Looper;
import android.util.Log;
import android.view.WindowManager;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginHandle;
import io.github.mymayankyadav.lemma.bridge.LifeBridgeFacade;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Runs against the real Capacitor activity using the test fixture's opt-in resource. */
public final class SecureWindowInstrumentation extends Instrumentation {
    private static final String LIFE_HEADERS_PRESENT = """
        (() => {
          const headers = window.Capacitor && window.Capacitor.PluginHeaders;
          if (!Array.isArray(headers)) return false;
          const life = headers.filter(header => header.name === 'LemmaLife');
          return life.length === 1 && ['lifeCapabilities', 'setSecureWindow', 'confirmAppLock'].every(name =>
              life[0].methods.some(method => method.name === name && method.rtype === 'promise'));
        })()
        """;

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override
    public void onStart() {
        Bundle status = new Bundle();
        status.putString("class", getClass().getName());
        status.putString("test", "setsClearsAndRestoresSecureWindow");
        status.putInt("numtests", 1);
        status.putInt("current", 1);
        sendStatus(1, status);
        try {
            setsClearsAndRestoresSecureWindow();
            status.putString(REPORT_KEY_STREAMRESULT, "A16_PASS set, clear and restore FLAG_SECURE");
            sendStatus(0, status);
            finish(Activity.RESULT_OK, new Bundle());
        } catch (Throwable failure) {
            status.putString("stack", Log.getStackTraceString(failure));
            status.putString(REPORT_KEY_STREAMRESULT, "A16_FAIL " + failure);
            sendStatus(-2, status);
            finish(Activity.RESULT_CANCELED, new Bundle());
        }
    }

    private void setsClearsAndRestoresSecureWindow() throws Exception {
        require(getTargetContext().getResources().getBoolean(R.bool.lemma_life_enabled),
            "The instrumentation fixture must enable lemma_life_enabled");
        var launch = new Intent(getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        MainActivity activity = (MainActivity) startActivitySync(launch);
        try {
            require(!secureFlagOnUiThread(activity), "Screen protection should start off");
            PluginHandle life = awaitLifeBridge(activity);
            JSObject capabilities = invokeLife(activity, life, "lifeCapabilities", new JSObject()).body();
            require(Boolean.TRUE.equals(capabilities.opt("ok")) && Boolean.TRUE.equals(capabilities.opt("enabled"))
                    && capabilities.optInt("bridgeVersion") == LifeBridgeFacade.BRIDGE_VERSION,
                "The installed Life bridge must report the current version when enabled");
            JSObject invalid = invokeLife(activity, life, "confirmAppLock", new JSObject().put("authenticated", true)).body();
            require(invalid.length() == 1 && Boolean.FALSE.equals(invalid.opt("authenticated")),
                "The installed app-lock method must refuse malformed requests");
            setSecureWindow(activity, life, true);
            activity = recreate(activity, true);
            setSecureWindow(activity, awaitLifeBridge(activity), false);
            activity = recreate(activity, false);
        } finally {
            runOnMainSync(activity::finish);
        }
    }

    private PluginHandle awaitLifeBridge(MainActivity activity) throws InterruptedException {
        PluginHandle life = activity.getBridge().getPlugin("LemmaLife");
        require(life != null && life.getInstance() instanceof LifeBridgeFacade, "MainActivity must register the Life plugin");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            var completed = new CountDownLatch(1);
            var result = new AtomicReference<String>();
            runOnMainSync(() -> activity.getBridge().getWebView().evaluateJavascript(LIFE_HEADERS_PRESENT, present -> {
                result.set(present);
                completed.countDown();
            }));
            if (completed.await(1, TimeUnit.SECONDS) && "true".equals(result.get())) return life;
            Thread.sleep(50);
        }
        throw new AssertionError("The workspace did not advertise the LemmaLife promise methods");
    }

    private void setSecureWindow(MainActivity activity, PluginHandle life, boolean enabled) throws Exception {
        LifeReply reply = invokeLife(activity, life, "setSecureWindow", new JSObject().put("enabled", enabled));
        require(reply.body().length() == 1 && Boolean.TRUE.equals(reply.body().opt("ok")),
            "Setting screen protection to " + enabled + " was refused");
        require(reply.onMainThread(), "Window updates must run on the main thread");
        require(reply.secure() == enabled, "FLAG_SECURE must match the setting before acknowledgement");
    }

    private LifeReply invokeLife(MainActivity activity, PluginHandle life, String method, JSObject options) throws Exception {
        var completed = new CountDownLatch(1);
        var result = new AtomicReference<LifeReply>();
        life.invoke(method, new PluginCall(null, "LemmaLife", "a16", method, options) {
            @Override public void resolve(JSObject body) {
                result.set(new LifeReply(body, Looper.myLooper() == Looper.getMainLooper(), secureFlag(activity)));
                completed.countDown();
            }
        });
        require(completed.await(15, TimeUnit.SECONDS), "No result for LemmaLife." + method);
        return result.get();
    }

    private MainActivity recreate(MainActivity original, boolean enabled) throws InterruptedException {
        var observer = new RecreationObserver(original);
        Application application = original.getApplication();
        runOnMainSync(() -> {
            application.registerActivityLifecycleCallbacks(observer);
            original.recreate();
        });
        try {
            require(observer.resumed.await(15, TimeUnit.SECONDS), "MainActivity was not recreated");
            require(Boolean.valueOf(enabled).equals(observer.secureAtCreate), "MainActivity must restore before creating the WebView");
            require(secureFlagOnUiThread(observer.replacement) == enabled, "MainActivity must restore the flag after recreation");
            return observer.replacement;
        } finally {
            runOnMainSync(() -> application.unregisterActivityLifecycleCallbacks(observer));
        }
    }

    private boolean secureFlagOnUiThread(MainActivity activity) {
        var result = new AtomicReference<Boolean>();
        runOnMainSync(() -> result.set(secureFlag(activity)));
        return result.get();
    }

    private static boolean secureFlag(Activity activity) {
        return (activity.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) != 0;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private record LifeReply(JSObject body, boolean onMainThread, boolean secure) {}

    private static final class RecreationObserver implements Application.ActivityLifecycleCallbacks {
        private final MainActivity original;
        private final CountDownLatch resumed = new CountDownLatch(1);
        private Boolean secureAtCreate;
        private MainActivity replacement;

        RecreationObserver(MainActivity original) {
            this.original = original;
        }

        @Override public void onActivityCreated(Activity activity, Bundle state) {
            if (activity instanceof MainActivity && activity != original) secureAtCreate = secureFlag(activity);
        }

        @Override public void onActivityResumed(Activity activity) {
            if (activity instanceof MainActivity recreated && recreated != original) {
                replacement = recreated;
                resumed.countDown();
            }
        }

        @Override public void onActivityStarted(Activity activity) {}
        @Override public void onActivityPaused(Activity activity) {}
        @Override public void onActivityStopped(Activity activity) {}
        @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
        @Override public void onActivityDestroyed(Activity activity) {}
    }
}
