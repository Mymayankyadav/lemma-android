package io.github.mymayankyadav.lemma.bridge;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.WebView;
import com.getcapacitor.Bridge;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.WebViewListener;
import com.getcapacitor.annotation.CapacitorPlugin;
import io.github.mymayankyadav.lemma.AndroidAppSecurity;
import io.github.mymayankyadav.lemma.AppSecurityBridge;
import io.github.mymayankyadav.lemma.SessionStore;
import io.github.mymayankyadav.lemma.MainActivity;
import io.github.mymayankyadav.lemma.WorkspaceBridgeAccess;
import io.github.mymayankyadav.lemma.browser.BrowserEntry;
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserLayer;
import io.github.mymayankyadav.lemma.browser.BrowserSearch;
import io.github.mymayankyadav.lemma.lifedata.PhoneDataProvider;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.JSONException;
import org.json.JSONObject;

/** Installed Life bridge surface for the Android workspace. */
@CapacitorPlugin(name = "LemmaLife")
public class LifeBridgeFacade extends Plugin {
    public static final int BRIDGE_VERSION = 5;
    static final int LEGACY_BRIDGE_VERSION = 4;

    private static final String[] CAPABILITIES = {"browser", "miniBrowser", "browserWatch", "browserDrive", "lookups",
        "health", "usage", "imap", "memorySignals", "approvals", "deviceRevocation", "rulesSigning",
        "activityIntake", "moneyIntake"};
    private static final int MAX_BROWSER_QUERY_LENGTH = 512;
    private static final int MAX_BROWSER_SEARCH_LIMIT = 50;
    private static final long MINI_BROWSER_CAPABILITIES_TIMEOUT_MS = 10_000;
    private static final String SITE_ACCESS_LIST = "siteAccessList";
    private static final String SITE_ACCESS_REVOKE = "siteAccessRevoke";
    private final ExecutorService siteSettings = Executors.newFixedThreadPool(2, task -> {
        Thread thread = new Thread(task, "lemma-site-access-bridge");
        thread.setDaemon(true);
        return thread;
    });
    private volatile boolean destroyed;
    private MiniBrowserLayer miniBrowser;
    private volatile long miniBrowserDocument;
    private boolean miniBrowserPageLoading;
    private String miniBrowserStateScript;
    private long miniBrowserConsentVersion;
    private BooleanSupplier miniBrowserContextOwner;
    private final WebViewListener miniBrowserNavigation = new WebViewListener() {
        @Override public void onPageStarted(WebView webView) {
            miniBrowserDocument++;
            miniBrowserPageLoading = true;
            clearMiniBrowserConsent();
        }

        @Override public void onPageLoaded(WebView webView) {
            miniBrowserPageLoading = false;
            emitMiniBrowserState();
        }
    };

    protected void invoke(String method, PluginCall call) {
        Bridge bridge = destroyed ? null : getBridge();
        switch (method) {
            case "setSecureWindow" -> AppSecurityBridge.setSecureWindow(bridge, call);
            case "confirmAppLock" -> AppSecurityBridge.confirmAppLock(bridge, call);
            case "lifeCapabilities" -> resolveCapabilities(bridge, call);
            case "browserOpen" -> resolveBrowserOpen(bridge, call);
            case "browserDrive" -> resolveSearchRun(bridge, call);
            case "browserPeek", "browserPeekSet", "browserPeekClose", "browserPeekContext" ->
                    resolveMiniBrowser(bridge, method, call);
            case "browserSearchLocal", "browserSuggest", "browserSettingsOpen", "browserOpenTab" ->
                resolveBrowserSearch(bridge, method, call);
            case SITE_ACCESS_LIST, SITE_ACCESS_REVOKE -> resolveSiteAccess(bridge, method, call);
            case "healthStatus", "healthRequest", "usageStatus", "openUsageAccess", "usageSet",
                    "mailImapStatus", "mailImapConnect", "localMeasure" -> resolvePhoneData(bridge, method, call);
            case "phoneDataOpen" -> resolvePhoneDataOpen(bridge, call);
            default -> call.resolve(failure("unsupported"));
        }
    }

    static boolean isSiteAccessMethod(String method) {
        return SITE_ACCESS_LIST.equals(method) || SITE_ACCESS_REVOKE.equals(method);
    }

    private void resolveSiteAccess(Bridge bridge, String method, PluginCall call) {
        var request = call.getData();
        if (!validSiteAccessRequest(method, request)) {
            call.resolve(failure("invalid_request"));
            return;
        }
        String owner = request.optString("expected_owner");
        String arguments = request.toString();
        AtomicBoolean completed = new AtomicBoolean();
        Consumer<JSObject> reply = result -> {
            if (completed.compareAndSet(false, true)) call.resolve(result);
        };
        withWorkspace(bridge, (activity, current) -> {
            if (!AndroidAppSecurity.featureEnabled(activity)) {
                reply.accept(failure("unsupported"));
                return;
            }
            String session = siteAccessSession(SessionStore.load(activity), owner);
            if (session == null || destroyed || !current.getAsBoolean()) {
                reply.accept(failure("state_changed"));
                return;
            }
            Context app = activity.getApplicationContext();
            siteSettings.execute(() -> {
                JSObject result = callSiteAccess(app, method, owner, session, arguments);
                activity.runOnUiThread(() -> reply.accept(!destroyed && current.getAsBoolean()
                        ? result : failure("state_changed")));
            });
        }, reason -> reply.accept(failure(reason)));
    }

    static boolean validSiteAccessRequest(String method, JSONObject request) {
        if (request == null || !canonicalUuid(request.opt("expected_owner"))) return false;
        if (SITE_ACCESS_LIST.equals(method)) return request.length() == 1;
        if (!SITE_ACCESS_REVOKE.equals(method) || request.length() != 4
                || !canonicalUuid(request.opt("operation_id")) || !"phone".equals(request.opt("revoked_from"))) return false;
        var target = request.optJSONObject("target");
        if (target == null || target.length() != 2) return false;
        return switch (target.optString("kind")) {
            case "grant" -> target.opt("grant_id") instanceof String id && id.matches("[a-z0-9_-]{1,64}");
            case "installed" -> target.opt("origin") instanceof String origin && exactHttpsOrigin(origin);
            default -> false;
        };
    }

    private static boolean exactHttpsOrigin(String value) {
        try {
            var origin = URI.create(value);
            return value.length() <= 300 && "https".equals(origin.getScheme()) && origin.getHost() != null
                    && origin.getRawUserInfo() == null && origin.getPort() != 443 && origin.getPort() <= 65535
                    && value.equals("https://" + origin.getRawAuthority());
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private static boolean canonicalUuid(Object value) {
        try {
            return value instanceof String id && UUID.fromString(id).toString().equals(id);
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    static String siteAccessSession(SessionStore.Session session, String owner) {
        if (session == null || !owner.equals(session.ownerId)) return null;
        try {
            String[] parts = session.accessToken.split("\\.", -1);
            if (parts.length != 3) return null;
            var claims = new JSONObject(new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
            var auth = claims.opt("session_id");
            return owner.equals(claims.opt("sub")) && canonicalUuid(auth) ? (String) auth : null;
        } catch (JSONException | IllegalArgumentException malformed) {
            return null;
        }
    }

    private static JSObject callSiteAccess(Context app, String method, String owner, String authSession, String arguments) {
        try {
            var uri = Uri.parse("content://" + app.getPackageName() + ".lemma.siteaccess");
            var input = new Bundle();
            input.putString("request", arguments);
            var response = app.getContentResolver().call(uri, method, authSession, input);
            String body = response == null ? null : response.getString("reply");
            if (body == null) return failure("unavailable");
            var result = new JSObject(body);
            return Boolean.TRUE.equals(result.opt("ok")) && owner.equals(result.opt("owner_id"))
                    ? result : failure("unavailable");
        } catch (IllegalArgumentException absent) {
            return failure("unsupported");
        } catch (JSONException | RuntimeException unavailable) {
            return failure("unavailable");
        }
    }

    private void resolveCapabilities(Bridge bridge, PluginCall call) {
        AtomicBoolean completed = new AtomicBoolean();
        Consumer<JSObject> reply = result -> {
            if (completed.compareAndSet(false, true)) call.resolve(result);
        };
        withWorkspace(bridge, (activity, current) -> {
            int version = requestedBridgeVersion(call.getData());
            if (version == 0) {
                reply.accept(failure("invalid_request"));
                return;
            }
            // v4 clients cache a successful availability reply for this document.
            var webView = bridge == null ? null : bridge.getWebView();
            Runnable timeout = () -> reply.accept(failure("unavailable"));
            if (webView != null) webView.postDelayed(timeout, MINI_BROWSER_CAPABILITIES_TIMEOUT_MS);
            miniBrowserReadiness(activity).whenComplete((ready, error) -> {
                if (webView != null) webView.removeCallbacks(timeout);
                if (completed.get()) return;
                if (error != null) {
                    reply.accept(failure("unavailable"));
                    return;
                }
                try {
                    replyCapabilities(activity, current, version, Boolean.TRUE.equals(ready), reply);
                } catch (RuntimeException unavailable) {
                    reply.accept(failure("unavailable"));
                }
            });
        }, reason -> reply.accept(failure(reason)));
    }

    CompletionStage<Boolean> miniBrowserReadiness(Activity activity) {
        return activity instanceof MainActivity main ? main.miniBrowserReadiness()
                : CompletableFuture.completedFuture(miniBrowser != null);
    }

    private void replyCapabilities(Activity activity, BooleanSupplier current, int version, boolean miniReady,
            Consumer<JSObject> reply) {
        if (destroyed || !current.getAsBoolean()) {
            reply.accept(failure("state_changed"));
            return;
        }
        PhoneDataProvider provider = phoneDataProvider(activity);
        boolean browserEnabled = BrowserEntry.isAvailable(activity);
        if (provider == null) {
            reply.accept(capabilities(version, AndroidAppSecurity.featureEnabled(activity), browserEnabled, miniReady));
            return;
        }
        provider.phoneDataCapabilities(activity, current, data -> {
            if (destroyed || !current.getAsBoolean()) {
                reply.accept(failure("state_changed"));
                return;
            }
            // The web handshake allows the installed phone-data calls. Activity intake and app security
            // still each read the shared Life resource independently.
            JSObject result = capabilities(version, true, browserEnabled, miniReady);
            JSONObject values = result.optJSONObject("capabilities");
            for (String name : new String[] {"health", "usage", "imap"}) {
                JSONObject value = data == null ? null : data.optJSONObject(name);
                if (value != null) {
                    try { values.put(name, value); }
                    catch (JSONException invalid) { reply.accept(failure("unavailable")); return; }
                }
            }
            reply.accept(result);
        });
    }

    private void resolveSearchRun(Bridge bridge, PluginCall call) {
        JSONObject request = call.getData();
        if (!SearchRunAdapter.valid(request)) {
            call.resolve(failure("invalid_request"));
            return;
        }
        resolveInWorkspace(bridge, call, (activity, current) -> {
            if (!AndroidAppSecurity.featureEnabled(activity) || !BrowserEntry.isAvailable(activity)
                    || !SearchRunAdapter.available()) return failure("unsupported");
            var session = SessionStore.load(activity);
            if (session == null || !current.getAsBoolean() || !activity.hasWindowFocus()) return failure("state_changed");
            return SearchRunAdapter.open(session.ownerId, request)
                ? new JSObject().put("ok", true) : failure("unavailable");
        });
    }

    private void resolveBrowserOpen(Bridge bridge, PluginCall call) {
        JSObject request = call.getData();
        Object url = request == null ? null : request.opt("url");
        Object site = request == null ? null : request.opt("site");
        int knownFields = (url == null ? 0 : 1) + (site == null ? 0 : 1);
        if (request == null || request.length() != knownFields || (url != null && !(url instanceof String))
                || (site != null && !(site instanceof String))) {
            call.resolve(failure("invalid_request"));
            return;
        }
        String address = (String) url;
        resolveInWorkspace(bridge, call, (activity, current) -> {
            // A7 launches the personal browser. The A9 site selector needs site-profile support.
            if (site != null || !BrowserEntry.isAvailable(activity)) return failure("unsupported");
            if (address != null && !BrowserEntry.isWebAddress(address)) return failure("invalid_request");
            if (!current.getAsBoolean()) return failure("state_changed");
            return openBrowser(activity, address) ? new JSObject().put("ok", true) : failure("unavailable");
        });
    }

    /** Called on the UI thread once the activity has installed its mini-browser layer. */
    public void attachMiniBrowser() {
        Bridge bridge = getBridge();
        if (destroyed || bridge == null || miniBrowser != null) return;
        MiniBrowserLayer layer = MiniBrowserLayer.find(bridge.getActivity());
        if (layer == null) return;
        miniBrowser = layer;
        bridge.addWebViewListener(miniBrowserNavigation);
        layer.setContextReadyListener(this::onMiniBrowserContextReady);
        layer.setStateListener(state -> {
            miniBrowserStateScript = MiniBrowserContract.stateScript(state, layer.workspaceLayout());
            emitMiniBrowserState();
        });
    }

    private boolean canEmitMiniBrowserEvent(Bridge bridge) {
        return !destroyed && !miniBrowserPageLoading && bridge != null
                && WorkspaceBridgeAccess.isWorkspaceActive(bridge.getActivity(), bridge);
    }

    private void emitMiniBrowserState() {
        Bridge bridge = getBridge();
        if (miniBrowserStateScript != null && canEmitMiniBrowserEvent(bridge)) {
            bridge.getWebView().evaluateJavascript(miniBrowserStateScript, null);
        }
    }

    private void clearMiniBrowserConsent() {
        miniBrowserConsentVersion++;
        miniBrowserContextOwner = null;
        if (miniBrowser != null) miniBrowser.clearContextConsent();
    }

    private void onMiniBrowserContextReady(String destination) {
        miniBrowserContextOwner = null;
        long consent = ++miniBrowserConsentVersion;
        String script = MiniBrowserContract.contextReadyScript(destination);
        Bridge bridge = getBridge();
        if (script == null || !canEmitMiniBrowserEvent(bridge)) {
            clearMiniBrowserConsent();
            return;
        }
        withWorkspace(bridge, (activity, current) -> {
            if (consent != miniBrowserConsentVersion) return;
            if (!canEmitMiniBrowserEvent(bridge) || !current.getAsBoolean()) {
                clearMiniBrowserConsent();
                return;
            }
            miniBrowserContextOwner = current;
            bridge.getWebView().evaluateJavascript(script, delivered -> {
                if (consent == miniBrowserConsentVersion && !"true".equals(delivered)) clearMiniBrowserConsent();
            });
        }, error -> {
            if (consent == miniBrowserConsentVersion) clearMiniBrowserConsent();
        });
    }

    private void resolveMiniBrowser(Bridge bridge, String method, PluginCall call) {
        JSONObject request = call.getData();
        if (!MiniBrowserContract.validRequest(method, request)
                || ("browserPeek".equals(method) && !BrowserEntry.isWebAddress((String) request.opt("url")))) {
            call.resolve(failure("invalid_request"));
            return;
        }

        long document = miniBrowserDocument;
        AtomicBoolean completed = new AtomicBoolean();
        Consumer<JSObject> reply = result -> {
            if (completed.compareAndSet(false, true)) call.resolve(result);
        };
        withWorkspace(bridge, (activity, current) -> {
            MiniBrowserLayer layer = miniBrowser;
            if (layer == null) {
                reply.accept(failure("unsupported"));
                return;
            }
            BooleanSupplier fresh = () -> !destroyed && !miniBrowserPageLoading && miniBrowser == layer
                    && miniBrowserDocument == document && current.getAsBoolean();
            if (!fresh.getAsBoolean()) {
                reply.accept(failure("state_changed"));
                return;
            }
            Consumer<JSONObject> settle = result -> activity.runOnUiThread(() -> {
                if (!fresh.getAsBoolean()) {
                    reply.accept(failure("state_changed"));
                    return;
                }
                try {
                    JSONObject checked = MiniBrowserContract.checkedReply(method, result);
                    reply.accept(checked == null ? failure("unavailable") : JSObject.fromJSONObject(checked));
                } catch (JSONException invalid) {
                    reply.accept(failure("unavailable"));
                }
            });
            switch (method) {
                case "browserPeek" -> layer.peek(request, settle);
                case "browserPeekSet" -> layer.set(request, settle);
                case "browserPeekClose" -> layer.closeBrowser(settle);
                case "browserPeekContext" -> {
                    BooleanSupplier owner = miniBrowserContextOwner;
                    miniBrowserContextOwner = null;
                    if (owner == null) reply.accept(failure("consent_required"));
                    else if (owner.getAsBoolean()) layer.context(settle);
                    else {
                        clearMiniBrowserConsent();
                        reply.accept(failure("consent_required"));
                    }
                }
                default -> reply.accept(failure("unsupported"));
            }
        }, error -> reply.accept(failure(error)));
    }

    @FunctionalInterface
    private interface BrowserOperation {
        void call(Activity activity, BooleanSupplier current, Consumer<JSONObject> reply);
    }

    private void resolveBrowserSearch(Bridge bridge, String method, PluginCall call) {
        BrowserOperation operation = browserOperation(method, call.getData());
        if (operation == null) {
            call.resolve(failure("invalid_request"));
            return;
        }

        AtomicBoolean completed = new AtomicBoolean();
        Consumer<JSObject> reply = result -> {
            if (completed.compareAndSet(false, true)) call.resolve(result);
        };
        withWorkspace(bridge, (activity, current) -> {
            try {
                BooleanSupplier active = () -> !destroyed && current.getAsBoolean();
                if (!active.getAsBoolean()) {
                    reply.accept(failure("state_changed"));
                    return;
                }
                if (!browserSearchAvailable(activity, method)) {
                    reply.accept(failure("unsupported"));
                    return;
                }
                operation.call(activity, active, result -> {
                    try {
                        reply.accept(active.getAsBoolean() ? JSObject.fromJSONObject(result) : failure("state_changed"));
                    } catch (JSONException | RuntimeException unavailable) {
                        reply.accept(failure("unavailable"));
                    }
                });
            } catch (RuntimeException unavailable) {
                reply.accept(failure("unavailable"));
            }
        }, reason -> reply.accept(failure(reason)));
    }

    private BrowserOperation browserOperation(String method, JSONObject request) {
        if (request == null) return null;
        int fields = request.length();
        String query = request.opt("q") instanceof String text && text.length() <= MAX_BROWSER_QUERY_LENGTH ? text : null;
        return switch (method) {
            case "browserSearchLocal" -> {
                if (fields != 2 || query == null || !(request.opt("limit") instanceof Number number)) yield null;
                int limit = number.intValue();
                if (limit < 1 || limit > MAX_BROWSER_SEARCH_LIMIT || limit != number.doubleValue()) yield null;
                yield (activity, current, reply) -> searchBrowserLocal(activity, query, limit, current, reply);
            }
            case "browserSuggest" -> fields == 1 && query != null
                ? (activity, current, reply) -> suggestBrowser(activity, query, current, reply) : null;
            case "browserSettingsOpen" -> fields == 0 ? this::openBrowserSettings : null;
            case "browserOpenTab" -> {
                Object background = request.opt("background");
                if (fields != (background == null ? 1 : 2) || !(request.opt("url") instanceof String url)
                        || (background != null && !(background instanceof Boolean)) || !BrowserEntry.isWebAddress(url)) {
                    yield null;
                }
                boolean openInBackground = Boolean.TRUE.equals(background);
                yield (activity, current, reply) -> openBrowserTab(activity, url, openInBackground, current, reply);
            }
            default -> null;
        };
    }

    boolean browserSearchAvailable(Activity activity, String method) {
        return BrowserSearch.isAvailable(activity, method);
    }

    void searchBrowserLocal(Activity activity, String query, int limit, BooleanSupplier current,
            Consumer<JSONObject> reply) {
        BrowserSearch.searchLocal(activity, query, limit, current, reply);
    }

    void suggestBrowser(Activity activity, String query, BooleanSupplier current, Consumer<JSONObject> reply) {
        BrowserSearch.suggest(activity, query, current, reply);
    }

    void openBrowserSettings(Activity activity, BooleanSupplier current, Consumer<JSONObject> reply) {
        BrowserSearch.openSettings(activity, current, reply);
    }

    void openBrowserTab(Activity activity, String url, boolean background, BooleanSupplier current,
            Consumer<JSONObject> reply) {
        BrowserSearch.openTab(activity, url, background, current, reply);
    }

    private void resolveInWorkspace(Bridge bridge, PluginCall call,
            BiFunction<Activity, BooleanSupplier, JSObject> operation) {
        AtomicBoolean completed = new AtomicBoolean();
        withWorkspace(bridge, (activity, current) -> {
            if (!completed.compareAndSet(false, true)) return;
            JSObject result;
            try {
                result = operation.apply(activity, () -> !destroyed && current.getAsBoolean());
            } catch (RuntimeException unavailable) {
                result = failure("unavailable");
            }
            call.resolve(result);
        }, error -> {
            if (completed.compareAndSet(false, true)) call.resolve(failure(error));
        });
    }

    private void resolvePhoneData(Bridge bridge, String method, PluginCall call) {
        PhoneDataProvider provider = phoneDataProvider(bridge == null ? null : bridge.getActivity());
        if (provider == null) {
            call.resolve(failure("unsupported"));
            return;
        }
        AtomicBoolean completed = new AtomicBoolean();
        Consumer<JSObject> reply = result -> {
            if (completed.compareAndSet(false, true)) call.resolve(result);
        };
        withWorkspace(bridge, (activity, current) -> {
            JSONObject arguments = call.getData();
            if (arguments == null || ((method.endsWith("Status") || "openUsageAccess".equals(method))
                    && arguments.length() != 0)) {
                reply.accept(failure("invalid_request"));
                return;
            }
            provider.phoneDataCall(method, activity, arguments, current, data -> {
                if (destroyed || !current.getAsBoolean()) reply.accept(failure("state_changed"));
                else {
                    try { reply.accept(new JSObject(data.toString())); }
                    catch (Exception malformed) { reply.accept(failure("unavailable")); }
                }
            });
        }, reason -> reply.accept(failure(reason)));
    }

    /** A29: More › Phone data opens the installed phone data screen; Community has none and refuses. */
    private void resolvePhoneDataOpen(Bridge bridge, PluginCall call) {
        PhoneDataProvider provider = phoneDataProvider(bridge == null ? null : bridge.getActivity());
        if (provider == null) {
            call.resolve(failure("unsupported"));
            return;
        }
        JSONObject arguments = call.getData();
        if (arguments == null || arguments.length() != 0) {
            call.resolve(failure("invalid_request"));
            return;
        }
        AtomicBoolean completed = new AtomicBoolean();
        Consumer<JSObject> reply = result -> {
            if (completed.compareAndSet(false, true)) call.resolve(result);
        };
        withWorkspace(bridge, (activity, current) -> {
            if (destroyed || !current.getAsBoolean()) reply.accept(failure("state_changed"));
            else if (provider.phoneDataOpen(activity)) reply.accept(new JSObject().put("ok", true));
            else reply.accept(failure("unavailable"));
        }, reason -> reply.accept(failure(reason)));
    }

    void withWorkspace(Bridge bridge, BiConsumer<Activity, BooleanSupplier> operation,
            Consumer<String> refuse) {
        WorkspaceBridgeAccess.withCurrentSession(bridge, operation, refuse);
    }

    boolean openBrowser(Activity activity, String url) {
        return BrowserEntry.open(activity, url);
    }

    protected PhoneDataProvider phoneDataProvider(Activity activity) {
        return activity != null && activity.getApplication() instanceof PhoneDataProvider provider ? provider : null;
    }

    /** A23 and the OS-L48 workspace use the v4 no-argument handshake. */
    static int requestedBridgeVersion(JSONObject request) {
        if (request == null) return 0;
        if (request.length() == 0) return LEGACY_BRIDGE_VERSION;
        if (request.length() == 1 && request.opt("bridgeVersion") instanceof Number version
                && version.doubleValue() == BRIDGE_VERSION) return BRIDGE_VERSION;
        return 0;
    }

    private static JSObject capabilities(int version, boolean lifeEnabled, boolean browserEnabled, boolean miniBrowserEnabled) {
        JSObject capabilities = new JSObject();
        for (String name : CAPABILITIES) {
            boolean available = (browserEnabled && name.equals("browser")) || (miniBrowserEnabled && name.equals("miniBrowser"))
                || (lifeEnabled && browserEnabled && name.equals("browserDrive") && SearchRunAdapter.available());
            capabilities.put(name, new JSObject().put("available", available).put("permission", "not-needed"));
        }
        return new JSObject().put("ok", true).put("bridgeVersion", version)
            .put("enabled", lifeEnabled || browserEnabled || miniBrowserEnabled)
            .put("capabilities", capabilities);
    }

    private static JSObject failure(String error) {
        return new JSObject().put("ok", false).put("error", error);
    }

    @Override
    public void load() {
        restoreSecureWindow();
    }

    @Override
    protected void handleOnStart() {
        restoreSecureWindow();
        super.handleOnStart();
    }

    private void restoreSecureWindow() {
        try {
            Bridge bridge = getBridge();
            Activity activity = bridge == null ? null : bridge.getActivity();
            if (!destroyed && activity != null && !activity.isFinishing() && !activity.isDestroyed()
                    && activity.getWindow() != null) AndroidAppSecurity.restoreSecureWindow(activity);
        } catch (RuntimeException unavailable) {
            // The host activity or its window can become unavailable during bridge startup.
        }
    }

    @Override
    protected void handleOnDestroy() {
        destroyed = true;
        siteSettings.shutdownNow();
        Bridge bridge = getBridge();
        if (miniBrowser != null) {
            clearMiniBrowserConsent();
            miniBrowser.setContextReadyListener(null);
            miniBrowser.setStateListener(null);
            miniBrowserStateScript = null;
            miniBrowser = null;
            if (bridge != null) bridge.removeWebViewListener(miniBrowserNavigation);
        }
        if (bridge != null) AndroidAppSecurity.cancelAppLock(bridge.getActivity());
        super.handleOnDestroy();
    }

    @PluginMethod
    public void lifeCapabilities(PluginCall call) {
        invoke("lifeCapabilities", call);
    }

    @PluginMethod
    public void browserOpen(PluginCall call) {
        invoke("browserOpen", call);
    }

    @PluginMethod
    public void browserPeek(PluginCall call) {
        invoke("browserPeek", call);
    }

    @PluginMethod
    public void browserPeekSet(PluginCall call) {
        invoke("browserPeekSet", call);
    }

    @PluginMethod
    public void browserPeekClose(PluginCall call) {
        invoke("browserPeekClose", call);
    }

    @PluginMethod
    public void browserPeekContext(PluginCall call) {
        invoke("browserPeekContext", call);
    }

    @PluginMethod
    public void browserSearchLocal(PluginCall call) {
        invoke("browserSearchLocal", call);
    }

    @PluginMethod
    public void browserSuggest(PluginCall call) {
        invoke("browserSuggest", call);
    }

    @PluginMethod
    public void browserSettingsOpen(PluginCall call) {
        invoke("browserSettingsOpen", call);
    }

    @PluginMethod
    public void browserOpenTab(PluginCall call) {
        invoke("browserOpenTab", call);
    }

    @PluginMethod
    public void siteAccessList(PluginCall call) {
        invoke(SITE_ACCESS_LIST, call);
    }

    @PluginMethod
    public void siteAccessRevoke(PluginCall call) {
        invoke(SITE_ACCESS_REVOKE, call);
    }

    @PluginMethod
    public void browserDrive(PluginCall call) {
        invoke("browserDrive", call);
    }

    @PluginMethod
    public void browserWatch(PluginCall call) {
        invoke("browserWatch", call);
    }

    @PluginMethod
    public void browserSessions(PluginCall call) {
        invoke("browserSessions", call);
    }

    @PluginMethod
    public void browserStop(PluginCall call) {
        invoke("browserStop", call);
    }

    @PluginMethod
    public void siteConnect(PluginCall call) {
        invoke("siteConnect", call);
    }

    @PluginMethod
    public void siteForget(PluginCall call) {
        invoke("siteForget", call);
    }

    @PluginMethod
    public void siteStatus(PluginCall call) {
        invoke("siteStatus", call);
    }

    @PluginMethod
    public void rulesGet(PluginCall call) {
        invoke("rulesGet", call);
    }

    @PluginMethod
    public void rulesSet(PluginCall call) {
        invoke("rulesSet", call);
    }

    @PluginMethod
    public void lookupWindowStart(PluginCall call) {
        invoke("lookupWindowStart", call);
    }

    @PluginMethod
    public void lookupStop(PluginCall call) {
        invoke("lookupStop", call);
    }

    @PluginMethod
    public void lookupStatus(PluginCall call) {
        invoke("lookupStatus", call);
    }

    @PluginMethod
    public void approvalsPending(PluginCall call) {
        invoke("approvalsPending", call);
    }

    @PluginMethod
    public void approvalDecide(PluginCall call) {
        invoke("approvalDecide", call);
    }

    @PluginMethod
    public void intakeSettings(PluginCall call) {
        invoke("intakeSettings", call);
    }

    @PluginMethod
    public void intakeSet(PluginCall call) {
        invoke("intakeSet", call);
    }

    @PluginMethod
    public void openNotificationAccess(PluginCall call) {
        invoke("openNotificationAccess", call);
    }

    @PluginMethod
    public void openRestrictedSettingsHelp(PluginCall call) {
        invoke("openRestrictedSettingsHelp", call);
    }

    @PluginMethod
    public void healthStatus(PluginCall call) {
        invoke("healthStatus", call);
    }

    @PluginMethod
    public void healthRequest(PluginCall call) {
        invoke("healthRequest", call);
    }

    @PluginMethod
    public void usageStatus(PluginCall call) {
        invoke("usageStatus", call);
    }

    @PluginMethod
    public void openUsageAccess(PluginCall call) {
        invoke("openUsageAccess", call);
    }

    @PluginMethod
    public void usageSet(PluginCall call) {
        invoke("usageSet", call);
    }

    @PluginMethod
    public void memorySignals(PluginCall call) {
        invoke("memorySignals", call);
    }

    @PluginMethod
    public void mailImapStatus(PluginCall call) {
        invoke("mailImapStatus", call);
    }

    @PluginMethod
    public void mailImapConnect(PluginCall call) {
        invoke("mailImapConnect", call);
    }

    @PluginMethod
    public void localMeasure(PluginCall call) {
        invoke("localMeasure", call);
    }

    @PluginMethod
    public void phoneDataOpen(PluginCall call) {
        invoke("phoneDataOpen", call);
    }

    @PluginMethod
    public void deviceRevokeSelf(PluginCall call) {
        invoke("deviceRevokeSelf", call);
    }

    @PluginMethod
    public void setSecureWindow(PluginCall call) {
        invoke("setSecureWindow", call);
    }

    @PluginMethod
    public void confirmAppLock(PluginCall call) {
        invoke("confirmAppLock", call);
    }
}
