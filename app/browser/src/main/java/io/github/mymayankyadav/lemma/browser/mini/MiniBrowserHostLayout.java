package io.github.mymayankyadav.lemma.browser.mini;

/** Pixel allocations for the two real child frames inside MainActivity's content view. */
final class MiniBrowserHostLayout {
    record Frame(int left, int top, int right, int bottom) {
        int width() { return right - left; }
        int height() { return bottom - top; }
    }

    enum Dock {
        NONE("none"), BOTTOM("dock-bottom"), SIDE("dock-side");

        final String cssValue;
        Dock(String cssValue) { this.cssValue = cssValue; }
    }

    private MiniBrowserHostLayout() {}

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
}
