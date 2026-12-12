package io.github.mymayankyadav.lemma.browser.mini;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

/** lemma-android #46: Back left the floating mini browser on screen and sent the whole app to the background. */
public final class MiniBackTest {
    private static MiniBrowserKit.Snapshot snapshot(MiniBrowserKit.Mode mode, boolean closed) {
        return new MiniBrowserKit.Snapshot(mode, closed, "tab-1", "", "https://www.goggle.com/", false, false,
                List.of("tab-1"), null);
    }

    @Test
    public void backMinimisesAFloatingOrDockedWindow() {
        assertTrue(MiniBrowserLayer.backMinimises(snapshot(MiniBrowserKit.Mode.FLOAT, false), true, false, false));
        assertTrue(MiniBrowserLayer.backMinimises(snapshot(MiniBrowserKit.Mode.DOCK_BOTTOM, false), true, false, false));
        assertTrue(MiniBrowserLayer.backMinimises(snapshot(MiniBrowserKit.Mode.DOCK_SIDE, false), true, false, false));
    }

    @Test
    public void backIsLeftToTheAppWithoutAWindow() {
        assertFalse(MiniBrowserLayer.backMinimises(null, true, false, false));
        assertFalse(MiniBrowserLayer.backMinimises(snapshot(MiniBrowserKit.Mode.FLOAT, true), true, false, false));
        assertFalse(MiniBrowserLayer.backMinimises(snapshot(MiniBrowserKit.Mode.BUBBLE, false), true, false, false));
        assertFalse(MiniBrowserLayer.backMinimises(snapshot(MiniBrowserKit.Mode.FULL, false), true, false, false));
        assertFalse(MiniBrowserLayer.backMinimises(snapshot(MiniBrowserKit.Mode.FLOAT, false), false, false, false));
        assertFalse(MiniBrowserLayer.backMinimises(snapshot(MiniBrowserKit.Mode.FLOAT, false), true, true, false));
        assertFalse(MiniBrowserLayer.backMinimises(snapshot(MiniBrowserKit.Mode.FLOAT, false), true, false, true));
    }
}
