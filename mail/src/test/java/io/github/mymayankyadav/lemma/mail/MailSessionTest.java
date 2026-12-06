package io.github.mymayankyadav.lemma.mail;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public final class MailSessionTest {
    @Test public void sessionChangesRevokeAllVisibleMailSurfacesWithoutAnActivityResume() {
        for (String replacement : new String[] {"owner-b", null}) {
            String[] owner = {"owner-a"};
            boolean[] visible = {true, true, true}; // Login, inbox list, body preview.
            try (MailSession view = MailSession.watch(() -> "owner-a".equals(owner[0]), Runnable::run, () -> {
                for (int i = 0; i < visible.length; i++) visible[i] = false;
            })) {
                assertTrue(view.active());
                owner[0] = replacement;
                MailSession.changed();
                assertFalse(view.active());
                for (boolean surface : visible) assertFalse(surface);
            }
        }
    }

    @Test public void queuedRevocationCannotBeCancelledByReturningToTheOldAccount() {
        String[] owner = {"owner-a"};
        List<Runnable> ui = new ArrayList<>();
        int[] invalidations = {0};
        try (MailSession view = MailSession.watch(() -> "owner-a".equals(owner[0]), ui::add,
                () -> invalidations[0]++)) {
            owner[0] = "owner-b";
            MailSession.changed();
            assertFalse(view.active());
            owner[0] = "owner-a";
            MailSession.changed();
            assertEquals(1, ui.size());
            ui.get(0).run();
            assertEquals(1, invalidations[0]);
            assertFalse(view.active());
        }
    }

    @Test public void sameOwnerRefreshKeepsTheViewAndDisposalCancelsQueuedUiWork() {
        boolean[] current = {true};
        List<Runnable> ui = new ArrayList<>();
        int[] invalidations = {0};
        MailSession view = MailSession.watch(() -> current[0], ui::add, () -> invalidations[0]++);
        try {
            MailSession.changed();
            assertTrue(view.active());
            assertEquals(0, ui.size());
            current[0] = false;
            MailSession.changed();
            assertEquals(1, ui.size());
        } finally {
            view.close();
        }
        ui.get(0).run();
        MailSession.changed();
        assertFalse(view.active());
        assertEquals(0, invalidations[0]);
        assertEquals(1, ui.size());
    }

    @Test public void registrationChecksAnAlreadyChangedSession() {
        int[] invalidations = {0};
        try (MailSession view = MailSession.watch(() -> false, Runnable::run, () -> invalidations[0]++)) {
            assertFalse(view.active());
            assertEquals(1, invalidations[0]);
            MailSession.changed();
            assertEquals(1, invalidations[0]);
        }
    }
}
