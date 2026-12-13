package io.github.mymayankyadav.lemma.browser.session;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.mymayankyadav.lemma.browser.session.SetupDrawerPolicy.Departure;
import org.junit.Test;

/** A34 · hiding the keyboard must not close the Let Claude drive drawer or drop the task typed into it. */
public final class SetupDrawerPolicyTest {
    @Test public void keyboardAndFocusChangesKeepTheDrawer() {
        // The keyboard, its popups and a rotation relayout take the window's focus or the pane's visibility briefly.
        assertFalse(SetupDrawerPolicy.dismissesSetup(Departure.WINDOW_FOCUS_LOST));
        assertFalse(SetupDrawerPolicy.dismissesSetup(Departure.VISIBILITY_LOST));
    }

    @Test public void reallyLeavingTheBrowserDismissesTheDrawer() {
        for (Departure departure : Departure.values()) {
            if (departure == Departure.WINDOW_FOCUS_LOST || departure == Departure.VISIBILITY_LOST) continue;
            assertTrue(departure + " must dismiss the setup", SetupDrawerPolicy.dismissesSetup(departure));
        }
    }
}
