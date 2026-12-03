package io.github.mymayankyadav.lemma.canary;

import android.webkit.WebView;
import android.widget.FrameLayout;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import io.github.mymayankyadav.lemma.theme.CanaryAppearanceView;
import java.util.Set;
import java.util.UUID;

/** The test host owns the appearance surface. The WebView can request only that surface. */
public final class AppearanceActivity extends MainActivity {
    static final String ORIGIN = "https://localhost";
    private WebView webView;
    private boolean transportReady;
    private boolean active;
    private String document;
    private String generation;
    private CanaryAppearanceView preview;

    @Override protected void prepareLocalSurface(WebView view) {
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

    @Override protected void onResume() {
        super.onResume();
        active = true;
        publishGeneration();
    }

    @Override protected void onPause() {
        active = false;
        revokeGeneration();
        super.onPause();
    }

    @Override protected void localDocumentStarted() {
        document = null;
        revokeGeneration();
    }

    @Override protected void localDocumentCommitted(WebView view, String url) {
        if (view != webView) return;
        document = AppearanceRequest.document(url);
        revokeGeneration();
        publishGeneration();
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
        preview = new CanaryAppearanceView(this, request.mode(), request.family(), this::closeLocalSurface);
        var content = findViewById(android.R.id.content);
        if (content instanceof FrameLayout parent) {
            webView.setImportantForAccessibility(WebView.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            parent.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        } else {
            preview = null;
        }
    }

    @Override protected boolean closeLocalSurface() {
        if (preview == null) return false;
        if (preview.getParent() instanceof FrameLayout parent) parent.removeView(preview);
        webView.setImportantForAccessibility(WebView.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        preview = null;
        return true;
    }
}
