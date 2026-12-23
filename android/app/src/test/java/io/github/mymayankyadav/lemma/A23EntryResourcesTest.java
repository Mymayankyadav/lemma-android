package io.github.mymayankyadav.lemma;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import javax.xml.parsers.DocumentBuilderFactory;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class A23EntryResourcesTest {
    private static final String ANDROID = "http://schemas.android.com/apk/res/android";
    private static final String MAIN = "android/app/src/main/";
    private static final String CANARY = "android/app/src/canary/";
    private static final String BROWSER = "app/browser/src/";
    private static final String SHORTCUTS = "res/xml/shortcuts.xml";
    private static final String MANIFEST = "AndroidManifest.xml";
    private static final String BROWSER_ENABLED = "@bool/lemma_browser_enabled";
    private static final Set<String> ORIGINAL_APP_PERMISSIONS = Set.of(
        "android.permission.INTERNET", "android.permission.POST_NOTIFICATIONS",
        "android.permission.POST_PROMOTED_NOTIFICATIONS", "android.permission.SCHEDULE_EXACT_ALARM",
        "android.permission.RECEIVE_BOOT_COMPLETED", "android.permission.VIBRATE",
        "android.permission.ACCESS_NOTIFICATION_POLICY", "android.permission.READ_CALENDAR",
        "android.permission.WRITE_CALENDAR", "android.permission.RECEIVE_SMS", "android.permission.READ_SMS",
        "android.permission.USE_BIOMETRIC");

    private final Path checkout = Path.of(System.getProperty("lemma.checkout"));

    @Test public void manifestPermissionListIsUnchanged() throws Exception {
        assertEquals(ORIGINAL_APP_PERMISSIONS, permissions(xml(MAIN + MANIFEST)));
        // A46 (Owner, 21 Dec 2026): one foreground reading, precise or approximate as the owner grants.
        assertEquals(Set.of("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION"),
            permissions(xml(CANARY + MANIFEST)));
        assertEquals(Set.of("android.permission.USE_BIOMETRIC"), permissions(xml(BROWSER + "main/" + MANIFEST)));
        assertTrue(permissions(xml(BROWSER + "canary/" + MANIFEST)).isEmpty());
    }

    @Test public void canaryInstallsSeparateAskTargetWithOnlyContractActionAndTypes() throws Exception {
        String activity = ".AskClaudeShareActivity";
        JSONObject share = contract().getJSONObject("share");
        assertNull(named(xml(MAIN + MANIFEST), "activity", "name", activity));
        Element target = named(xml(CANARY + MANIFEST), "activity", "name", activity);
        assertEquals(BROWSER_ENABLED, android(target, "enabled"));
        assertEquals("true", android(target, "exported"));
        assertEquals(1, target.getElementsByTagName("intent-filter").getLength());
        Element filter = (Element) target.getElementsByTagName("intent-filter").item(0);
        assertEquals(share.getString("action"), AskShareIntent.ACTION);
        assertEquals(Set.of(share.getString("action")), attributes(filter.getElementsByTagName("action"), "name"));
        assertEquals(Set.of("android.intent.category.DEFAULT"), attributes(filter.getElementsByTagName("category"), "name"));
        JSONArray mimeTypes = share.getJSONArray("mimeTypes");
        assertEquals(Set.of(mimeTypes.getString(0), mimeTypes.getString(1)),
            attributes(filter.getElementsByTagName("data"), "mimeType"));
        assertEquals(share.getString("label"), canaryString(android(filter, "label")));
    }

    @Test public void canaryStaticShortcutUsesTheLauncherAndContractAction() throws Exception {
        JSONObject shortcut = contract().getJSONObject("shortcut");
        String id = shortcut.getString("id");
        assertNull(named(xml(MAIN + SHORTCUTS), "shortcut", "shortcutId", id));
        Element entry = named(xml(CANARY + SHORTCUTS), "shortcut", "shortcutId", id);
        // lemma-android #57: the shortcut service reads these with the system's resources, so they are literals.
        // The search shortcut still follows the Canary's browser flag (LauncherShortcutLiteralsTest).
        assertEquals("true", android(entry, "enabled"));
        assertEquals(browserFlag(CANARY), android(entry, "enabled"));
        assertEquals(shortcut.getString("label"), canaryString(android(entry, "shortcutShortLabel")));
        assertEquals(1, entry.getElementsByTagName("intent").getLength());
        Element intent = (Element) entry.getElementsByTagName("intent").item(0);
        assertEquals(shortcut.getString("action"), android(intent, "action"));
        assertEquals("io.github.mymayankyadav.lemma.canary", android(intent, "targetPackage"));
        assertEquals("io.github.mymayankyadav.lemma.LemmaEntrance", android(intent, "targetClass"));
        assertEquals("", android(intent, "data"));

        Element launcher = named(xml(MAIN + MANIFEST), "activity", "name", ".MainActivity");
        NodeList meta = launcher.getElementsByTagName("meta-data");
        assertEquals(Set.of("android.app.shortcuts"), attributes(meta, "name"));
        assertEquals(Set.of("@xml/shortcuts"), attributes(meta, "resource"));
        assertEquals("false", browserFlag(BROWSER + "main/"));
        assertEquals("true", browserFlag(CANARY));
    }

    @Test public void encodedRoutesMatchThePublishedCoreContract() throws Exception {
        JSONObject shortcut = contract().getJSONObject("shortcut");
        assertEquals(shortcut.getString("action"), LemmaSearchShortcut.ACTION);
        assertEquals(shortcut.getString("queryExtra"), LemmaSearchShortcut.QUERY);
        JSONArray cases = shortcut.getJSONArray("coreRoutes");
        for (int i = 0; i < cases.length(); i++) {
            JSONObject route = cases.getJSONObject(i);
            assertEquals(route.getString("route"), LemmaSearchShortcut.route(route.getString("query")));
        }
        assertEquals("/?lemmaBar=", LemmaSearchShortcut.route(null));
        assertEquals("/?lemmaBar=%F0%9F%98%80%2F%3F%23%25", LemmaSearchShortcut.route("😀/?#%"));
        assertEquals("/?lemmaBar=", LemmaSearchShortcut.route("x".repeat(513)));
    }

    @Test public void searchShortcutReservesCapacityBeforePublishingDynamicShortcuts() throws Exception {
        int community = xml(MAIN + SHORTCUTS).getElementsByTagName("shortcut").getLength();
        int canary = xml(CANARY + SHORTCUTS).getElementsByTagName("shortcut").getLength();
        assertEquals(3, community);
        assertEquals(4, canary);
        // With the ordinary five-shortcut launcher quota, two dynamic entries still fit in Community.
        // Canary must publish one: publishing two alongside Search would reject the entire update.
        assertEquals(2, Shortcuts.dynamicLimit(5, community));
        assertEquals(1, Shortcuts.dynamicLimit(5, canary));
        assertEquals(0, Shortcuts.dynamicLimit(canary, canary));
        assertEquals(2, Shortcuts.dynamicLimit(8, canary));
    }

    private JSONObject contract() throws Exception {
        byte[] fixture = Files.readAllBytes(checkout.resolve("bridge/contract/a23-search.json"));
        return new JSONObject(new String(fixture, StandardCharsets.UTF_8));
    }

    private Document xml(String relativePath) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return factory.newDocumentBuilder().parse(checkout.resolve(relativePath).toFile());
    }

    private static Set<String> permissions(Document manifest) {
        Set<String> permissions = new HashSet<>();
        for (String tag : new String[] {"uses-permission", "uses-permission-sdk-23", "uses-permission-sdk-m"}) {
            permissions.addAll(attributes(manifest.getElementsByTagName(tag), "name"));
        }
        return permissions;
    }

    private static Set<String> attributes(NodeList nodes, String attribute) {
        Set<String> values = new HashSet<>();
        for (int i = 0; i < nodes.getLength(); i++) values.add(android((Element) nodes.item(i), attribute));
        return values;
    }

    private static Element named(Document document, String tag, String attribute, String name) {
        NodeList nodes = document.getElementsByTagName(tag);
        for (int i = 0; i < nodes.getLength(); i++) {
            Element node = (Element) nodes.item(i);
            if (name.equals(android(node, attribute))) return node;
        }
        return null;
    }

    private static String android(Element element, String attribute) {
        return element.getAttributeNS(ANDROID, attribute);
    }

    private String canaryString(String reference) throws Exception {
        assertTrue(reference.startsWith("@string/"));
        String name = reference.substring("@string/".length());
        NodeList strings = xml(CANARY + "res/values/strings.xml").getElementsByTagName("string");
        for (int i = 0; i < strings.getLength(); i++) {
            Element string = (Element) strings.item(i);
            if (name.equals(string.getAttribute("name"))) return string.getTextContent();
        }
        throw new AssertionError("Missing " + reference);
    }

    private String browserFlag(String source) throws Exception {
        Document resources = xml(source + "res/values/browser.xml");
        Element flag = (Element) resources.getElementsByTagName("bool").item(0);
        assertEquals("lemma_browser_enabled", flag.getAttribute("name"));
        return flag.getTextContent();
    }
}
