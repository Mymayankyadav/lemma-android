package io.github.mymayankyadav.lemma.canary;

import android.os.Bundle;
import android.view.View;
import android.webkit.WebView;
import androidx.activity.OnBackPressedCallback;
import androidx.core.view.WindowCompat;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.WebViewListener;

public final class MainActivity extends BridgeActivity {
    private boolean backPending;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Use the same resource for the system-bar backing and its icon appearance,
        // regardless of the base AppCompat theme or WebView color-scheme preference.
        var window = getWindow();
        var decor = window.getDecorView();
        int barColor = getColor(R.color.canary_bar_surface);
        decor.setBackgroundColor(barColor);
        findViewById(android.R.id.content).setBackgroundColor(barColor);
        var bars = WindowCompat.getInsetsController(window, decor);
        boolean lightSurface = getResources().getBoolean(R.bool.canary_light_system_bars);
        bars.setAppearanceLightStatusBars(lightSurface);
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
