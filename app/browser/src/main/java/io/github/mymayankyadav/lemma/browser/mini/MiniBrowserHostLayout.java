package io.github.mymayankyadav.lemma.browser.mini;

/** Pixel allocations for the two real child frames inside MainActivity's content view. */
final class MiniBrowserHostLayout {
    record Frame(int left, int top, int right, int bottom) {
        int width() { return right - left; }
        int height() { return bottom - top; }

        Frame at(int x, int y) { return new Frame(x, y, x + width(), y + height()); }

        boolean fits(int width, int height) { return left >= 0 && top >= 0 && right <= width && bottom <= height; }

        boolean intersects(Frame other) {
            return left < other.right && other.left < right && top < other.bottom && other.top < bottom;
        }
    }

    enum Dock {
        NONE("none"), BOTTOM("dock-bottom"), SIDE("dock-side");

        final String cssValue;
        Dock(String cssValue) { this.cssValue = cssValue; }
    }

    private MiniBrowserHostLayout() {}

    /**
     * lemma-android #58: the native layer is shown only while the kit shows something there. The kit publishes a
     * browser frame only while its window or bubble is on screen, and draws the page in picture-in-picture. At any
     * other time (no tab, a tab not shown yet, the full browser) nothing native may draw over the workspace, so a
     * kit panel that the kit has not hidden cannot cover the page.
     */
    static boolean showsNativeLayer(MiniBrowserKit.Snapshot snapshot, boolean covered, boolean pictureInPicture) {
        if (covered) return false;
        if (pictureInPicture) return true;
        return snapshot != null && snapshot.layout() != null && snapshot.layout().browser() != null;
    }

    static boolean showsOptions(MiniBrowserKit.Snapshot snapshot, boolean obscured, boolean pictureInPicture,
                                boolean v12) {
        if (v12 || pictureInPicture || obscured || snapshot == null || snapshot.layout() == null) return false;
        var layout = snapshot.layout();
        return layout.browser() != null && !layout.omniboxOverWorkspace() && !layout.dockCollapsed()
                && snapshot.mode() != MiniBrowserKit.Mode.BUBBLE && snapshot.mode() != MiniBrowserKit.Mode.FULL;
    }

    static Dock dockFor(MiniBrowserKit.Snapshot snapshot, boolean visible) {
        if (!visible || snapshot == null || snapshot.closed() || snapshot.layout() == null
                || snapshot.layout().workspace() == null || snapshot.layout().browser() == null) return Dock.NONE;
        if (snapshot.mode() == MiniBrowserKit.Mode.DOCK_BOTTOM || snapshot.layout().dockCollapsed()) return Dock.BOTTOM;
        return snapshot.mode() == MiniBrowserKit.Mode.DOCK_SIDE ? Dock.SIDE : Dock.NONE;
    }

    static Frame browser(int width, int height, int leftInset, int topInset, int rightInset,
                         int bottomInset, int captureHeight, boolean pictureInPicture) {
        if (pictureInPicture) return new Frame(0, 0, width, height);
        int left = Math.min(width, leftInset);
        int top = Math.min(height, topInset);
        return new Frame(left, top, Math.max(left, width - rightInset),
                Math.max(top, height - bottomInset - captureHeight));
    }

    static Frame workspace(int width, int height, Frame browser, Dock dock,
                           int kitWidth, int kitHeight, boolean pictureInPicture) {
        if (pictureInPicture) return new Frame(0, 0, 0, 0);
        return switch (dock) {
            case NONE -> new Frame(0, 0, width, height);
            case BOTTOM -> new Frame(0, 0, width, Math.min(height, browser.top() + kitHeight));
            case SIDE -> new Frame(0, 0, Math.min(width, browser.left() + kitWidth), height);
        };
    }

    static Frame optionsFrame(Frame preferred, Frame capture, int width, int height, Dock dock, int gap) {
        if (!preferred.fits(width, height)) return null;
        if (capture == null || !preferred.intersects(capture)) return preferred;
        if (dock != Dock.BOTTOM) return null;

        // Keep the right-edge anchor above Core's Capture control when there is room in the workspace.
        Frame above = preferred.at(preferred.left(), capture.top() - preferred.height() - gap);
        if (above.fits(width, height)) return above;

        Frame beside = preferred.at(capture.left() - preferred.width() - gap, preferred.top());
        return beside.fits(width, height) ? beside : null;
    }

    static Frame floatingOptions(Frame card, Frame capture, int width, int height, int size, int gap) {
        var target = new Frame(0, 0, size, size);
        int rightInside = card.right() - size;
        // If edge space is scarce, place Options above the kit's bottom-right resize grip.
        int aboveResize = card.bottom() - 2 * size - gap;
        for (Frame candidate : new Frame[]{
                target.at(rightInside, card.top() - size - gap),
                target.at(rightInside, card.bottom() + gap),
                target.at(card.right() + gap, card.top()),
                target.at(card.left() - size - gap, card.top()),
                target.at(rightInside, aboveResize),
                target.at(card.left(), aboveResize)}) {
            if (candidate.fits(width, height) && (capture == null || !candidate.intersects(capture))) return candidate;
        }
        return null;
    }
}
