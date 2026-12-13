package io.github.mymayankyadav.lemma.browser.mini;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

/**
 * lemma-android #58 (AB58): Today and a relaunch showed one blank colour while the UI dump still had the page. The
 * native layer over the workspace was shown whenever no sheet covered it, so a kit panel drew over the page even
 * with no mini browser on screen. It is now shown only while the kit shows its window or bubble, or in
 * picture-in-picture.
 */
public final class MiniNativeLayerTest {
    private static final MiniBrowserKit.Frame WORKSPACE = new MiniBrowserKit.Frame(0, 0, 392, 760);
    private static final MiniBrowserKit.Frame BUBBLE = new MiniBrowserKit.Frame(320, 600, 56, 56);
    private static final MiniBrowserKit.Frame CARD = new MiniBrowserKit.Frame(16, 120, 360, 420);

    @Test
    public void coldStartWithoutATabDrawsNothing() {
        assertFalse(MiniBrowserHostLayout.showsNativeLayer(null, false, false));
        assertFalse(MiniBrowserHostLayout.showsNativeLayer(snapshot(MiniBrowserKit.Mode.BUBBLE, true, null, null), false, false));
        assertFalse(MiniBrowserHostLayout.showsNativeLayer(
                snapshot(MiniBrowserKit.Mode.BUBBLE, true, null, layout(null)), false, false));
    }

    @Test
    public void aTabTheKitDoesNotShowDrawsNothing() {
        // A restored tab before the app is visible, a paused app, a locked phone and the full browser: no frame.
        for (MiniBrowserKit.Mode mode : MiniBrowserKit.Mode.values()) {
            assertFalse(mode.name(), MiniBrowserHostLayout.showsNativeLayer(
                    snapshot(mode, false, "tab-1", layout(null)), false, false));
            assertFalse(mode.name(), MiniBrowserHostLayout.showsNativeLayer(
                    snapshot(mode, false, "tab-1", null), false, false));
        }
    }

    @Test
    public void theBubbleAndEveryWindowStillDraw() {
        assertTrue(MiniBrowserHostLayout.showsNativeLayer(
                snapshot(MiniBrowserKit.Mode.BUBBLE, false, "tab-1", layout(BUBBLE)), false, false));
        for (MiniBrowserKit.Mode mode : new MiniBrowserKit.Mode[] {
                MiniBrowserKit.Mode.FLOAT, MiniBrowserKit.Mode.DOCK_BOTTOM, MiniBrowserKit.Mode.DOCK_SIDE}) {
            assertTrue(mode.name(), MiniBrowserHostLayout.showsNativeLayer(
                    snapshot(mode, false, "tab-1", layout(CARD)), false, false));
        }
    }

    @Test
    public void aCoveringSheetHidesTheLayerAndPictureInPictureKeepsThePage() {
        assertFalse(MiniBrowserHostLayout.showsNativeLayer(
                snapshot(MiniBrowserKit.Mode.FLOAT, false, "tab-1", layout(CARD)), true, false));
        assertFalse(MiniBrowserHostLayout.showsNativeLayer(
                snapshot(MiniBrowserKit.Mode.BUBBLE, false, "tab-1", layout(BUBBLE)), true, true));
        // In picture-in-picture the kit draws the page itself and publishes no window frame.
        assertTrue(MiniBrowserHostLayout.showsNativeLayer(
                snapshot(MiniBrowserKit.Mode.FLOAT, false, "tab-1", layout(null)), false, true));
    }

    private static MiniBrowserKit.Layout layout(MiniBrowserKit.Frame browser) {
        return new MiniBrowserKit.Layout(browser, WORKSPACE, false, false);
    }

    private static MiniBrowserKit.Snapshot snapshot(MiniBrowserKit.Mode mode, boolean closed, String tabId,
                                                    MiniBrowserKit.Layout layout) {
        return new MiniBrowserKit.Snapshot(mode, closed, tabId, "", "", false, false,
                tabId == null ? List.of() : List.of(tabId), layout);
    }
}
