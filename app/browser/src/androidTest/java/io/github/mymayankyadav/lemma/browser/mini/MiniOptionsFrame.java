package io.github.mymayankyadav.lemma.browser.mini;

/** Only a drawn Options target in the original workspace may receive the fixture's tap. */
final class MiniOptionsFrame<T> {
    private final long document;
    private T drawn;

    MiniOptionsFrame(long document) {
        this.document = document;
    }

    // The fixture's Capture control is a CSS square. Its normalized bounds can still
    // describe the previous WebView height after Android has resized the workspace.
    static boolean currentCapture(int width, int height, float fractionWidth, float fractionHeight) {
        double x = width * fractionWidth;
        double y = height * fractionHeight;
        // Allow one pixel of outward rounding on each side.
        return x > 0 && y > 0 && Math.abs(x - y) <= 2;
    }

    void onDraw(long epoch, T target) {
        drawn = epoch == document ? target : null;
    }

    T current(long epoch, T target) {
        return epoch == document && target != null && target.equals(drawn) ? target : null;
    }
}
