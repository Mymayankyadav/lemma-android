package io.github.mymayankyadav.lemma;

import static org.junit.Assert.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/**
 * VP09: Health, Screen time and IMSc mail are modules that are also built on their own, so each keeps a copy of the v12
 * page builder in its own package. The copies must stay the app's page, so the native screens look the same.
 */
public final class V12NativePageCopiesTest {
    private static final String APP = "android/app/src/main/java/io/github/mymayankyadav/lemma/V12NativePage.java";
    private static final Map<String, String> COPIES = Map.of(
        "health/src/main/java/io/github/mymayankyadav/lemma/health/V12NativePage.java", "io.github.mymayankyadav.lemma.health",
        "usage/src/main/java/io/github/mymayankyadav/lemma/usage/V12NativePage.java", "io.github.mymayankyadav.lemma.usage",
        "mail/src/main/java/io/github/mymayankyadav/lemma/mail/V12NativePage.java", "io.github.mymayankyadav.lemma.mail");

    private final Path checkout = Path.of(System.getProperty("lemma.checkout"));

    @Test public void eachModuleCopyIsTheAppsPageInItsOwnPackage() throws IOException {
        List<String> app = Files.readAllLines(checkout.resolve(APP));
        assertEquals("package io.github.mymayankyadav.lemma;", app.get(0));
        for (var copy : COPIES.entrySet()) {
            List<String> lines = Files.readAllLines(checkout.resolve(copy.getKey()));
            assertEquals(copy.getKey(), "package " + copy.getValue() + ";", lines.get(0));
            assertEquals(copy.getKey(), app.subList(1, app.size()), lines.subList(1, lines.size()));
        }
    }

    @Test public void theCopiesReadTheAppsLookChoice() {
        assertEquals(V12Look.HOST_PREFERENCES, V12NativePage.PREFERENCES);
        assertEquals(V12Look.HOST_KEY, V12NativePage.KEY);
    }

    /** The walk (run 49042652271) found the IMSc login's two fields unnamed in the UI dump: the label was a separate view. */
    @Test public void aFieldIsNamedByItsLabelAndItsHint() throws IOException {
        String source = String.join("\n", Files.readAllLines(checkout.resolve(APP)));
        String field = source.substring(source.indexOf("public EditText field("));
        field = field.substring(0, field.indexOf("return field;"));
        org.junit.Assert.assertTrue(field.contains("name.setLabelFor(field.getId())"));
        org.junit.Assert.assertTrue(field.contains("field.setHint(label)"));
    }
}
