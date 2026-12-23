package io.github.mymayankyadav.lemma;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.widget.Toast;
import androidx.activity.OnBackPressedCallback;
import androidx.core.content.ContextCompat;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebViewClient;
import com.getcapacitor.Plugin;
import io.github.mymayankyadav.lemma.bridge.LifeBridgeFacade;
import io.github.mymayankyadav.lemma.bridge.ShareIntakeAdapter;
import io.github.mymayankyadav.lemma.browser.BrowserEntry;
import io.github.mymayankyadav.lemma.browser.RunningHost;
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKitAdapter;
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserLayer;
import io.github.mymayankyadav.lemma.browser.mini.MiniWatchNotice;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.json.JSONObject;

/** N123 · the Capacitor activity: the existing React app, plus Lemma's native plugin and share intake. */
public class MainActivity extends BridgeActivity {
    static final List<Class<? extends Plugin>> APP_PLUGINS = Collections.unmodifiableList(
        Arrays.asList(LemmaNativePlugin.class, LifeBridgeFacade.class));
    private static final String OPEN_MENU_MINI = "io.github.mymayankyadav.lemma.browser.OPEN_MENU_MINI";
    // Android 10 and 11 reorder reliably only when the start comes from inside the same task.
    private static WeakReference<MainActivity> workspace = new WeakReference<>(null);
    private final Consumer<Intent> bringForward = this::forward;
    private boolean duplicate;
    private boolean loading;
    private Supplier<?> pendingMenuMini;
    private MiniBrowserLayer miniBrowser;
    private JSONObject lastLineFrame;

    void lineFrame(JSONObject frame) {
        if (isFinishing() || isDestroyed()) return;
        if (miniBrowser != null) miniBrowser.lineFrame(frame);
        else lastLineFrame = frame;
    }
    private final CompletableFuture<Boolean> miniBrowserReady = new CompletableFuture<>();
    private UUID pendingWatchAttachment;
    private volatile boolean resumed;
    private static final String HAD_SHARE = "lemma.share.pending";
    private final BroadcastReceiver shareLock = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) ShareIntake.lock();
        }
    };

    boolean acceptsShares() { return resumed && !isFinishing() && !isDestroyed(); }

    private boolean sharePreviewProtected;

    void protectSharePreview() {
        if (Build.VERSION.SDK_INT >= 33) {
            setRecentsScreenshotEnabled(false);
            sharePreviewProtected = true;
        } else if ((getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) == 0) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            sharePreviewProtected = true;
        }
    }

    @Override public void onSaveInstanceState(Bundle state) {
        state.putBoolean(HAD_SHARE, ShareIntake.pending());
        RunningHost.save(state);
        super.onSaveInstanceState(state);
    }

    private void installShareReader() {
        ContextCompat.registerReceiver(this, shareLock, new IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED);
        getBridge().setWebViewClient(new BridgeWebViewClient(getBridge()) {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                String ref = null;
                for (var entry : request.getRequestHeaders().entrySet()) {
                    if (ShareIntakeAdapter.HEADER.equalsIgnoreCase(entry.getKey())) ref = entry.getValue();
                }
                String url = request.getUrl().toString();
                if (ref == null && !url.startsWith(ShareIntakeAdapter.ENDPOINT)) {
                    return super.shouldInterceptRequest(view, request);
                }
                // A request carrying this header must never fall through to the network or a redirect.
                Map<String, String> headers = new HashMap<>();
                headers.put("Cache-Control", "no-store");
                headers.put("X-Content-Type-Options", "nosniff");
                headers.put("Cross-Origin-Resource-Policy", "same-origin");
                if (view == getBridge().getWebView() && ShareIntake.unlocked(MainActivity.this)
                        && ShareIntakeAdapter.allowsRead(url, request.getMethod(), ref,
                            request.isForMainFrame(), request.isRedirect(), request.getRequestHeaders())) {
                    try {
                        InputStream stream = ShareIntake.read(MainActivity.this, ref);
                        if (stream != null) return new WebResourceResponse("application/octet-stream", null,
                            200, "OK", headers, stream);
                    } catch (IOException | RuntimeException unavailable) { /* Grant is no longer usable. */ }
                }
                return new WebResourceResponse("application/octet-stream", null, 410, "Gone", headers,
                    new ByteArrayInputStream(new byte[0]));
            }
        });
    }

    /** lemma-android #46: Back reaches a floating mini browser before Capacitor's App plugin handles it. */
    private final OnBackPressedCallback miniBack = new OnBackPressedCallback(true) {
        @Override
        public void handleOnBackPressed() {
            if (miniBrowser != null && miniBrowser.handleBack()) return;
            setEnabled(false);
            getOnBackPressedDispatcher().onBackPressed();
            setEnabled(true);
        }
    };

    private static MainActivity current() {
        MainActivity open = workspace.get();
        return open == null || open.isDestroyed() || open.isFinishing() || open.getTaskId() == -1 ? null : open;
    }

    static void open(Context from, Intent request) {
        request.setClass(from, MainActivity.class);
        MainActivity owner = current();
        if (owner != null) owner.forward(request);
        else if (!BrowserEntry.fromBrowser(request)) {
            if (Build.VERSION.SDK_INT >= 29) request.setIdentifier(UUID.randomUUID().toString());
            from.startActivity(request.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        }
    }

    private void forward(Intent request) {
        request.setFlags((request.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NO_ANIMATION))
                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(request);
    }

    @Override protected void load() {
        if (duplicate) return;
        // Capacitor also invokes onNewIntent from load. Deliver native requests once, after installing the reader.
        loading = true;
        try { super.load(); } finally { loading = false; }
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        AndroidAppSecurity.restoreSecureWindow(this);
        MainActivity owner = current();
        if (owner != null && !(isTaskRoot() && owner.getTaskId() == getTaskId() && savedInstanceState == null)) {
            duplicate = true;
            super.onCreate(savedInstanceState);
            Intent request = getIntent();
            finish(); // Otherwise REORDER_TO_FRONT could find this duplicate again.
            if (savedInstanceState == null && request != null && !request.hasCategory(Intent.CATEGORY_LAUNCHER)
                    && (request.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {
                try {
                    if (OPEN_MENU_MINI.equals(request.getAction())) {
                        owner.takeMenuMini(request);
                        if (owner.pendingMenuMini != null) {
                            // Reuse the validated, local ticket. It must survive until the workspace resumes.
                            Bundle ticket = new Bundle();
                            ticket.putBinder(OPEN_MENU_MINI, (Binder) owner.pendingMenuMini);
                            owner.pendingMenuMini = null;
                            owner.forward(new Intent(this, MainActivity.class).setAction(OPEN_MENU_MINI).putExtras(ticket));
                        }
                    } else {
                        Intent checked = LemmaEntrance.checked(this, request);
                        if (checked != null) owner.forward(checked.setClass(this, MainActivity.class));
                    }
                } catch (RuntimeException malformed) {
                    // A duplicate started explicitly can carry unreadable extras or a revoked grant too.
                }
            }
            return;
        }
        workspace = new WeakReference<>(this);
        BrowserEntry.workspaceOpened(bringForward);
        setIntent(routeSearchShortcut(getIntent()));
        registerPlugins(APP_PLUGINS);
        super.onCreate(savedInstanceState);
        configureLabDebugging(getIntent());
        applyOrientation(getResources().getConfiguration());
        applyPaper();
        applyTextZoom(getResources().getConfiguration());
        keepRunningOnBack();
        Channels.create(this);
        installShareReader();
        if (savedInstanceState == null) ShareIntake.capture(this, getIntent());
        else if (savedInstanceState.getBoolean(HAD_SHARE)) ShareIntake.recover(this, getIntent());
        pendingWatchAttachment = MiniWatchNotice.takeRequest(getIntent());
        takeMenuMini(getIntent());
        RunningHost.receive(this, getIntent());
        prepareMiniBrowser(savedInstanceState);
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
        if (ShareIntake.hasFiles()) protectSharePreview();
        else if (sharePreviewProtected) {
            if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(true);
            else {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
                AndroidAppSecurity.restoreSecureWindow(this);
            }
            sharePreviewProtected = false;
        }
        // The App plugin re-adds its Back callback at every start; re-adding this one after it keeps it first.
        miniBack.remove();
        getOnBackPressedDispatcher().addCallback(miniBack);
        if (miniBrowser != null) miniBrowser.onResume();
        deliverMenuMini();
        // A34: follow the Beta testing switch while the app is in front (see V12LookSync).
        lookSync().start();
    }

    @Override
    public void onPause() {
        resumed = false;
        if (ShareIntake.hasFiles()) protectSharePreview();
        consumeMenuMini();
        if (miniBrowser != null) miniBrowser.onPause();
        // A28: before the browser or a native screen opens, copy the app's look (Beta testing turns on v12).
        readLook();
        lookSync().stop();
        super.onPause();
    }

    private V12LookSync lookSync;

    private V12LookSync lookSync() {
        if (lookSync == null) {
            android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
            lookSync = new V12LookSync(new V12LookSync.Scheduler() {
                @Override public void postDelayed(Runnable work, long delayMillis) { handler.postDelayed(work, delayMillis); }
                @Override public void cancel(Runnable work) { handler.removeCallbacks(work); }
            }, this::readLook);
        }
        return lookSync;
    }

    private void readLook() {
        if (getBridge() != null) V12Look.read(getBridge().getWebView());
    }

    @Override
    public void onStop() {
        if (miniBrowser != null) miniBrowser.onStop();
        super.onStop();
    }

    @Override
    public void onDestroy() {
        if (duplicate) {
            super.onDestroy();
            return;
        }
        if (workspace.get() == this) {
            workspace.clear();
            if (isFinishing()) RunningHost.workspaceClosed();
        }
        BrowserEntry.workspaceClosed(bringForward);
        consumeMenuMini();
        miniBrowserReady.complete(false);
        if (miniBrowser != null) miniBrowser.close();
        miniBrowser = null;
        unregisterReceiver(shareLock);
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

    private void prepareMiniBrowser(Bundle saved) {
        MiniBrowserKitAdapter.prepare(this, ready -> {
            boolean attached = false;
            try {
                if (!ready || isFinishing() || isDestroyed() || getBridge() == null) return;
                miniBrowser = MiniBrowserLayer.install(this, getBridge().getWebView(), true);
                if (miniBrowser == null) return;
                RunningHost.attach(this, miniBrowser, LemmaNativePlugin::lineSeat, saved);
                if (lastLineFrame != null) miniBrowser.lineFrame(lastLineFrame);
                lastLineFrame = null;
                var life = getBridge().getPlugin("LemmaLife");
                if (life != null && life.getInstance() instanceof LifeBridgeFacade facade) {
                    facade.attachMiniBrowser();
                    attached = true;
                }
                if (resumed) miniBrowser.onResume();
                deliverWatchAttachment();
            } finally {
                miniBrowserReady.complete(attached);
                deliverMenuMini();
            }
        });
    }

    public CompletionStage<Boolean> miniBrowserReadiness() {
        return miniBrowserReady;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        if (loading) {
            super.onNewIntent(intent);
            return;
        }
        Intent routed = routeSearchShortcut(intent);
        super.onNewIntent(routed);
        UUID request = MiniWatchNotice.takeRequest(routed);
        if (request != null) {
            pendingWatchAttachment = request;
            deliverWatchAttachment();
        }
        RunningHost.receive(this, routed);
        configureLabDebugging(routed);
        ShareIntake.capture(this, routed);
        takeMenuMini(routed);
        deliverMenuMini();
    }

    /** A browser-menu ticket holds one in-process Personal link for the existing A24 peek route. */
    private void takeMenuMini(Intent intent) {
        consumeMenuMini();
        if (intent == null || !OPEN_MENU_MINI.equals(intent.getAction()) || !BrowserEntry.isAvailable(this)) return;
        try {
            Bundle extras = intent.getExtras();
            var ticket = extras == null ? null : extras.getBinder(OPEN_MENU_MINI);
            intent.removeExtra(OPEN_MENU_MINI);
            // A binder from another UID or process arrives as a proxy and cannot supply a request.
            if (ticket instanceof Binder binder && OPEN_MENU_MINI.equals(binder.getInterfaceDescriptor())
                    && binder instanceof Supplier<?> local) pendingMenuMini = local;
        } catch (RuntimeException malformed) {
            // Ignore unreadable extras on this exported Activity.
        }
    }

    /** Retire the ticket itself on pause or replacement, even if Android retains the launching Intent. */
    private Object consumeMenuMini() {
        var ticket = pendingMenuMini;
        pendingMenuMini = null;
        return ticket == null ? null : ticket.get();
    }

    private void deliverMenuMini() {
        if (!resumed || !miniBrowserReady.isDone() || !(consumeMenuMini() instanceof JSONObject request)) return;
        if (!Boolean.TRUE.equals(miniBrowserReady.getNow(false)) || miniBrowser == null) {
            Toast.makeText(this, "The mini browser is unavailable.", Toast.LENGTH_SHORT).show();
            return;
        }
        miniBrowser.peek(request, result -> {
            if (!result.optBoolean("ok")) {
                Toast.makeText(this, "The mini browser couldn’t open this link.", Toast.LENGTH_SHORT).show();
            }
        });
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
