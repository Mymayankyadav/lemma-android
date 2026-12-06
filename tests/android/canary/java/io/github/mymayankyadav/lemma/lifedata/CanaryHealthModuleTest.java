package io.github.mymayankyadav.lemma.lifedata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.mymayankyadav.lemma.health.HealthSettings;
import java.util.List;
import org.json.JSONObject;
import org.junit.Test;

public final class CanaryHealthModuleTest {
    @Test public void reportsOffDeniedAndGrantedPermissionsInTheBridgeShape() throws Exception {
        JSONObject off = CanaryHealthModule.statusResult(new HealthSettings.Status(true, false, List.of(), false, false));
        assertTrue(off.getBoolean("ok"));
        assertTrue(off.getBoolean("available"));
        assertEquals("not-asked", off.getString("permission"));
        assertEquals(0, off.getJSONArray("types").length());
        assertFalse(off.getBoolean("background"));
        assertFalse(off.getBoolean("history"));

        JSONObject partial = CanaryHealthModule.statusResult(
            new HealthSettings.Status(true, true, List.of("steps"), false, false));
        assertEquals("denied", partial.getString("permission"));
        assertEquals("steps", partial.getJSONArray("types").getString(0));

        JSONObject granted = CanaryHealthModule.statusResult(
            new HealthSettings.Status(true, true, List.of("sleep", "steps", "exercise"), false, true));
        assertEquals("granted", granted.getString("permission"));
        assertTrue(granted.getBoolean("history"));
        assertFalse(granted.getBoolean("background"));

        JSONObject unavailable = CanaryHealthModule.statusResult(
            new HealthSettings.Status(false, true, List.of(), false, false));
        assertFalse(unavailable.getBoolean("available"));
        assertEquals("not-needed", unavailable.getString("permission"));
    }

    @Test public void acceptsOnlyHealthRequestFieldsAndSupportedMetrics() throws Exception {
        JSONObject request = new JSONObject("{\"types\":[\"steps\"],\"background\":false,\"history\":true}");
        assertTrue(CanaryHealthModule.validRequest(request));
        assertFalse(CanaryHealthModule.validRequest(request.put("ownerId", "another-account")));
        request.remove("ownerId");
        assertFalse(CanaryHealthModule.validRequest(request.put("history", "true")));
        assertFalse(CanaryHealthModule.validRequest(new JSONObject(
            "{\"types\":[\"heart_rate\"],\"background\":false,\"history\":false}")));
    }
}
