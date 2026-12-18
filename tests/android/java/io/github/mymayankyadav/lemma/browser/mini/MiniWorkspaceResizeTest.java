package io.github.mymayankyadav.lemma.browser.mini;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.Test;
import org.w3c.dom.Element;

/** The adjacent handoff exercises the same live workspace before and after Full opens. */
public final class MiniWorkspaceResizeTest {
    private static final String ANDROID = "http://schemas.android.com/apk/res/android";
    private static final String BROWSER = "io.github.mymayankyadav.lemma.browser.";

    @Test public void fixtureHandlesTheResizeChangesSharedByBothProductionWindows() throws Exception {
        Set<String> shared = handledChanges("android/app/src/main", ".MainActivity");
        shared.retainAll(handledChanges("app/browser/src/main", BROWSER + "BrowserActivity"));
        assertTrue("Both windows must handle resizing", shared.contains("screenSize"));
        assertEquals("An adjacent launch must keep the original Mini workspace and bridge", shared,
                handledChanges("app/browser/src/androidTest", BROWSER + "mini.MiniBrowserHostInstrumentation$FixtureActivity"));
    }

    private static Set<String> handledChanges(String source, String activity) throws Exception {
        Path manifest = Path.of(System.getProperty("lemma.checkout"), source, "AndroidManifest.xml");
        var factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        var activities = factory.newDocumentBuilder().parse(manifest.toFile()).getElementsByTagName("activity");
        for (int i = 0; i < activities.getLength(); i++) {
            Element element = (Element) activities.item(i);
            if (!activity.equals(element.getAttributeNS(ANDROID, "name"))) continue;
            String changes = element.getAttributeNS(ANDROID, "configChanges");
            return changes.isEmpty() ? new HashSet<>() : new HashSet<>(Arrays.asList(changes.split("\\|")));
        }
        throw new AssertionError("Missing activity " + activity + " in " + manifest);
    }
}
