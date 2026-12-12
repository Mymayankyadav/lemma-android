package io.github.mymayankyadav.lemma;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import org.junit.Test;

/** A28 · the native screens follow the app's look, and only the app's own page can change it. */
public class V12LookTest {
    @Test public void readsTheAppsBetaSwitchAndIgnoresUnknownAnswers() {
        assertEquals(Boolean.TRUE, V12Look.fromScriptResult("\"1\""));
        assertEquals(Boolean.FALSE, V12Look.fromScriptResult("\"0\""));
        // A blank page before the app loads, a storage error or no answer keeps the last stored choice.
        assertNull(V12Look.fromScriptResult("\"?\""));
        assertNull(V12Look.fromScriptResult("null"));
        assertNull(V12Look.fromScriptResult(""));
        assertNull(V12Look.fromScriptResult(null));
    }

    @Test public void theScriptReadsCoresKeyOnTheAppOriginOnly() {
        assertEquals("lemma.v7.beta-testing", V12Look.CORE_BETA_KEY);
        assertTrue(V12Look.READ_SCRIPT.contains("localStorage.getItem('lemma.v7.beta-testing')==='1'"));
        assertTrue(V12Look.READ_SCRIPT.startsWith("(function(){if(location.origin!=='https://localhost')return '?';"));
    }

    @Test public void theKitKeyIsTheBrowserChromeSetting() {
        // B42: BrowserChromePreferences.FILE_NAME and KEY_V12_LOOK in lemma-browser.
        assertEquals("lemma.browser.chrome", V12Look.KIT_PREFERENCES);
        assertEquals("v12_look", V12Look.KIT_KEY);
    }

    @Test public void eachNativeSettingsScreenHasItsFrameTitleAndParent() throws IOException {
        Map<String, String> expected = Map.of(
            "io.github.mymayankyadav.lemma.lifedata.CanaryPhoneDataActivity", "Phone data | Settings",
            "io.github.mymayankyadav.lemma.health.HealthSettingsActivity", "Health Connect | Settings · Phone data",
            "io.github.mymayankyadav.lemma.health.HealthPrivacyActivity", "Health Connect privacy | Settings · Phone data",
            "io.github.mymayankyadav.lemma.mail.ImscMailActivity", "IMSc mail | Settings · Phone data",
            "io.github.mymayankyadav.lemma.usage.ScreenTimeSettingsActivity", "Screen time | Settings · Phone data");
        assertEquals(expected.keySet(), V12NativeBars.SCREENS.keySet());
        for (Map.Entry<String, String> entry : expected.entrySet()) {
            V12NativeBars.Screen screen = V12NativeBars.SCREENS.get(entry.getKey());
            assertEquals(entry.getValue(), screen.title + " | " + screen.parent);
            assertTrue("No source for " + entry.getKey(), sourceExists(entry.getKey()));
        }
    }

    @Test public void theBackIconIsTheV12Glyph() throws IOException {
        String icon = new String(Files.readAllBytes(new File("src/main/res/drawable/v12_native_back.xml").toPath()), StandardCharsets.UTF_8);
        assertTrue(icon.contains("android:pathData=\"M15 5l-7 7 7 7\""));
        assertTrue(icon.contains("android:strokeWidth=\"2\"") && icon.contains("android:strokeLineCap=\"round\""));
        assertTrue(icon.contains("android:width=\"22dp\""));
    }

    /** The class is a real screen in this repository (the modules are compiled into the Canary app). */
    private static boolean sourceExists(String className) throws IOException {
        String path = className.replace('.', '/') + ".java";
        File root = new File("../..").getCanonicalFile();
        for (String sources : new String[] {"android/app/src/main/java", "android/app/src/canary/java", "health/src/main/java",
            "usage/src/main/java", "mail/src/main/java"}) {
            if (new File(new File(root, sources), path).isFile()) return true;
        }
        return false;
    }
}
