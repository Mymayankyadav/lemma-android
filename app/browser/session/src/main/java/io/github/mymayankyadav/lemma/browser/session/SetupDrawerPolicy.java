package io.github.mymayankyadav.lemma.browser.session;

/**
 * A34 · when the Watch or Drive setup drawer may go away by itself.
 *
 * <p>The Owner names a task, hides the keyboard, and the drawer used to vanish: hiding the soft keyboard (or any
 * popup of the keyboard) takes the window's focus for a moment, and the pane treated that as leaving the browser. A
 * session is still paused on every departure (that is safety and is not decided here); only the setup form, and the
 * name typed into it, is kept when the owner has not left. An explicit Cancel, Start or Close, and really leaving the
 * browser (another Activity, picture-in-picture, a locked screen, the Activity closing, the owner taking over),
 * dismiss it.
 */
public final class SetupDrawerPolicy {
    /** Why the pane thinks the owner left. */
    public enum Departure {
        /** The window lost focus: the keyboard, its popups, a notification shade or a system dialog. */
        WINDOW_FOCUS_LOST,
        /** The pane stopped being shown: a layout change, a rotation or the keyboard resizing the page. */
        VISIBILITY_LOST,
        /** The pane left its window. */
        DETACHED,
        /** The Activity paused (Home, Recents, another app in front). */
        ACTIVITY_PAUSED,
        /** Another window took the top resumed state (multi-window). */
        NOT_TOP_RESUMED,
        PICTURE_IN_PICTURE,
        SCREEN_OFF,
        OWNER_TOOK_OVER,
        CLOSED
    }

    private SetupDrawerPolicy() {}

    /** True when the setup form must be dismissed for this departure. */
    public static boolean dismissesSetup(Departure departure) {
        switch (departure) {
            case WINDOW_FOCUS_LOST:
            case VISIBILITY_LOST:
                return false;
            default:
                return true;
        }
    }
}
