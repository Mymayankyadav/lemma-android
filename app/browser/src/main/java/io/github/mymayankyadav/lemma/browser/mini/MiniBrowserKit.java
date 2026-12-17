package io.github.mymayankyadav.lemma.browser.mini;

import android.view.KeyEvent;
import android.view.View;
import java.util.List;
import java.util.UUID;

/** The Android host's port to the Personal browser kit. All calls run on the UI thread. */
public interface MiniBrowserKit extends AutoCloseable {
    enum Mode { FLOAT, DOCK_BOTTOM, DOCK_SIDE, BUBBLE, FULL }

    enum Size { SMALL, MEDIUM, LARGE }

    /** Coordinates in dp relative to the kit's content frame. */
    record Frame(float left, float top, float width, float height) {}

    record Layout(Frame browser, Frame workspace, boolean dockCollapsed, boolean omniboxOverWorkspace) {}

    record Snapshot(Mode mode, boolean closed, String tabId, String title, String url,
                    boolean loading, boolean watchAttached, List<String> tabIds, Layout layout) {}

    record HostRow(CharSequence label, boolean enabled, Runnable run) {}

    interface Host {
        void onSnapshot(Snapshot snapshot);
        void focusWorkspace();
        void onPictureInPictureChanged(boolean enabled);
        default boolean canFocusTutor() { return false; }
        default void focusTutor() { focusWorkspace(); }
        default List<HostRow> menuRows(String tabId) { return List.of(); }
        default void onMenuShown(boolean shown) {}
    }

    View view();
    // The actual v12 palette lives in the Canary-only session source set.
    default int v12PageColor(boolean night) { return android.graphics.Color.TRANSPARENT; }
    String open(String address, Mode mode);
    boolean show(Mode mode, Size size);
    void closeBrowser();
    boolean restore(String tabId);
    boolean select(String tabId);
    boolean takeReturnedTab();
    boolean openInSeparateWindow();
    default boolean watchPageVisible() { return false; }
    boolean attachWatchFromOwner();
    boolean resumeWatchFromOwner();
    void setObscured(boolean obscured);
    void setWorkspaceKeyboardVisible(boolean visible);
    void setAppVisible(boolean visible);
    void setPhoneLocked(boolean locked);
    void setOwnerFocused(boolean focused);
    void setWideLayout(boolean wide);
    void onHostUserLeaveHint();
    void onPictureInPictureModeChanged(boolean enabled);
    boolean handleKeyEvent(KeyEvent event);

    default void onOwnerInput() {}
    default String selection(String tabId) { return null; }
    default void requestWatchAttachment(UUID request) {}

    @Override
    void close();
}
