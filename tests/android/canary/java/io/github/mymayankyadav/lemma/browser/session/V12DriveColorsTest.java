package io.github.mymayankyadav.lemma.browser.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import org.junit.Test;
import org.lemma.browser.approvals.LemmaColors;
import org.lemma.browser.approvals.LemmaTokens;

/** A34 · the Drive seat takes the v12 tokens (frames native-drive-*) when the v12 look is on, not the warm palettes. */
public final class V12DriveColorsTest {
    @Test public void lookOffKeepsTheWarmPalettes() {
        assertEquals(LemmaTokens.INSTANCE.getWarmPaper(), V12DriveColors.forLook(false, false));
        assertEquals(LemmaTokens.INSTANCE.getWarmGraphite(), V12DriveColors.forLook(false, true));
    }

    @Test public void lookOnUsesTheV12DayTokens() {
        LemmaColors day = V12DriveColors.forLook(true, false);
        assertNotEquals(LemmaTokens.INSTANCE.getWarmPaper(), day);
        assertEquals(0xFFFAF9F5L, day.getSurfacePage());
        assertEquals(0xFFFFFFFFL, day.getSurfaceRaised());
        assertEquals(0xFFF0EEE6L, day.getSurfaceSunken());
        assertEquals(0xFF141413L, day.getTextPrimary());
        assertEquals(0xFFA8476DL, day.getActionBg());
        assertEquals(0xFFFFFFFFL, day.getTextOnAction());
        assertEquals(0xFFB83A2EL, day.getStatusDanger());
    }

    @Test public void lookOnUsesTheV12NightTokens() {
        LemmaColors night = V12DriveColors.forLook(true, true);
        assertNotEquals(LemmaTokens.INSTANCE.getWarmGraphite(), night);
        assertEquals(0xFF262624L, night.getSurfacePage());
        assertEquals(0xFF30302EL, night.getSurfaceRaised());
        assertEquals(0xFFFAF9F5L, night.getTextPrimary());
        assertEquals(0xFFD885A2L, night.getActionBg());
        assertEquals(0xFF141413L, night.getTextOnAction());
        assertEquals(0xFFF28570L, night.getStatusDanger());
    }
}
