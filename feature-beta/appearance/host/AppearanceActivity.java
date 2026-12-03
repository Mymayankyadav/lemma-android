package io.github.mymayankyadav.lemma.canary;

import android.net.Uri;
import android.view.View;
import android.webkit.ValueCallback;
import android.webkit.WebView;
import android.widget.FrameLayout;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import com.getcapacitor.BridgeWebChromeClient;
import com.getcapacitor.WebViewListener;
import io.github.mymayankyadav.lemma.theme.CanaryAppearanceView;
import java.util.Set;
import java.util.UUID;

/** Owns the offline appearance and Pad document surfaces. */
public final class AppearanceActivity extends MainActivity {
    static final String ORIGIN = "https://localhost";
    private WebView webView;
    private boolean transportReady;
    private boolean active;
    private String document;
    private String generation;
    private CanaryAppearanceView preview;
    private PadDocuments padSave;

    @Override protected void load() {
        // Register before Bridge.load makes the first navigation.
        WebView view = findViewById(com.getcapacitor.android.R.id.webview);
        if (view != null) {
            view.getSettings().setBlockNetworkLoads(true);
            prepareLocalSurface(view);
            padSave = new PadDocuments(this, view);
            bridgeBuilder.addWebViewListener(new WebViewListener() {
                @Override public void onPageStarted(WebView sender) {
                    if (sender == webView) {
                        document = null;
                        revokeGeneration();
                        padSave.pageStarted();
                    }
                }

                @Override public void onPageCommitVisible(WebView sender, String url) {
                    if (sender == webView) {
                        document = AppearanceRequest.document(url);
                        revokeGeneration();
                        publishGeneration();
                        padSave.committed(url);
                    }
                }
            });
        }
        super.load();
        if (view != null && getBridge() != null) {
            view.setWebChromeClient(new BridgeWebChromeClient(getBridge()) {
                @Override public boolean onShowFileChooser(WebView sender, ValueCallback<Uri[]> result,
                                                           FileChooserParams request) {
                    // Only the owned Pad import can receive a selected file, via the bounded native reader.
                    result.onReceiveValue(null);
                    return true;
                }
            });
        }
    }

    private void prepareLocalSurface(WebView view) {
        webView = view;
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return;
        try {
            WebViewCompat.addWebMessageListener(view, "lemmaAppearance", Set.of(ORIGIN),
                (sender, message, origin, mainFrame, reply) -> {
                    if (sender != webView || message.getType() != WebMessageCompat.TYPE_STRING) return;
                    var request = AppearanceRequest.read(message.getData(), origin, mainFrame, sender.getUrl(),
                        active ? document : null, generation);
                    if (request != null && preview == null) openPreview(request);
                });
            transportReady = true;
        } catch (IllegalArgumentException | UnsupportedOperationException unavailable) {
            transportReady = false;
        }
    }

    @Override public void onResume() {
        super.onResume();
        active = true;
        publishGeneration();
        if (padSave != null) padSave.resume();
    }

    @Override public void onPause() {
        active = false;
        revokeGeneration();
        if (padSave != null) padSave.pause();
        super.onPause();
    }

    @Override protected void bundledHistoryChanged(String url) {
        if (padSave != null) padSave.navigation(url);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (padSave != null) padSave.focusChanged(focused);
    }

    @Override public void onDestroy() {
        if (padSave != null) padSave.destroy();
        super.onDestroy();
    }

    private void revokeGeneration() {
        generation = null;
        closeLocalSurface();
        if (webView != null && transportReady && document != null) sendGeneration("null");
    }

    private void publishGeneration() {
        if (!transportReady || !active || document == null
                || !document.equals(AppearanceRequest.document(webView.getUrl()))) return;
        generation = UUID.randomUUID().toString().replace("-", "");
        sendGeneration("'" + generation + "'");
    }

    private void sendGeneration(String value) {
        webView.evaluateJavascript("window.lemmaAppearanceGeneration=" + value
            + ";window.dispatchEvent(new Event('lemma-appearance-generation'));", null);
    }

    private void openPreview(AppearanceRequest request) {
        var content = findViewById(android.R.id.content);
        if (content instanceof FrameLayout parent) {
            preview = new CanaryAppearanceView(this, request.mode(), request.family(), this::closeLocalSurface);
            webView.setVisibility(View.INVISIBLE);
            parent.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        }
    }

    @Override protected boolean closeLocalSurface() {
        if (preview == null) return false;
        if (preview.getParent() instanceof FrameLayout parent) parent.removeView(preview);
        webView.setVisibility(View.VISIBLE);
        if (active) webView.requestFocus();
        preview = null;
        return true;
    }
}
