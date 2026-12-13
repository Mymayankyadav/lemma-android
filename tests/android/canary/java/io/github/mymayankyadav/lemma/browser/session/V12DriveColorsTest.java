package io.github.mymayankyadav.lemma.browser.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertNotNull;

import org.junit.Test;

/** A34 · the Drive seat takes the v12 tokens (frames native-drive-*) when the v12 look is on, not the warm palettes. */
public final class V12DriveColorsTest {
    @Test public void lookOffKeepsTheWarmPalettes() {
        assertNull(V12DriveSpec.forLook(false, false));
        assertNull(V12DriveSpec.forLook(false, true));
    }

    @Test public void lookOnUsesTheV12DayTokens() {
        V12DriveSpec day = V12DriveSpec.forLook(true, false);
        assertNotNull(day);
        assertEquals(0xFFFAF9F5L, day.getPage());
        assertEquals(0xFFFFFFFFL, day.getSurface());
        assertEquals(0xFFF0EEE6L, day.getSunken());
        assertEquals(0xFF141413L, day.getText());
        assertEquals(0xFFA8476DL, day.getAccent());
        assertEquals(0xFFFFFFFFL, day.getOnAccent());
        assertEquals(0xFFB83A2EL, day.getDanger());
    }

    @Test public void lookOnUsesTheV12NightTokens() {
        V12DriveSpec night = V12DriveSpec.forLook(true, true);
        assertNotNull(night);
        assertEquals(0xFF262624L, night.getPage());
        assertEquals(0xFF30302EL, night.getSurface());
        assertEquals(0xFFFAF9F5L, night.getText());
        assertEquals(0xFFD885A2L, night.getAccent());
        assertEquals(0xFF141413L, night.getOnAccent());
        assertEquals(0xFFF28570L, night.getDanger());
    }

    /** The seat's tokens are the pane's tokens (V12PaneLook, spec section 1), so the two surfaces cannot drift apart. */
    @Test public void spec_matchesThePaneLook() {
        assertEquals((long) V12PaneLook.DAY.page() & 0xFFFFFFFFL, V12DriveSpec.DAY.getPage());
        assertEquals((long) V12PaneLook.NIGHT.accent() & 0xFFFFFFFFL, V12DriveSpec.NIGHT.getAccent());
        assertEquals((long) V12PaneLook.DAY.border() & 0xFFFFFFFFL, V12DriveSpec.DAY.getBorder());
        assertEquals((long) V12PaneLook.NIGHT.accentInk() & 0xFFFFFFFFL, V12DriveSpec.NIGHT.getAccentInk());
    }
}
