package io.github.mymayankyadav.lemma.canary;

import android.os.Bundle;
import androidx.activity.OnBackPressedCallback;
import com.getcapacitor.BridgeActivity;

public final class MainActivity extends BridgeActivity {
    private boolean backPending;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        var webView = getBridge().getWebView();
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
