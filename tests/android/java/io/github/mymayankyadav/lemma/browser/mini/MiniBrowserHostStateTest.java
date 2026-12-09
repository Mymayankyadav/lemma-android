package io.github.mymayankyadav.lemma.browser.mini;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public final class MiniBrowserHostStateTest {
    private static final MiniBrowserHostState.Page PAGE = new MiniBrowserHostState.Page(
            "tab-1", "Lesson", "https://example.test/lesson", "https://localhost/lemma/p/w/tutor", 8);

    @Test
    public void tutorActionFollowsTheCoreHashRoutes() {
        String workspace = "https://localhost/lemma/";
        assertTrue(MiniBrowserLayer.hasTutorRoute(workspace + "#/p/example/tutor"));
        assertTrue(MiniBrowserLayer.hasTutorRoute(workspace + "?startup=1#/p/math%20lab/cp/first/tutor/?from=mini"));
        assertFalse(MiniBrowserLayer.hasTutorRoute(workspace + "p/example/tutor#/p/example"));
        assertFalse(MiniBrowserLayer.hasTutorRoute(workspace + "#/p/example/tutor-notes"));
        assertFalse(MiniBrowserLayer.hasTutorRoute(workspace + "#/p/example/cp/first/tutor/other"));
        assertFalse(MiniBrowserLayer.hasTutorRoute(workspace));
        assertFalse(MiniBrowserLayer.hasTutorRoute(null));
    }

    @Test
    public void contextRequiresAOneUseGrantForTheCurrentPage() {
        var state = new MiniBrowserHostState();
        state.setResumed(true);
        assertNull(state.consume(PAGE, 1100));
        assertFalse(state.authorize(PAGE, "first paragraph", 1200));
        state.setWorkspaceSheet(false);
        assertNull(state.consume(PAGE, 1300));
        assertTrue(state.authorize(PAGE, "first paragraph", 1400));
        assertEquals(new MiniBrowserHostState.Context(PAGE, "first paragraph"), state.consume(PAGE, 1500));
        assertNull(state.consume(PAGE, 1600));
    }

    @Test
    public void contextNeverCarriesAcrossNavigationExpiryOrOwnerLoss() {
        var state = new MiniBrowserHostState();
        state.setResumed(true);
        state.setWorkspaceSheet(false);
        var otherTab = new MiniBrowserHostState.Page("tab-2", PAGE.title(), PAGE.url(), PAGE.workspace(), 8);
        var redirect = new MiniBrowserHostState.Page(PAGE.tabId(), PAGE.title(), "https://example.test/redirect",
                PAGE.workspace(), 8);
        var reloadedWorkspace = new MiniBrowserHostState.Page(PAGE.tabId(), PAGE.title(), PAGE.url(), PAGE.workspace(), 9);
        assertTrue(state.authorize(PAGE, null, 1000));
        state.pageChanged(otherTab);
        assertNull(state.consume(PAGE, 1001));
        assertTrue(state.authorize(PAGE, null, 2000));
        assertNull(state.consume(redirect, 2001));
        assertNull(state.consume(PAGE, 2002));
        assertTrue(state.authorize(PAGE, null, 3000));
        assertNull(state.consume(reloadedWorkspace, 3001));
        assertTrue(state.authorize(PAGE, null, 4000));
        state.clearConsent();
        assertNull(state.consume(PAGE, 4001));
        assertTrue(state.authorize(PAGE, null, 5000));
        assertNull(state.consume(PAGE, 20_000));
    }

    @Test
    public void independentSheetsCoverTheWindowAndClearContext() {
        var state = new MiniBrowserHostState();
        state.setResumed(true);
        assertTrue(state.isObscured());
        state.setWorkspaceSheet(false);
        assertTrue(state.authorize(PAGE, null, 1000));
        state.setNativeSheet(true);
        state.setWorkspaceSheet(true);
        state.setNativeSheet(false);
        assertTrue(state.isObscured());
        state.setWorkspaceSheet(false);
        assertFalse(state.isObscured());
        assertNull(state.consume(PAGE, 1001));
    }

    @Test
    public void pictureInPictureShowsOnlyMediaAndCannotSendContext() {
        var state = new MiniBrowserHostState();
        state.setResumed(true);
        state.setWorkspaceSheet(false);
        assertTrue(state.authorize(PAGE, null, 1000));
        state.setPictureInPicture(true);
        state.setWorkspaceSheet(true);
        assertFalse(state.isObscured());
        assertNull(state.consume(PAGE, 1001));
        assertFalse(state.authorize(PAGE, null, 1002));
        state.setNativeSheet(true);
        assertTrue(state.isObscured());
        state.setNativeSheet(false);
        state.setPictureInPicture(false);
        assertTrue(state.isObscured());
    }

    @Test
    public void restorationKeepsOnlyOrderedMembershipAndTheSelectedTabId() {
        var saved = MiniBrowserHostState.Membership.of(
                List.of("tab-2", "tab-1", "tab-2", "tab-new\nother", "tab-3", "tab-4", "tab-5", "tab-6"), "tab-1");
        assertEquals(List.of("tab-2", "tab-1", "tab-3", "tab-4", "tab-5"), saved.tabs());
        assertEquals("tab-1", saved.selected());
        assertEquals(saved, MiniBrowserHostState.Membership.read(saved.encode()));
        assertEquals("tab-5", MiniBrowserHostState.Membership.of(saved.tabs(), "closed").selected());
        assertNull(MiniBrowserHostState.Membership.read("").selected());
        assertNull(MiniBrowserHostState.Membership.read("stale-format").selected());
    }

    @Test
    public void floatingLeavesTheTrueWebViewSizeAndReservesCaptureAndInsets() {
        var browser = MiniBrowserHostLayout.browser(400, 800, 8, 24, 12, 28, 56, false);
        assertEquals(new MiniBrowserHostLayout.Frame(8, 24, 388, 716), browser);
        assertEquals(new MiniBrowserHostLayout.Frame(0, 0, 400, 800),
                MiniBrowserHostLayout.workspace(400, 800, browser, MiniBrowserHostLayout.Dock.NONE, 1, 1, false));
    }

    @Test
    public void dockAndKeyboardCollapseUseTheKitAllocationOnTheActualFrame() {
        var browser = MiniBrowserHostLayout.browser(400, 800, 8, 24, 12, 28, 0, false);
        assertEquals(new MiniBrowserHostLayout.Frame(0, 0, 400, 398),
                MiniBrowserHostLayout.workspace(400, 800, browser, MiniBrowserHostLayout.Dock.BOTTOM, 380, 374, false));
        var keyboard = MiniBrowserHostLayout.browser(400, 800, 8, 24, 12, 300, 0, false);
        int aboveCollapsedStrip = keyboard.height() - 48;
        assertEquals(new MiniBrowserHostLayout.Frame(0, 0, 400, 452), MiniBrowserHostLayout.workspace(
                400, 800, keyboard, MiniBrowserHostLayout.Dock.BOTTOM, 380, aboveCollapsedStrip, false));

        var wide = MiniBrowserHostLayout.browser(1000, 800, 12, 24, 8, 28, 0, false);
        assertEquals(new MiniBrowserHostLayout.Frame(0, 0, 600, 800),
                MiniBrowserHostLayout.workspace(1000, 800, wide, MiniBrowserHostLayout.Dock.SIDE, 588, 748, false));
    }

    @Test
    public void phoneDockKeepsOptionsAboveTheRightAlignedCaptureControl() {
        // Core S1 puts a 48px Capture target 17px from the right and 21px plus the safe inset from the bottom.
        var capture = new MiniBrowserHostLayout.Frame(335, 265, 383, 313);
        var preferred = new MiniBrowserHostLayout.Frame(352, 298, 400, 346);
        assertTrue(preferred.intersects(capture));

        var placement = MiniBrowserHostLayout.optionsFrame(preferred, capture, 400, 700,
                MiniBrowserHostLayout.Dock.BOTTOM, 4);
        assertEquals(new MiniBrowserHostLayout.Frame(352, 213, 400, 261), placement);
        assertFalse(placement.intersects(capture));
        assertEquals(48, placement.width());
        assertEquals(48, placement.height());
    }

    @Test
    public void shortPhoneWorkspacePlacesOptionsBesideCaptureWhenTheRowAboveDoesNotFit() {
        var capture = new MiniBrowserHostLayout.Frame(255, 10, 303, 58);
        var preferred = new MiniBrowserHostLayout.Frame(272, 20, 320, 68);
        assertEquals(new MiniBrowserHostLayout.Frame(203, 20, 251, 68),
                MiniBrowserHostLayout.optionsFrame(preferred, capture, 320, 300, MiniBrowserHostLayout.Dock.BOTTOM, 4));
        assertEquals(preferred,
                MiniBrowserHostLayout.optionsFrame(preferred, null, 320, 300, MiniBrowserHostLayout.Dock.BOTTOM, 4));
    }

    @Test
    public void shortFloatingLargeWindowKeepsOptionsInBoundsAndClearOfCapture() {
        // The Large kit card has 16px margins and is 268px high in a 300px usable window.
        var card = new MiniBrowserHostLayout.Frame(16, 16, 524, 284);
        var capture = new MiniBrowserHostLayout.Frame(475, 176, 523, 224);
        var placement = MiniBrowserHostLayout.floatingOptions(card, capture, 540, 300, 48, 4);
        assertEquals(new MiniBrowserHostLayout.Frame(16, 184, 64, 232), placement);
        assertTrue(placement.fits(540, 300));
        assertFalse(placement.intersects(capture));
    }

    @Test
    public void pictureInPictureRemovesTheWorkspaceAndInsetClampNeverUsesNegativeSizes() {
        var browser = MiniBrowserHostLayout.browser(320, 160, 8, 24, 8, 24, 56, true);
        assertEquals(new MiniBrowserHostLayout.Frame(0, 0, 320, 160), browser);
        assertEquals(new MiniBrowserHostLayout.Frame(0, 0, 0, 0),
                MiniBrowserHostLayout.workspace(320, 160, browser, MiniBrowserHostLayout.Dock.BOTTOM, 320, 160, true));
        var tiny = MiniBrowserHostLayout.browser(10, 30, 26, 80, 26, 90, 56, false);
        assertEquals(0, tiny.width());
        assertEquals(0, tiny.height());
    }

    @Test
    public void kitTransitionsProjectToTheBridgeAndActualWorkspaceLayout() {
        var state = new MiniBrowserHostState();
        state.setResumed(true);
        state.setWorkspaceSheet(false);

        var floating = snapshot(MiniBrowserHostState.requestedMode("float", false), false);
        var docked = snapshot(MiniBrowserHostState.requestedMode("dock", false), false);
        var dockedSide = snapshot(MiniBrowserHostState.requestedMode("dock", true), false);
        var sideWithKeyboard = snapshot(MiniBrowserHostState.requestedMode("dock", true), true);
        var full = snapshot(MiniBrowserHostState.requestedMode("full", true), false);
        var bubble = snapshot(MiniBrowserHostState.requestedMode("bubble", true), false);

        assertEquals("float", MiniBrowserHostState.wireMode(floating.mode()));
        assertEquals("dock", MiniBrowserHostState.wireMode(docked.mode()));
        assertEquals("dock", MiniBrowserHostState.wireMode(dockedSide.mode()));
        assertEquals("full", MiniBrowserHostState.wireMode(full.mode()));
        assertEquals("bubble", MiniBrowserHostState.wireMode(bubble.mode()));
        assertEquals("none", css(floating, state));
        assertEquals("dock-bottom", css(docked, state));
        assertEquals("dock-side", css(dockedSide, state));
        assertEquals("dock-bottom", css(sideWithKeyboard, state));
        assertEquals("none", css(full, state));

        assertTrue(state.authorize(PAGE, null, 1000));
        state.setResumed(false);
        assertEquals("none", css(docked, state));
        state.setResumed(true);
        assertNull(state.consume(PAGE, 1001));
        assertEquals("none", css(bubble, state));

        assertTrue(state.authorize(PAGE, null, 1002));
        state.setLocked(true);
        assertEquals("none", css(docked, state));
        state.setLocked(false);
        assertNull(state.consume(PAGE, 1003));
        assertEquals("none", css(bubble, state));
    }

    private static MiniBrowserKit.Snapshot snapshot(MiniBrowserKit.Mode mode, boolean collapsed) {
        var bounds = new MiniBrowserKit.Frame(0, 0, 200, 200);
        return new MiniBrowserKit.Snapshot(mode, false, PAGE.tabId(), PAGE.title(), PAGE.url(), false, false,
                List.of(PAGE.tabId()), new MiniBrowserKit.Layout(mode == MiniBrowserKit.Mode.FULL ? null : bounds,
                bounds, collapsed, false));
    }

    private static String css(MiniBrowserKit.Snapshot snapshot, MiniBrowserHostState state) {
        return MiniBrowserHostLayout.dockFor(snapshot, state.canUseOwnerActions()).cssValue;
    }
}
