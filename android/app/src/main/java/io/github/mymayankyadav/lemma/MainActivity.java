package io.github.mymayankyadav.lemma;

import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import androidx.activity.OnBackPressedCallback;
import androidx.core.content.ContextCompat;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.Plugin;
import io.github.mymayankyadav.lemma.bridge.LifeBridgeFacade;
import io.github.mymayankyadav.lemma.browser.BrowserEntry;
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKitAdapter;
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserLayer;
import io.github.mymayankyadav.lemma.browser.mini.MiniWatchNotice;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** N123 · the Capacitor activity: the existing React app, plus Lemma's native plugin and share intake. */
public class MainActivity extends BridgeActivity {
    static final List<Class<? extends Plugin>> APP_PLUGINS = Collections.unmodifiableList(
        Arrays.asList(LemmaNativePlugin.class, LifeBridgeFacade.class));
    private MiniBrowserLayer miniBrowser;
    private final CompletableFuture<Boolean> miniBrowserReady = new CompletableFuture<>();
    private UUID pendingWatchAttachment;
    private boolean resumed;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        AndroidAppSecurity.restoreSecureWindow(this);
        setIntent(routeSearchShortcut(getIntent()));
        registerPlugins(APP_PLUGINS);
        super.onCreate(savedInstanceState);
        configureLabDebugging(getIntent());
        applyOrientation(getResources().getConfiguration());
        applyPaper();
        applyTextZoom(getResources().getConfiguration());
        keepRunningOnBack();
        Channels.create(this);
        ShareIntake.capture(this, getIntent());
        pendingWatchAttachment = MiniWatchNotice.takeRequest(getIntent());
        prepareMiniBrowser();
    }

    @Override
    public void onStart() {
        AndroidAppSecurity.restoreSecureWindow(this);
        super.onStart();
    }

    @Override
    public void onResume() {
        super.onResume();
        resumed = true;
        if (miniBrowser != null) miniBrowser.onResume();
    }

    @Override
    public void onPause() {
        resumed = false;
        if (miniBrowser != null) miniBrowser.onPause();
        super.onPause();
    }

    @Override
    public void onStop() {
        if (miniBrowser != null) miniBrowser.onStop();
        super.onStop();
    }

    @Override
    public void onDestroy() {
        miniBrowserReady.complete(false);
        if (miniBrowser != null) miniBrowser.close();
        miniBrowser = null;
        AndroidAppSecurity.cancelAppLock(this);
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (miniBrowser != null) miniBrowser.onWindowFocusChanged(focused);
    }

    @Override
    protected void onUserLeaveHint() {
        if (miniBrowser != null) miniBrowser.onUserLeaveHint();
        super.onUserLeaveHint();
    }

    @Override
    public void onPictureInPictureModeChanged(boolean enabled, Configuration configuration) {
        super.onPictureInPictureModeChanged(enabled, configuration);
        if (miniBrowser != null) miniBrowser.onPictureInPictureModeChanged(enabled);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        return miniBrowser != null && miniBrowser.handleKeyEvent(event) || super.dispatchKeyEvent(event);
    }

    private void prepareMiniBrowser() {
        MiniBrowserKitAdapter.prepare(this, ready -> {
            boolean attached = false;
            try {
                if (!ready || isFinishing() || isDestroyed() || getBridge() == null) return;
                miniBrowser = MiniBrowserLayer.install(this, getBridge().getWebView(), true);
                if (miniBrowser == null) return;
                var life = getBridge().getPlugin("LemmaLife");
                if (life != null && life.getInstance() instanceof LifeBridgeFacade facade) {
                    facade.attachMiniBrowser();
                    attached = true;
                }
                if (resumed) miniBrowser.onResume();
                deliverWatchAttachment();
            } finally {
                miniBrowserReady.complete(attached);
            }
        });
    }

    public CompletionStage<Boolean> miniBrowserReadiness() {
        return miniBrowserReady;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        Intent routed = routeSearchShortcut(intent);
        super.onNewIntent(routed);
        UUID request = MiniWatchNotice.takeRequest(routed);
        if (request != null) {
            pendingWatchAttachment = request;
            deliverWatchAttachment();
        }
        configureLabDebugging(routed);
        ShareIntake.capture(this, routed);
    }

    private Intent routeSearchShortcut(Intent intent) {
        if (intent == null || !LemmaSearchShortcut.ACTION.equals(intent.getAction())) return intent;
        if (!BrowserEntry.isAvailable(this)) return new Intent(Intent.ACTION_MAIN);
        String query = null;
        try {
            query = intent.getStringExtra(LemmaSearchShortcut.QUERY);
        } catch (RuntimeException malformed) {
            // An unreadable extra still opens an empty bar.
        }
        // Cold starts expose this URL through getLaunchUrl, and warm starts through appUrlOpen.
        return new Intent(Intent.ACTION_VIEW, Uri.parse(Links.ORIGIN + "#" + LemmaSearchShortcut.route(query)));
    }

    private void deliverWatchAttachment() {
        if (miniBrowser == null || pendingWatchAttachment == null) return;
        UUID request = pendingWatchAttachment;
        pendingWatchAttachment = null;
        miniBrowser.requestWatchAttachment(request);
    }

    private void configureLabDebugging(Intent intent) {
        if (BuildConfig.DEBUG && intent != null && intent.getBooleanExtra("lemmaTypeaheadLab", false)) {
            android.webkit.WebView.setWebContentsDebuggingEnabled(true);
        }
    }

    @Override
    public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        applyOrientation(configuration);
        applyPaper();
        applyTextZoom(configuration);
    }

    /** AW1 (E5): the system font size, capped at 200% (TextZoomPolicy). A font-scale change recreates the activity, so
     *  onCreate also applies it. */
    private void applyTextZoom(Configuration configuration) {
        if (getBridge() == null || getBridge().getWebView() == null) return;
        getBridge().getWebView().getSettings().setTextZoom(TextZoomPolicy.textZoom(configuration.fontScale));
    }

    /**
     * AW7 (v7 UX audit r3): the WebView kept its default (white) background until the page painted, so a slow start at
     * night showed a light frame. It takes the page colour of the current Day/Night resources (lemma_paper), also when
     * the system theme changes (uiMode is handled here, so the activity is not recreated).
     */
    private void applyPaper() {
        if (getBridge() == null || getBridge().getWebView() == null) return;
        getBridge().getWebView().setBackgroundColor(ContextCompat.getColor(this, R.color.lemma_paper));
    }

    /**
     * AW8: before Android 12 the system's own back finishes a root activity. When the web layer releases back (Today
     * with nothing open), this fallback moves the task to the back instead, as minimizeApp did. Added without a
     * lifecycle owner, it sits under the App plugin's callback, which is re-added on every start, so it runs only
     * while that callback is disabled.
     */
    private void keepRunningOnBack() {
        if (BackPolicy.systemLeavesRunning(Build.VERSION.SDK_INT)) return;
        getOnBackPressedDispatcher().addCallback(new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                moveTaskToBack(true);
            }
        });
    }

    /** N159: follow system rotation on phones, tablets and unfolded foldables (OrientationPolicy). */
    private void applyOrientation(Configuration configuration) {
        // Translate the pure policy's values to Android's orientation constants for its @IntDef contract.
        int wanted = OrientationPolicy.requested(configuration.smallestScreenWidthDp) == OrientationPolicy.UNSPECIFIED
                ? ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        if (getRequestedOrientation() != wanted) setRequestedOrientation(wanted);
    }
}
