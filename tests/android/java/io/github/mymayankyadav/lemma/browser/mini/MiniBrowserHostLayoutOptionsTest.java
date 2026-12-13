package io.github.mymayankyadav.lemma.browser.mini;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public final class MiniBrowserHostLayoutOptionsTest {
    private static final MiniBrowserKit.Frame CARD = new MiniBrowserKit.Frame(16, 180, 320, 250);

    private static MiniBrowserKit.Snapshot snapshot(MiniBrowserKit.Mode mode, MiniBrowserKit.Frame card,
                                                    boolean collapsed, boolean omnibox) {
        return new MiniBrowserKit.Snapshot(mode, false, "tab-1", "Page", "https://example.test", false, false,
                List.of("tab-1"), new MiniBrowserKit.Layout(card, CARD, collapsed, omnibox));
    }

    @Test public void v12HidesOptionsInEveryMode() {
        for (var mode : MiniBrowserKit.Mode.values()) {
            assertFalse(mode.name(), MiniBrowserHostLayout.showsOptions(snapshot(mode, CARD, false, false),
                    false, false, true));
        }
    }

    @Test public void legacyOptionsKeepExactlyThePreviousVisibilityRule() {
        for (var mode : new MiniBrowserKit.Mode[]{MiniBrowserKit.Mode.FLOAT, MiniBrowserKit.Mode.DOCK_BOTTOM,
                MiniBrowserKit.Mode.DOCK_SIDE}) {
            var normal = snapshot(mode, CARD, false, false);
            assertTrue(mode.name(), MiniBrowserHostLayout.showsOptions(normal, false, false, false));
            assertFalse(MiniBrowserHostLayout.showsOptions(normal, true, false, false));
            assertFalse(MiniBrowserHostLayout.showsOptions(normal, false, true, false));
            assertFalse(MiniBrowserHostLayout.showsOptions(snapshot(mode, null, false, false), false, false, false));
            assertFalse(MiniBrowserHostLayout.showsOptions(snapshot(mode, CARD, true, false), false, false, false));
            assertFalse(MiniBrowserHostLayout.showsOptions(snapshot(mode, CARD, false, true), false, false, false));
        }
        for (var mode : new MiniBrowserKit.Mode[]{MiniBrowserKit.Mode.BUBBLE, MiniBrowserKit.Mode.FULL}) {
            assertFalse(MiniBrowserHostLayout.showsOptions(snapshot(mode, CARD, false, false), false, false, false));
        }
        assertFalse(MiniBrowserHostLayout.showsOptions(null, false, false, false));
    }
}
