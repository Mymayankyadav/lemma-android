package io.github.mymayankyadav.lemma.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public final class MiniBrowserContractTest {
    @Test public void nativeRequestsAndRepliesMatchTheSharedFixtures() throws Exception {
        JSONArray cases = fixtures().getJSONArray("cases");
        for (int index = 0; index < cases.length(); index++) {
            JSONObject fixture = cases.getJSONObject(index);
            String name = fixture.getString("name");
            String method = fixture.getString("method");
            JSONObject result = fixture.getJSONObject("result");
            boolean valid = !"invalid_request".equals(result.optString("error"));
            assertEquals(name, valid, MiniBrowserContract.validRequest(method, fixture.getJSONObject("request")));
            assertJsonEquals(name, result, MiniBrowserContract.checkedReply(method, result));
        }
    }

    @Test public void methodsRejectUnknownFieldsAndOnlyOpenAbsoluteWebAddresses() throws Exception {
        JSONObject request = new JSONObject().put("url", "https://example.invalid/").put("mode", "full").put("from", "reader");
        for (String address : List.of("http://example.invalid:8080/?q=lemma#reference", "https://例え.example/参考")) {
            assertTrue(address, MiniBrowserContract.validRequest("browserPeek", request.put("url", address)));
        }
        for (String address : List.of("https:/example.invalid/", "//example.invalid/", "https://example.invalid:0/",
                "https://example.invalid:65536/", "https://example.invalid\\path", "https://example.invalid/%no",
                "https://example.invalid/a b", "about:blank", "content://example.invalid/item")) {
            assertFalse(address, MiniBrowserContract.validRequest("browserPeek", request.put("url", address)));
        }
        assertFalse(MiniBrowserContract.validRequest("browserPeek", new JSONObject()
                .put("url", "https://example.invalid/").put("mode", "dock")));
        assertFalse(MiniBrowserContract.validRequest("browserPeekSet", new JSONObject()
                .put("mode", "dock").put("profile", "private")));
        assertFalse(MiniBrowserContract.validRequest("browserPeekSet", new JSONObject()
                .put("mode", "dock").put("size", JSONObject.NULL)));
    }

    @Test public void consentRefusalsAndMalformedRepliesCannotCarryPageContext() throws Exception {
        String method = "browserPeekContext";
        JSONObject page = new JSONObject().put("title", "Reference").put("url", "https://example.invalid/")
                .put("selection", "Reference excerpt");
        page.put("ok", false).put("error", "consent_required");
        assertJsonEquals("refused context", new JSONObject().put("ok", false).put("error", "consent_required"),
                MiniBrowserContract.checkedReply(method, page));
        page.put("ok", true).remove("error");
        assertNull(MiniBrowserContract.checkedReply(method, page.put("rawPage", "extra")));
        page.remove("rawPage");
        assertNull(MiniBrowserContract.checkedReply(method, page.put("selection", JSONObject.NULL)));
        assertNull(MiniBrowserContract.checkedReply(method, page.put("url", "file:///independent-fixture.html")));
        assertNull(MiniBrowserContract.checkedReply("browserPeek", new JSONObject()
                .put("ok", true).put("shown", true).put("tabId", JSONObject.NULL)));
        assertNull(MiniBrowserContract.checkedReply("browserPeekClose", new JSONObject().put("ok", true).put("title", "extra")));
    }

    @Test public void theNativeStateAndConsentEventsHaveExactWorkspacePayloads() throws Exception {
        JSONObject events = fixtures().getJSONObject("events");
        JSONArray states = events.getJSONObject("browserPeekState").getJSONArray("cases");
        for (int index = 0; index < states.length(); index++) {
            JSONObject fixture = states.getJSONObject(index);
            JSONObject detail = fixture.getJSONObject("detail");
            String layout = fixture.getString("layout");
            String name = fixture.getString("name");
            JSONObject packet = packet(MiniBrowserContract.stateScript(detail, layout));
            assertEquals("browserPeekState", packet.getString("name"));
            assertEquals(layout, packet.getString("layout"));
            assertJsonEquals(name, detail, packet.getJSONObject("detail"));
        }
        JSONObject active = states.getJSONObject(0).getJSONObject("detail");
        assertNull(MiniBrowserContract.stateScript(active, "unknown"));
        active.put("selection", "Reference excerpt");
        assertNull(MiniBrowserContract.stateScript(active, "dock-bottom"));

        JSONArray destinations = events.getJSONObject("browserPeekContextReady").getJSONArray("cases");
        for (int index = 0; index < destinations.length(); index++) {
            JSONObject detail = destinations.getJSONObject(index).getJSONObject("detail");
            JSONObject packet = packet(MiniBrowserContract.contextReadyScript(detail.getString("destination")));
            assertEquals("browserPeekContextReady", packet.getString("name"));
            assertEquals(JSONObject.NULL, packet.get("layout"));
            assertJsonEquals(packet.getString("name"), detail, packet.getJSONObject("detail"));
        }
        assertNull(MiniBrowserContract.contextReadyScript("other"));
    }

    private static JSONObject fixtures() throws Exception {
        Path checkout = Path.of(System.getProperty("lemma.checkout"));
        byte[] data = Files.readAllBytes(checkout.resolve("bridge/contract/fixtures.json"));
        return new JSONObject(new String(data, StandardCharsets.UTF_8)).getJSONObject("miniBrowser");
    }

    private static JSONObject packet(String script) throws Exception {
        assertNotNull(script);
        String marker = "const event = ";
        int index = script.indexOf(marker);
        assertTrue(index >= 0);
        int start = index + marker.length();
        return new JSONObject(script.substring(start, script.indexOf(";\n", start)));
    }

    private static void assertJsonEquals(String name, JSONObject expected, JSONObject result) throws Exception {
        assertNotNull(name, result);
        assertEquals(name + " field count", expected.length(), result.length());
        for (Iterator<String> keys = expected.keys(); keys.hasNext();) {
            String key = keys.next();
            assertEquals(name + " " + key, expected.get(key), result.get(key));
        }
    }
}
