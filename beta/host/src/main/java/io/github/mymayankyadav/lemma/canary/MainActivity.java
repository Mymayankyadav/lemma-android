package io.github.mymayankyadav.lemma.canary;

import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.webkit.WebView;
import androidx.activity.OnBackPressedCallback;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.WebViewListener;

public final class MainActivity extends BridgeActivity {
    private boolean backPending;

    private static void resizeStatusBacking(View view, WindowInsetsCompat insets) {
        int top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top;
        var layout = view.getLayoutParams();
        if (layout.height != top) {
            layout.height = top;
            view.setLayoutParams(layout);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            var window = getWindow();
            var bars = WindowCompat.getInsetsController(window, window.getDecorView());
            // AppCompat and the bridge also apply system UI on activation. Reassert
            // the fixed dark status strip once this window owns the status bar.
            bars.setAppearanceLightStatusBars(false);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Keep a dark native status strip in both app themes. The WebView may still
        // switch independently between its light and dark page palettes.
        var window = getWindow();
        var decor = window.getDecorView();
        int barColor = getColor(R.color.canary_bar_surface);
        int statusColor = Color.rgb(48, 48, 48);
        decor.setBackgroundColor(statusColor);
        // Put an explicit surface behind translucent native status glyphs, not just
        // behind the WebView. Android 15 may ignore a statusBarColor assignment.
        window.setStatusBarColor(statusColor);
        if (Build.VERSION.SDK_INT >= 29) window.setStatusBarContrastEnforced(false);
        if (decor instanceof FrameLayout frame) {
            View statusBacking = new View(this);
            statusBacking.setBackgroundColor(statusColor);
            statusBacking.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            frame.addView(statusBacking, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, 0, Gravity.TOP));
            ViewCompat.setOnApplyWindowInsetsListener(statusBacking, (view, insets) -> {
                resizeStatusBacking(view, insets);
                return insets;
            });
            statusBacking.post(() -> {
                WindowInsetsCompat current = ViewCompat.getRootWindowInsets(statusBacking);
                if (current != null) resizeStatusBacking(statusBacking, current);
                ViewCompat.requestApplyInsets(statusBacking);
            });
        }
        findViewById(android.R.id.content).setBackgroundColor(barColor);
        var bars = WindowCompat.getInsetsController(window, decor);
        boolean lightSurface = getResources().getBoolean(R.bool.canary_light_system_bars);
        bars.setAppearanceLightStatusBars(false);
        bars.setAppearanceLightNavigationBars(lightSurface);
        var webView = getBridge().getWebView();
        if (webView.getParent() instanceof View parent) parent.setBackgroundColor(barColor);
        webView.setBackgroundColor(barColor);
        // WebView can report a different preferred scheme than the platform theme.
        // Supply a constant, one-way hint to the offline page; no native bridge is added.
        String themeScript = lightSurface
            ? "window.lemmaCanarySetTheme?.('light')"
            : "window.lemmaCanarySetTheme?.('dark')";
        getBridge().addWebViewListener(new WebViewListener() {
            @Override
            public void onPageLoaded(WebView loaded) {
                loaded.evaluateJavascript(themeScript, null);
            }
        });
        webView.getSettings().setBlockNetworkLoads(true);
        webView.getSettings().setAllowFileAccess(false);
        webView.getSettings().setAllowContentAccess(false);
        // Match the pinned upstream WebView text-zoom policy (100–200%).
        var fontScale = getResources().getConfiguration().fontScale;
        webView.getSettings().setTextZoom(Math.max(100, Math.min(200, Math.round(fontScale * 100f))));
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (backPending) return;
                backPending = true;
                webView.evaluateJavascript("window.lemmaCanaryBack?.() === true", handled -> {
                    backPending = false;
                    if (!isFinishing() && !isDestroyed() && !"true".equals(handled)) finish();
                });
            }
        });
    }
}
