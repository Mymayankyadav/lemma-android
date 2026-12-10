package io.github.mymayankyadav.lemma;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import io.github.mymayankyadav.lemma.browser.features.MenuMiniTicket;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;
import org.junit.Test;

/** The workspace may receive a browser link after a tab handoff or guarded-seat change. */
public final class A26MenuMiniTicketTest {
    @Test public void linkCanBeConsumedOnlyOnce() throws Exception {
        var request = new JSONObject().put("mode", "float").put("url", "https://example.org/");
        var ticket = new MenuMiniTicket(request, () -> true);
        assertSame(request, ticket.get());
        assertNull(ticket.get());
    }

    @Test public void guardChangeConsumesThePendingGesture() {
        var allowed = new AtomicBoolean(true);
        var ticket = new MenuMiniTicket(new JSONObject(), allowed::get);
        allowed.set(false);
        assertNull(ticket.get());
        allowed.set(true);
        assertNull(ticket.get());
    }
}
