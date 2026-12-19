// SPDX-License-Identifier: MPL-2.0
package io.github.mymayankyadav.lemma.browser;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.os.Trace;
import android.util.Log;
import android.view.FrameMetrics;
import android.view.View;
import android.view.Window;
import java.util.WeakHashMap;

/**
 * Disposable test APK only. Observe the existing main queue and hardware-rendered activity windows.
 * No frame request, main-thread post, touch, sleep, latch, wait or change to the test verdict.
 */
final class A37DrawObserver implements Application.ActivityLifecycleCallbacks {
    private static final String TAG = "LemmaDraw";
    private static final long SECOND = 1_000_000_000L;
    private final WeakHashMap<Window, Boolean> seen = new WeakHashMap<>();
    private final long anchor;
    private final long mono;
    private volatile Handler sink;
    private int lastIdle = -1;

    static void start(Context context) {
        try {
            new A37DrawObserver((Application) context.getApplicationContext());
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "observer-unavailable");
        }
    }

    private A37DrawObserver(Application app) {
        HandlerThread worker = new HandlerThread("A37-metrics") {
            @Override protected void onLooperPrepared() {
                sink = new Handler(Looper.myLooper());
            }
        };
        worker.setDaemon(true);
        worker.start();
        app.registerActivityLifecycleCallbacks(this);
        mono = System.nanoTime();
        anchor = SystemClock.elapsedRealtimeNanos();
        Trace.beginSection("A37DrawingStart");
        Trace.endSection();
        Log.w(TAG, "begin pid=" + Process.myPid() + " bootNs=" + anchor + " monoNs=" + mono);
        Looper.getMainLooper().getQueue().addIdleHandler(() -> {
            long elapsed = SystemClock.elapsedRealtimeNanos() - anchor;
            if (elapsed >= 60 * SECOND) return false;
            int second = (int) (elapsed / SECOND);
            if (second != lastIdle) {
                lastIdle = second;
                Log.w(TAG, "idle ns=" + elapsed);
            }
            return true;
        });
    }

    private void observe(Window w) {
        if (SystemClock.elapsedRealtimeNanos() - anchor >= 60 * SECOND) return;
        if (sink == null) {
            Log.w(TAG, "sink-unavailable");
            return;
        }
        try {
            w.addOnFrameMetricsAvailableListener((window, metrics, dropped) -> {
                // VSYNC_TIMESTAMP and System.nanoTime() share CLOCK_MONOTONIC. Use frame time,
                // not the delivery time of this off-main callback.
                long delta = metrics.getMetric(FrameMetrics.VSYNC_TIMESTAMP) - mono;
                if (delta >= 0 && delta < 60 * SECOND) {
                    Log.w(TAG, "frame ns=" + delta + " drops=" + dropped);
                }
            }, sink);
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "metrics-unavailable");
        }
    }

    @Override public void onActivityResumed(Activity activity) {
        Window w = activity.getWindow();
        View decor = w.peekDecorView();
        if (decor == null) {
            Log.w(TAG, "decor-unavailable");
            return;
        }
        if (seen.put(w, true) != null) return;
        if (decor.isAttachedToWindow()) {
            observe(w);
            return;
        }
        decor.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {
                v.removeOnAttachStateChangeListener(this);
                observe(w);
            }
            @Override public void onViewDetachedFromWindow(View v) {}
        });
    }

    @Override public void onActivityCreated(Activity activity, Bundle state) {}
    @Override public void onActivityStarted(Activity activity) {}
    @Override public void onActivityPaused(Activity activity) {}
    @Override public void onActivityStopped(Activity activity) {}
    @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
    @Override public void onActivityDestroyed(Activity activity) {}
}
