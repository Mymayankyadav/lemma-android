package io.github.mymayankyadav.lemma;

import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Test;

/** A34 · a closed tab that Undo brings back is drawn again, not left as a black page until it is reloaded. */
public class RetainedPageActiveTest {
    @Test public void aRestoredRetainedTabGetsItsSessionActiveAgain() throws IOException {
        File source = new File("../../app/browser/kit-host/src/main/kotlin/org/lemma/browser/shell/SharedPersonalTabs.kt");
        String text = new String(Files.readAllBytes(source.toPath()), StandardCharsets.UTF_8);
        int start = text.indexOf("internal fun setRetainedForUndo(retained: Boolean)");
        assertTrue("setRetainedForUndo is gone", start >= 0);
        String body = text.substring(start, text.indexOf("internal fun suspend", start));
        // Retained (closed) parks the session; not retained (Undo, the tab is open again) must activate it.
        assertTrue(body, body.contains("setActive(!retained)"));
    }
}
