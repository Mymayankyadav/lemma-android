package io.github.mymayankyadav.lemma.canary;

import android.content.res.Configuration;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import androidx.activity.OnBackPressedCallback;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebViewClient;
import java.io.ByteArrayInputStream;
import java.util.Collections;

/** Hosts the real Core bundle inside the offline canary sandbox. */
public class MainActivity extends BridgeActivity {
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        var bridge = getBridge();
        if (bridge == null) return; // Capacitor already shows its missing WebView screen.
        var webView = bridge.getWebView();
        var settings = webView.getSettings();
        settings.setBlockNetworkLoads(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setSupportMultipleWindows(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        applyTextZoom(getResources().getConfiguration());
        prepareLocalSurface(webView);

        bridge.setWebViewClient(new BridgeWebViewClient(bridge) {
            @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                localDocumentStarted();
                super.onPageStarted(view, url, favicon);
            }

            @Override public void onPageCommitVisible(WebView view, String url) {
                super.onPageCommitVisible(view, url);
                localDocumentCommitted(view, url);
            }

            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                var uri = request.getUrl();
                var path = uri.getPath();
                if (isAppOrigin(uri) && path != null && path.startsWith("/lemma/")
                        && "GET".equals(request.getMethod())) {
                    return super.shouldInterceptRequest(view, request);
                }
                // Keep Capacitor's file, content and HTTP interceptor paths outside the canary.
                return new WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
                    Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
            }

            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !canLoadDocument(request.getUrl());
            }

            @Override public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return !canLoadDocument(Uri.parse(url));
            }
        });
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (closeLocalSurface()) return;
                String dispatch = "(() => { try { return typeof window.lemmaCanaryBack === 'function'"
                    + " ? window.lemmaCanaryBack(" + webView.canGoBack() + ") : 'unavailable';"
                    + " } catch { return 'unavailable'; } })()";
                webView.evaluateJavascript(dispatch, result -> {
                    switch (result == null ? "" : result) {
                        case "\"handled\"" -> { }
                        case "\"background\"" -> moveTaskToBack(true);
                        default -> backgroundForRecovery();
                    }
                });
            }
        });
    }

    protected void prepareLocalSurface(WebView view) {}
    protected void localDocumentStarted() {}
    protected void localDocumentCommitted(WebView view, String url) {}
    protected boolean closeLocalSurface() { return false; }

    private void backgroundForRecovery() {
        // A missing or failed page handler cannot tell us whether navigation would discard edits.
        moveTaskToBack(true);
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        applyTextZoom(configuration);
    }

    private void applyTextZoom(Configuration configuration) {
        var bridge = getBridge();
        if (bridge == null) return;
        var zoom = Math.max(100, Math.min(200, Math.round(configuration.fontScale * 100f)));
        bridge.getWebView().getSettings().setTextZoom(zoom);
    }

    private static boolean canLoadDocument(Uri uri) {
        return isAppOrigin(uri)
            && ("/lemma/".equals(uri.getPath()) || "/lemma/index.html".equals(uri.getPath()));
    }

    private static boolean isAppOrigin(Uri uri) {
        return "https".equals(uri.getScheme()) && "localhost".equals(uri.getAuthority());
    }
}
