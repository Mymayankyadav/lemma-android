package io.github.mymayankyadav.lemma;

import static org.junit.Assert.*;
import org.junit.Test;

public class LineLookTest {
    @Test public void readsTheTwoChoicesIndependently() {
        assertEquals("line_look", V12Look.LINE_KEY);
        assertNotEquals(V12Look.KIT_KEY, V12Look.LINE_KEY);
        assertTrue(V12Look.READ_SCRIPT.contains("root.hasAttribute('data-line')"));
        for (int beta = 0; beta <= 1; beta++) {
            for (int line = 0; line <= 1; line++) {
                String answer = "\"" + beta + line + "\"";
                assertEquals(new V12Look.Choice(beta == 1, line == 1), V12Look.choice(answer));
                assertEquals(beta == 1, V12Look.fromScriptResult(answer));
            }
        }
    }

    @Test public void rejectsMissingAndPartialSamples() {
        for (String answer : new String[]{null, "null", "\"1\"", "\"?\"", "11", "\"1?\"", "\"111\"", "\"-1\""}) {
            assertNull(V12Look.choice(answer));
        }
    }
}
