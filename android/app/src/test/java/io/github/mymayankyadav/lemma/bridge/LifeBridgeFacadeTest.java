package io.github.mymayankyadav.lemma.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import java.util.List;
import org.json.JSONObject;
import org.junit.Test;

public class LifeBridgeFacadeTest {
    @Test public void reportsVersionAndUnavailableCapabilitiesWithEitherFlagState() throws Exception {
        List<String> names = List.of("browser", "browserWatch", "browserDrive", "lookups", "health", "usage", "imap",
            "memorySignals", "approvals", "deviceRevocation", "rulesSigning", "activityIntake", "moneyIntake");
        for (boolean enabled : new boolean[] {false, true}) {
            JSONObject reply = LifeBridgeFacade.capabilities(enabled);
            assertEquals(4, reply.length());
            assertTrue(reply.getBoolean("ok"));
            assertEquals(3, reply.getInt("bridgeVersion"));
            assertEquals(enabled, reply.getBoolean("enabled"));
            JSONObject capabilities = reply.getJSONObject("capabilities");
            assertEquals(names.size(), capabilities.length());
            for (String name : names) {
                JSONObject capability = capabilities.getJSONObject(name);
                assertEquals(2, capability.length());
                assertEquals(Boolean.FALSE, capability.get("available"));
                assertEquals("not-needed", capability.getString("permission"));
            }
        }
    }

    @Test public void mountedFacadeReturnsExactRefusalsWithoutAWorkspaceOrLifeBackend() throws Exception {
        var facade = new LifeBridgeFacade();
        var secure = new Reply("setSecureWindow", new JSObject().put("enabled", true));
        var confirm = new Reply("confirmAppLock", new JSObject());
        var rules = new Reply("rulesGet", new JSObject());
        facade.setSecureWindow(secure);
        facade.confirmAppLock(confirm);
        facade.rulesGet(rules);
        assertEquals(1, secure.body.length());
        assertEquals(Boolean.FALSE, secure.body.get("ok"));
        assertEquals(1, confirm.body.length());
        assertEquals(Boolean.FALSE, confirm.body.get("authenticated"));
        assertEquals(Boolean.FALSE, rules.body.get("ok"));
        assertEquals("unsupported", rules.body.getString("error"));
    }

    private static final class Reply extends PluginCall {
        private JSObject body;

        Reply(String method, JSObject options) {
            super(null, "LemmaLife", "a16", method, options);
        }

        @Override public void resolve(JSObject body) {
            this.body = body;
        }
    }
}
