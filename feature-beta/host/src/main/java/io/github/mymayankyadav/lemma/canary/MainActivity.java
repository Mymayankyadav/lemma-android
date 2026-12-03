package io.github.mymayankyadav.lemma.canary;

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
public final class MainActivity extends BridgeActivity {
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
        var fontScale = getResources().getConfiguration().fontScale;
        settings.setTextZoom(Math.max(100, Math.min(200, Math.round(fontScale * 100f))));

        bridge.setWebViewClient(new BridgeWebViewClient(bridge) {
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
                if (webView.canGoBack()) webView.goBack();
                else finish();
            }
        });
    }

    private static boolean canLoadDocument(Uri uri) {
        return isAppOrigin(uri)
            && ("/lemma/".equals(uri.getPath()) || "/lemma/index.html".equals(uri.getPath()));
    }

    private static boolean isAppOrigin(Uri uri) {
        return "https".equals(uri.getScheme()) && "localhost".equals(uri.getAuthority());
    }
}
