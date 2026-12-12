package io.github.mymayankyadav.lemma;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.Test;
import org.w3c.dom.Attr;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.NodeList;

/**
 * lemma-android #57: the Canary's long-press menu showed Phone data but not Browser, and logcat said "No package ID
 * 7f found for resource ID 0x7f050005". Android's shortcut service reads shortcuts.xml with the system's resources, so
 * an app reference cannot resolve there: android:enabled="@bool/lemma_browser_enabled" read as false and dropped
 * Search Lemma and Browser, and android:targetPackage="@string/package_name" read as "@" and a number, which is no
 * package. Only the icon and the labels are resolved later with the app's own resources.
 */
public final class LauncherShortcutLiteralsTest {
    private static final String ANDROID = "http://schemas.android.com/apk/res/android";
    private static final String CANARY = "android/app/src/canary/";
    private static final Set<String> APP_RESOURCES =
        Set.of("icon", "shortcutShortLabel", "shortcutLongLabel", "shortcutDisabledMessage");
    private static final Map<String, String> PACKAGES = Map.of(
        "android/app/src/main/", "io.github.mymayankyadav.lemma",
        CANARY, "io.github.mymayankyadav.lemma.canary");

    private final Path checkout = Path.of(System.getProperty("lemma.checkout"));

    @Test public void theShortcutServiceReadsOnlyLiteralsAndTheFlavorsOwnPackage() throws Exception {
        for (var flavor : PACKAGES.entrySet()) {
            NodeList entries = xml(flavor.getKey() + "res/xml/shortcuts.xml").getElementsByTagName("shortcut");
            assertTrue(flavor.getKey(), entries.getLength() > 0);
            for (int i = 0; i < entries.getLength(); i++) {
                Element entry = (Element) entries.item(i);
                String where = flavor.getKey() + " shortcut " + android(entry, "shortcutId");
                assertLiterals(where, entry, APP_RESOURCES);
                assertTrue(where + " android:enabled", Set.of("true", "false").contains(android(entry, "enabled")));
                NodeList intents = entry.getElementsByTagName("intent");
                assertEquals(where, 1, intents.getLength());
                Element intent = (Element) intents.item(0);
                assertLiterals(where + " intent", intent, Set.of());
                NodeList inside = intent.getElementsByTagName("*");
                for (int j = 0; j < inside.getLength(); j++) {
                    Element child = (Element) inside.item(j);
                    assertLiterals(where + " intent " + child.getTagName(), child, Set.of());
                }
                assertEquals(where, flavor.getValue(), android(intent, "targetPackage"));
            }
        }
    }

    @Test public void searchAndBrowserFollowTheCanaryBrowserFlag() throws Exception {
        Document flags = xml(CANARY + "res/values/browser.xml");
        Element flag = (Element) flags.getElementsByTagName("bool").item(0);
        assertEquals("lemma_browser_enabled", flag.getAttribute("name"));
        Document shortcuts = xml(CANARY + "res/xml/shortcuts.xml");
        for (String id : List.of("search_lemma", "browser")) {
            assertEquals(id, flag.getTextContent().trim(), android(shortcut(shortcuts, id), "enabled"));
        }
        for (String id : List.of("phone_data", "focus")) {
            assertEquals(id, "true", android(shortcut(shortcuts, id), "enabled"));
        }
    }

    private static void assertLiterals(String where, Element element, Set<String> appResources) {
        NamedNodeMap attributes = element.getAttributes();
        for (int i = 0; i < attributes.getLength(); i++) {
            Attr attribute = (Attr) attributes.item(i);
            if ("http://www.w3.org/2000/xmlns/".equals(attribute.getNamespaceURI())) continue;
            if (ANDROID.equals(attribute.getNamespaceURI()) && appResources.contains(attribute.getLocalName())) continue;
            String value = attribute.getValue();
            assertFalse(where + " " + attribute.getName() + "=" + value + " is a resource reference",
                value.startsWith("@") || value.startsWith("?"));
        }
    }

    private static Element shortcut(Document document, String id) {
        NodeList entries = document.getElementsByTagName("shortcut");
        for (int i = 0; i < entries.getLength(); i++) {
            Element entry = (Element) entries.item(i);
            if (id.equals(android(entry, "shortcutId"))) return entry;
        }
        throw new AssertionError("No shortcut " + id);
    }

    private Document xml(String relativePath) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return factory.newDocumentBuilder().parse(checkout.resolve(relativePath).toFile());
    }

    private static String android(Element element, String attribute) {
        return element.getAttributeNS(ANDROID, attribute);
    }
}
