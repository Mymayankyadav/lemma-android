package io.github.mymayankyadav.lemma.walk;

import android.app.Activity;
import android.app.Instrumentation;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.http.SslError;
import android.os.Bundle;
import android.webkit.SslErrorHandler;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** The same look as {@link WalkProbe}, as an ordinary app, and what a WebView in that app loads. */
public final class WalkProbeInstrumentation extends Instrumentation {
    private Bundle arguments;

    @Override
    public void onCreate(Bundle values) {
        super.onCreate(values);
        arguments = values;
        start();
    }

    @Override
    public void onStart() {
        Bundle result = new Bundle();
        try {
            String server = arguments.getString("server");
            JSONObject said = WalkProbe.look(server, arguments.getString("places"));
            said.put("web", page("https://" + server + "/__walk"));
            said.put("webOutside", page(arguments.getString("page")));
            var network = getContext().getSystemService(ConnectivityManager.class);
            var able = network.getNetworkCapabilities(network.getActiveNetwork());
            said.put("connected", able != null && able.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET));
            said.put("validated", able != null && able.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED));
            result.putString("walk", said.toString());
            finish(Activity.RESULT_OK, result);
        } catch (Throwable failure) {
            result.putString("failure", failure.toString());
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    /** The text of the page and whether the WebView calls itself online, or why it did not load. */
    private JSONObject page(String url) throws Exception {
        var said = new CompletableFuture<JSONObject>();
        WebView[] view = new WebView[1];
        runOnMainSync(() -> {
            view[0] = new WebView(getContext());
            view[0].getSettings().setJavaScriptEnabled(true);
            view[0].setWebViewClient(new WebViewClient() {
                @Override
                public void onReceivedError(WebView web, WebResourceRequest request, WebResourceError error) {
                    if (request.isForMainFrame()) refuse(String.valueOf(error.getDescription()));
                }

                @Override
                public void onReceivedSslError(WebView web, SslErrorHandler handler, SslError error) {
                    handler.cancel();
                    refuse(error.toString());
                }

                @Override
                public void onPageFinished(WebView web, String address) {
                    web.evaluateJavascript("({text: document.body.innerText.slice(0, 500), online: navigator.onLine})", value -> {
                        try {
                            said.complete(new JSONObject(value));
                        } catch (org.json.JSONException unreadable) {
                            refuse("unreadable page: " + value);
                        }
                    });
                }

                private void refuse(String why) {
                    try {
                        said.complete(new JSONObject().put("refused", why));
                    } catch (org.json.JSONException impossible) {
                        said.completeExceptionally(impossible);
                    }
                }
            });
            view[0].loadUrl(url);
        });
        try {
            return said.get(30, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException late) {
            return new JSONObject().put("refused", "no answer in 30 s");
        } finally {
            runOnMainSync(view[0]::destroy);
        }
    }
}
