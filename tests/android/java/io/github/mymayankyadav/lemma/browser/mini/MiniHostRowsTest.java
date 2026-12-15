package io.github.mymayankyadav.lemma.browser.mini;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.mymayankyadav.lemma.browser.R;
import java.util.List;
import org.junit.Test;

public final class MiniHostRowsTest {
    @Test public void rowsFollowTheLegacyOrderAndOmitSendWithoutAShareablePage() {
        assertEquals(List.of(R.string.mini_host_send_tutor, R.string.mini_host_send_notes,
                R.string.mini_host_open_adjacent, R.string.mini_host_start_watch), MiniHostRows.actions(true, false));
        assertEquals(List.of(R.string.mini_host_send_tutor, R.string.mini_host_send_notes,
                R.string.mini_host_open_adjacent, R.string.mini_host_resume_watch), MiniHostRows.actions(true, true));
        assertEquals(List.of(R.string.mini_host_open_adjacent, R.string.mini_host_start_watch),
                MiniHostRows.actions(false, false));
        assertEquals(List.of(R.string.mini_host_open_adjacent, R.string.mini_host_resume_watch),
                MiniHostRows.actions(false, true));
    }

    @Test public void onlyWatchRowsNeedATargetToBeEnabledInTheMenu() {
        for (int watch : new int[]{R.string.mini_host_start_watch, R.string.mini_host_resume_watch}) {
            assertTrue(MiniHostRows.enabled(watch, true));
            assertFalse(MiniHostRows.enabled(watch, false));
        }
        for (int action : new int[]{R.string.mini_host_send_tutor, R.string.mini_host_send_notes,
                R.string.mini_host_open_adjacent}) {
            assertTrue(MiniHostRows.enabled(action, true));
            assertTrue(MiniHostRows.enabled(action, false));
        }
    }
}
