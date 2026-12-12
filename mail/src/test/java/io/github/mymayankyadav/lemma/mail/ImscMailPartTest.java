package io.github.mymayankyadav.lemma.mail;

import static org.junit.Assert.assertEquals;

import io.github.mymayankyadav.lemma.mail.ImscMailActivity.Part;
import org.junit.Test;

/** VP09: the IMSc mail page's v12 parts (lemma-control assets-v12 frames native-imsc-mail, -login, -connected). */
public final class ImscMailPartTest {
    @Test public void theLoginStepShowsOnlyWhileTheSessionIsCurrent() {
        assertEquals(Part.LOGIN, Part.of(true, true, false));
        assertEquals(Part.LOGIN, Part.of(true, true, true));
        // A session that ended (another owner, signed out, another server) closes the step and its fields.
        assertEquals(Part.OFF, Part.of(true, false, false));
        assertEquals(Part.OFF, Part.of(false, false, false));
        assertEquals(Part.OFF, Part.of(false, true, false));
        assertEquals(Part.CONNECTED, Part.of(false, true, true));
    }

    @Test public void theBarReadsConnectImscMailOnTheLoginStep() {
        // VP09 Q14: the frame wins; the login step's bar reads "Connect IMSc mail".
        assertEquals("Connect IMSc mail", Part.LOGIN.barTitle());
        assertEquals("IMSc mail", Part.OFF.barTitle());
        assertEquals("IMSc mail", Part.CONNECTED.barTitle());
    }
}
