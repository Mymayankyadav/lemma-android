package io.github.mymayankyadav.lemma.bridge;

import java.net.IDN;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.json.JSONException;
import org.json.JSONObject;

/** Request and event boundary between the mini browser and the workspace. */
final class MiniBrowserContract {
    private static final List<String> MODES = Arrays.asList("float", "dock", "bubble", "full");
    private static final List<String> SOURCES = Arrays.asList("tutor", "reader", "money", "search", "today", "other");
    private static final List<String> SIZES = Arrays.asList("small", "medium", "large");
    private static final List<String> LAYOUTS = Arrays.asList("none", "dock-bottom", "dock-side");
    private static final List<String> ERRORS = Arrays.asList("unsupported", "invalid_request", "sign_in_required",
            "authentication_failed", "state_changed", "unavailable");

    private static final String WORKSPACE_EVENT = """
            (() => {
              const channel = window.androidBridge;
              if (window.top !== window || window.location.origin !== 'https://localhost' || !channel
                  || typeof channel.addEventListener !== 'function'
                  || typeof channel.removeEventListener !== 'function') return false;
              let path;
              try { path = decodeURIComponent(window.location.pathname); } catch { return false; }
              if (!path.startsWith('/lemma/') || path.split('/').includes('..')) return false;
              const event = %s;
              if (event.layout !== null) document.documentElement.style.setProperty('--lemma-peek', event.layout);
              window.dispatchEvent(new CustomEvent(event.name, {detail: event.detail}));
              return true;
            })()
            """;

    private MiniBrowserContract() {}

    static boolean validRequest(String method, JSONObject request) {
        if (request == null) return false;
        return switch (method) {
            case "browserPeek" -> request.length() == 3 && webAddress(request.opt("url"))
                    && oneOf(request.opt("mode"), MODES) && oneOf(request.opt("from"), SOURCES);
            case "browserPeekSet" -> oneOf(request.opt("mode"), MODES) && (request.length() == 1
                    || (request.length() == 2 && oneOf(request.opt("size"), SIZES)));
            case "browserPeekClose", "browserPeekContext" -> request.length() == 0;
            default -> false;
        };
    }

    static JSONObject checkedReply(String method, JSONObject response) throws JSONException {
        if (response == null) return null;
        Object ok = response.opt("ok");
        if (Boolean.FALSE.equals(ok)) {
            Object error = response.opt("error");
            boolean allowed = oneOf(error, ERRORS)
                    || ("browserPeekContext".equals(method) && "consent_required".equals(error));
            return allowed ? new JSONObject().put("ok", false).put("error", error) : null;
        }
        if (!Boolean.TRUE.equals(ok)) return null;
        boolean valid = switch (method) {
            case "browserPeek" -> response.length() == 3 && validPeekResult(response);
            case "browserPeekSet", "browserPeekClose" -> response.length() == 1;
            case "browserPeekContext" -> response.opt("title") instanceof String && webAddress(response.opt("url"))
                    && (response.length() == 3 || (response.length() == 4 && response.opt("selection") instanceof String));
            default -> false;
        };
        return valid ? response : null;
    }

    private static boolean validPeekResult(JSONObject response) {
        Object tabId = response.opt("tabId");
        return response.opt("shown") instanceof Boolean shown
                && (shown ? tabId instanceof String id && !id.isEmpty() : tabId == JSONObject.NULL);
    }

    static String stateScript(JSONObject state, String layout) {
        if (state == null || state.length() != 6 || !oneOf(layout, LAYOUTS)) return null;
        Object mode = state.opt("mode");
        Object tab = state.opt("tabId");
        Object title = state.opt("title");
        Object url = state.opt("url");
        Object loading = state.opt("loading");
        Object claude = state.opt("claude");
        if (mode == JSONObject.NULL) {
            if (tab != JSONObject.NULL || title != JSONObject.NULL || url != JSONObject.NULL
                    || !Boolean.FALSE.equals(loading) || !"none".equals(claude)) return null;
        } else if (!oneOf(mode, MODES) || !(tab instanceof String id) || id.isEmpty() || !(title instanceof String)
                || !(url instanceof String) || !(loading instanceof Boolean)
                || !("none".equals(claude) || "watch".equals(claude))) {
            return null;
        }
        if (!"dock".equals(mode) && !"none".equals(layout)) return null;
        try {
            JSONObject detail = new JSONObject().put("mode", mode).put("tabId", tab).put("title", title)
                    .put("url", url == JSONObject.NULL || webAddress(url) ? url : "")
                    .put("loading", loading).put("claude", claude);
            return eventScript("browserPeekState", detail, layout);
        } catch (JSONException invalid) {
            return null;
        }
    }

    static String contextReadyScript(String destination) {
        if (!"tutor".equals(destination) && !"notes".equals(destination)) return null;
        try {
            return eventScript("browserPeekContextReady", new JSONObject().put("destination", destination), JSONObject.NULL);
        } catch (JSONException invalid) {
            return null;
        }
    }

    private static String eventScript(String name, JSONObject detail, Object layout) throws JSONException {
        String data = new JSONObject().put("name", name).put("detail", detail).put("layout", layout).toString();
        return String.format(Locale.ROOT, WORKSPACE_EVENT, data.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029"));
    }

    private static boolean oneOf(Object value, List<String> values) {
        return value instanceof String text && values.contains(text);
    }

    private static boolean webAddress(Object value) {
        if (!(value instanceof String address)) return false;
        try {
            URI uri = URI.create(address);
            if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) return false;
            String authority = uri.getRawAuthority();
            if (authority == null || authority.contains("@") || authority.contains("%")) return false;
            if (uri.getHost() == null && authority.chars().anyMatch(character -> character > 127)) {
                int colon = authority.lastIndexOf(':');
                String host = colon < 0 ? authority : authority.substring(0, colon);
                String port = colon < 0 ? "" : authority.substring(colon);
                uri = URI.create("https://" + IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES) + port);
            }
            return uri.getHost() != null && uri.getPort() != 0 && uri.getPort() <= 65535;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }
}
