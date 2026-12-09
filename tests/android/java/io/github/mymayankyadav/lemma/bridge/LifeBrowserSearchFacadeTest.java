package io.github.mymayankyadav.lemma.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import com.getcapacitor.Bridge;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

public final class LifeBrowserSearchFacadeTest {
    @Test public void executesEveryA23WireFixtureThroughTheInstalledPromiseMethods() throws Exception {
        byte[] fixtureBytes = Files.readAllBytes(Path.of(System.getProperty("lemma.checkout"),
            "bridge", "contract", "a23-search.json"));
        JSONObject contract = new JSONObject(new String(fixtureBytes, StandardCharsets.UTF_8));
        assertEquals(contract.getString("plugin"), LifeBridgeFacade.class.getAnnotation(CapacitorPlugin.class).name());
        assertEquals(contract.getInt("bridgeVersion"), LifeBridgeFacade.LEGACY_BRIDGE_VERSION);
        Set<String> covered = new HashSet<>();
        JSONArray cases = contract.getJSONArray("cases");
        for (int index = 0; index < cases.length(); index++) {
            JSONObject fixture = cases.getJSONObject(index);
            String name = fixture.getString("name");
            String method = fixture.getString("method");
            JSONObject request = fixture.getJSONObject("request");
            JSONObject expected = fixture.getJSONObject("result");
            var facade = new FixtureFacade();
            facade.suggestionsEnabled = fixture.optBoolean("settingEnabled", true);
            assertEquals(name, structured(expected), structured(call(facade, method, request).onlyResult()));
            assertEquals(name + " native operations", expected.getBoolean("ok")
                ? List.of(new Invocation(method, request.optString("q", null), request.optInt("limit"),
                    request.optString("url", null), request.optBoolean("background")))
                : List.of(), facade.invocations);
            covered.add(method);
        }
        Set<String> specified = new HashSet<>();
        for (Iterator<String> methods = contract.getJSONObject("methods").keys(); methods.hasNext();) {
            specified.add(methods.next());
        }
        assertEquals(specified, covered);
    }

    @Test public void refusesAllOperationsWhenTheBrowserIsDisabledOrTheWorkspaceIsUntrusted() throws Exception {
        Map<String, JSONObject> methods = Map.of(
            "browserSearchLocal", new JSONObject().put("q", "garden").put("limit", 5),
            "browserSuggest", new JSONObject().put("q", "garden"),
            "browserSettingsOpen", new JSONObject(),
            "browserOpenTab", new JSONObject().put("url", "https://example.test/garden"));
        for (var entry : methods.entrySet()) {
            String method = entry.getKey();
            var disabled = new FixtureFacade();
            disabled.available = false;
            assertFailure("unsupported", call(disabled, method, entry.getValue()));
            assertTrue(disabled.invocations.isEmpty());

            var untrusted = new FixtureFacade();
            untrusted.trusted = false;
            assertFailure("unsupported", call(untrusted, method, entry.getValue()));
            assertTrue(untrusted.invocations.isEmpty());

            var stale = new FixtureFacade();
            stale.current = false;
            assertFailure("state_changed", call(stale, method, entry.getValue()));
            assertTrue(stale.invocations.isEmpty());
        }
    }

    @Test public void discardsAnAsynchronousSearchReplyFromAnOldWorkspaceSession() throws Exception {
        var facade = new FixtureFacade();
        facade.deferReply = true;
        Reply reply = call(facade, "browserSearchLocal", new JSONObject().put("q", "garden").put("limit", 5));
        assertTrue(reply.results.isEmpty());
        assertNotNull(facade.pending);
        assertTrue(facade.pending.current().getAsBoolean());
        facade.current = false;
        assertFalse(facade.pending.current().getAsBoolean());
        facade.pending.complete();
        facade.pending.complete();
        assertFailure("state_changed", reply);
    }

    @Test public void aNativeDispatchExceptionSettlesTheCallOnce() throws Exception {
        var facade = new FixtureFacade();
        facade.throwDuringDispatch = true;
        assertFailure("unavailable", call(facade, "browserSettingsOpen", new JSONObject()));
        assertEquals(1, facade.invocations.size());
    }

    @Test public void rejectsMalformedArgumentsBeforeConsultingNativeBrowser() throws Exception {
        var facade = new FixtureFacade();
        for (Object limit : List.of(0, 51, 1.5, "5", JSONObject.NULL)) {
            assertFailure("invalid_request", call(facade, "browserSearchLocal",
                new JSONObject().put("q", "garden").put("limit", limit)));
        }
        String tooLong = "x".repeat(513);
        assertFailure("invalid_request", call(facade, "browserSearchLocal",
            new JSONObject().put("q", tooLong).put("limit", 5)));
        assertFailure("invalid_request", call(facade, "browserSuggest", new JSONObject().put("q", tooLong)));
        assertFailure("invalid_request", call(facade, "browserSettingsOpen", new JSONObject().put("section", "browser")));
        assertFailure("invalid_request", call(facade, "browserOpenTab", new JSONObject().put("background", false)));
        assertFailure("invalid_request", call(facade, "browserOpenTab", new JSONObject().put("url", "javascript:alert(0)")));
        assertTrue(facade.invocations.isEmpty());
    }

    private static Reply call(LifeBridgeFacade facade, String method, JSONObject request) throws Exception {
        var pluginMethod = LifeBridgeFacade.class.getMethod(method, PluginCall.class);
        assertEquals(PluginMethod.RETURN_PROMISE, pluginMethod.getAnnotation(PluginMethod.class).returnType());
        var reply = new Reply(method, request);
        pluginMethod.invoke(facade, reply);
        return reply;
    }

    private static void assertFailure(String reason, Reply reply) throws Exception {
        assertEquals(Map.of("ok", false, "error", reason), structured(reply.onlyResult()));
    }

    private static Object structured(Object value) throws JSONException {
        if (value instanceof JSONObject object) {
            Map<String, Object> entries = new HashMap<>();
            for (Iterator<String> keys = object.keys(); keys.hasNext();) {
                String key = keys.next();
                entries.put(key, structured(object.get(key)));
            }
            return entries;
        }
        if (value instanceof JSONArray array) {
            List<Object> entries = new ArrayList<>();
            for (int index = 0; index < array.length(); index++) entries.add(structured(array.get(index)));
            return entries;
        }
        return value;
    }

    private record Invocation(String method, String query, int limit, String url, boolean background) {}

    private record PendingReply(BooleanSupplier current, Consumer<JSONObject> reply, JSONObject value) {
        void complete() { reply.accept(value); }
    }

    private static final class FixtureFacade extends LifeBridgeFacade {
        final List<Invocation> invocations = new ArrayList<>();
        boolean suggestionsEnabled = true;
        boolean available = true;
        boolean trusted = true;
        boolean current = true;
        boolean deferReply;
        boolean throwDuringDispatch;
        PendingReply pending;

        @Override void withWorkspace(Bridge bridge, BiConsumer<Activity, BooleanSupplier> operation,
                Consumer<String> refuse) {
            if (trusted) operation.accept(null, () -> current);
            else refuse.accept("unsupported");
        }

        @Override boolean browserSearchAvailable(Activity activity, String method) { return available; }

        @Override void searchBrowserLocal(Activity activity, String query, int limit, BooleanSupplier current,
                Consumer<JSONObject> reply) {
            invocations.add(new Invocation("browserSearchLocal", query, limit, null, false));
            List<Map<String, String>> data = List.of(
                Map.of("kind", "tab", "url", "https://example.test/garden", "title", "Garden"),
                Map.of("kind", "bookmark", "url", "https://example.test/garden/bookmarked", "title", "Garden books"),
                Map.of("kind", "history", "url", "https://example.test/garden/visited", "title", "Garden visits"));
            var rows = new JSONArray(query.isBlank() ? List.of() : data.subList(0, Math.min(limit, data.size())));
            finish(current, reply, new JSObject().put("ok", true).put("results", rows));
        }

        @Override void suggestBrowser(Activity activity, String query, BooleanSupplier current,
                Consumer<JSONObject> reply) {
            invocations.add(new Invocation("browserSuggest", query, 0, null, false));
            var suggestions = new JSONArray(suggestionsEnabled && "garden".equals(query)
                ? List.of("garden design", "garden plants") : List.of());
            finish(current, reply, new JSObject().put("ok", true).put("suggestions", suggestions));
        }

        @Override void openBrowserSettings(Activity activity, BooleanSupplier current, Consumer<JSONObject> reply) {
            invocations.add(new Invocation("browserSettingsOpen", null, 0, null, false));
            finish(current, reply, new JSObject().put("ok", true));
        }

        @Override void openBrowserTab(Activity activity, String url, boolean background, BooleanSupplier current,
                Consumer<JSONObject> reply) {
            invocations.add(new Invocation("browserOpenTab", null, 0, url, background));
            finish(current, reply, new JSObject().put("ok", true));
        }

        private void finish(BooleanSupplier current, Consumer<JSONObject> reply, JSONObject result) {
            assertTrue(current.getAsBoolean());
            if (throwDuringDispatch) throw new IllegalStateException("Fixture runtime unavailable");
            if (deferReply) pending = new PendingReply(current, reply, result);
            else reply.accept(result);
        }
    }

    private static final class Reply extends PluginCall {
        final List<JSObject> results = new ArrayList<>();

        Reply(String method, JSONObject request) throws JSONException {
            super(null, "LemmaLife", "browser-search-contract", method, JSObject.fromJSONObject(request));
        }

        @Override public void resolve(JSObject result) { results.add(result); }

        JSObject onlyResult() {
            assertEquals(1, results.size());
            return results.get(0);
        }
    }
}
