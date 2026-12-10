package io.github.mymayankyadav.lemma.browser.mini;

import android.net.Uri;
import android.os.SystemClock;
import android.webkit.WebMessage;
import android.webkit.WebMessagePort;
import android.webkit.WebView;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.json.JSONException;
import org.json.JSONObject;

/** Copies modal visibility and Capture bounds from the trusted workspace document into native layout. */
final class WorkspaceBrowserSafety implements AutoCloseable {
    private static final long CHECK_INTERVAL_MS = 250;
    private static final long RESPONSE_TIMEOUT_MS = 1_000;
    private static final Uri ORIGIN = Uri.parse("https://localhost");
    private static final String OBSERVE = """
            (function(token) {
              if (window !== window.top || location.origin !== 'https://localhost') return false;
              let path;
              try { path = decodeURIComponent(location.pathname); } catch (error) { return false; }
              if (!path.startsWith('/lemma/') || path.includes(String.fromCharCode(92)) ||
                  path.split('/').some(part => part === '.' || part === '..')) return false;

              if (typeof window.__lemmaMiniWorkspaceDisconnect === 'function') window.__lemmaMiniWorkspaceDisconnect();
              let port, observer, last;
              const visible = node => {
                if (node.hidden || (node.tagName === 'DIALOG' && !node.open)) return false;
                const style = getComputedStyle(node);
                return node.getClientRects().length !== 0 && style.display !== 'none' &&
                    style.visibility !== 'hidden' && style.visibility !== 'collapse';
              };
              const report = (heartbeat = false) => {
                // The permanent S1 dock is also on the overlay layer; modal surfaces carry their own roles.
                const list = document.querySelectorAll('dialog[open],[role="alertdialog"],' +
                    '[role="dialog"][aria-modal="true"],[data-surface-role="S3"],[data-surface-role="S5"]');
                const obscured = Array.from(list).some(node => node.tagName === 'DIALOG' ? node.open : visible(node));
                const capture = document.querySelector('[data-v7-navigation="true"] button.v7-capture');
                const rect = capture && visible(capture) && capture.getBoundingClientRect();
                const viewport = window.visualViewport;
                const width = viewport ? viewport.width : innerWidth;
                const height = viewport ? viewport.height : innerHeight;
                const x = viewport ? viewport.offsetLeft : 0;
                const y = viewport ? viewport.offsetTop : 0;
                const bounds = rect && width > 0 && height > 0 ?
                    [(rect.left-x) / width, (rect.top-y) / height,
                     (rect.right-x) / width, (rect.bottom-y) / height] : null;
                const next = JSON.stringify({obscured, bounds});
                if (heartbeat || last !== next) port.postMessage(next);
                last = next;
              };
              const receive = event => {
                if (event.data !== token || event.ports.length !== 1 || port) return;
                port = event.ports[0];
                port.onmessage = event => {
                  if (event.data === 'close') disconnect();
                  else if (event.data === 'check') report(true);
                };
                observer = new MutationObserver(() => report());
                observer.observe(document.documentElement, {subtree: true, childList: true,
                  attributes: true, attributeFilter: ['open','class','style','hidden','role',
                    'aria-modal','aria-hidden','data-surface-role']});
                window.addEventListener('resize', changed);
                document.addEventListener('scroll', changed, true);
                if (window.visualViewport) {
                  window.visualViewport.addEventListener('resize', changed);
                  window.visualViewport.addEventListener('scroll', changed);
                }
                report(true);
              };
              const changed = () => report();
              const disconnect = () => {
                if (observer) observer.disconnect();
                if (port) port.close();
                window.removeEventListener('message', receive);
                window.removeEventListener('resize', changed);
                document.removeEventListener('scroll', changed, true);
                if (window.visualViewport) {
                  window.visualViewport.removeEventListener('resize', changed);
                  window.visualViewport.removeEventListener('scroll', changed);
                }
                window.removeEventListener('pagehide', disconnect);
                delete window.__lemmaMiniWorkspaceDisconnect;
              };
              window.__lemmaMiniWorkspaceDisconnect = disconnect;
              window.addEventListener('message', receive);
              window.addEventListener('pagehide', disconnect);
              return true;
            })
            """;

    /** Capture coordinates are fractions of the workspace WebView's current viewport. */
    record Capture(float left, float top, float right, float bottom) {}

    record Status(boolean obscured, Capture capture) {}

    private final WebView webView;
    private final Predicate<String> trusted;
    private final Consumer<Status> listener;
    private final Runnable periodic = this::check;
    private WebMessagePort channel;
    private String address;
    private long epoch;
    private long lastReply;
    private boolean active;
    private boolean connecting;
    private Status status = new Status(true, null);

    WorkspaceBrowserSafety(WebView webView, Predicate<String> trusted, Consumer<Status> listener) {
        this.webView = webView;
        this.trusted = trusted;
        this.listener = listener;
    }

    static boolean isWorkspaceUrl(String url) {
        if (url == null) return false;
        try {
            var address = new URI(url);
            String path = address.getPath();
            return "https".equalsIgnoreCase(address.getScheme()) && "localhost".equalsIgnoreCase(address.getHost())
                    && address.getRawUserInfo() == null && (address.getPort() == -1 || address.getPort() == 443)
                    && isWorkspacePath(path);
        } catch (URISyntaxException invalid) {
            return false;
        }
    }

    private static boolean isWorkspacePath(String path) {
        if (path == null || !path.startsWith("/lemma/") || path.indexOf('\\') != -1) return false;
        for (String segment : path.split("/", -1)) {
            if (segment.equals(".") || segment.equals("..")) return false;
        }
        return true;
    }

    long documentEpoch() { return epoch; }

    void verifyDocument() {
        if (address != null && (!address.equals(webView.getUrl()) || webView.getProgress() != 100)) disconnect();
    }

    boolean ready() {
        return active && channel != null && address != null && address.equals(webView.getUrl())
                && webView.getProgress() == 100 && !status.obscured();
    }

    void resume() {
        if (active) return;
        active = true;
        check();
    }

    private void check() {
        if (!active) return;
        String current = webView.getUrl();
        if (!trusted.test(current) || webView.getProgress() != 100) {
            if (address != null) disconnect();
        } else {
            long now = SystemClock.elapsedRealtime();
            if (!current.equals(address) || now - lastReply > RESPONSE_TIMEOUT_MS) disconnect();
            if (channel != null) {
                try {
                    channel.postMessage(new WebMessage("check"));
                } catch (IllegalStateException channelClosed) {
                    disconnect();
                }
            } else if (!connecting) {
                connect(current, now);
            }
        }
        webView.postDelayed(periodic, CHECK_INTERVAL_MS);
    }

    private void connect(String current, long now) {
        String token = UUID.randomUUID().toString();
        long session = ++epoch;
        address = current;
        lastReply = now;
        connecting = true;
        webView.evaluateJavascript(OBSERVE + "(" + JSONObject.quote(token) + ")", installed -> {
            if (!active || session != epoch) return;
            connecting = false;
            if (!"true".equals(installed) || !current.equals(webView.getUrl())) return;
            WebMessagePort[] ports = webView.createWebMessageChannel();
            channel = ports[0];
            channel.setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
                @Override
                public void onMessage(WebMessagePort port, WebMessage message) {
                    if (active && session == epoch && channel == port && current.equals(webView.getUrl())) {
                        receive(message.getData());
                    }
                }
            });
            try {
                webView.postWebMessage(new WebMessage(token, new WebMessagePort[]{ports[1]}), ORIGIN);
            } catch (IllegalStateException unavailable) {
                ports[1].close();
                disconnect();
            }
        });
    }

    private void receive(String data) {
        if (data == null || data.length() > 512) return;
        try {
            var message = new JSONObject(data);
            if (!(message.opt("obscured") instanceof Boolean obscured)) return;
            var bounds = message.optJSONArray("bounds");
            Capture capture = null;
            if (bounds != null && bounds.length() == 4) {
                float left = fraction(bounds.getDouble(0));
                float top = fraction(bounds.getDouble(1));
                float right = fraction(bounds.getDouble(2));
                float bottom = fraction(bounds.getDouble(3));
                if (right > left && bottom > top) capture = new Capture(left, top, right, bottom);
            }
            lastReply = SystemClock.elapsedRealtime();
            setStatus(new Status(obscured, capture));
        } catch (JSONException invalid) {
            disconnect();
        }
    }

    private static float fraction(double value) {
        return (float) Math.max(0, Math.min(1, value));
    }

    private void setStatus(Status next) {
        if (next.equals(status)) return;
        status = next;
        listener.accept(status);
    }

    private void disconnect() {
        epoch++;
        address = null;
        connecting = false;
        if (channel != null) {
            try {
                channel.postMessage(new WebMessage("close"));
            } catch (IllegalStateException dead) {
                // The previous workspace document already discarded its end of the channel.
            }
            channel.close();
            channel = null;
        }
        setStatus(new Status(true, null));
    }

    @Override
    public void close() {
        active = false;
        webView.removeCallbacks(periodic);
        disconnect();
    }
}
