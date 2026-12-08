package io.github.mymayankyadav.lemma.browser.mini;

import static org.junit.Assert.assertEquals;
import org.junit.Test;

public final class MiniOwnerActionGateTest {
    @Test public void menuDismissalWaitsForFocusAndLayoutThenRunsExactlyOnce() {
        var gate = new MiniOwnerActionGate();
        gate.arm("tab-1\nhttps://example.test/lesson", 100);
        assertEquals(MiniOwnerActionGate.Decision.WAIT, gate.poll("tab-1\nhttps://example.test/lesson", false, 101));
        assertEquals(MiniOwnerActionGate.Decision.WAIT, gate.poll("tab-1\nhttps://example.test/lesson", false, 120));
        assertEquals(MiniOwnerActionGate.Decision.RUN, gate.poll("tab-1\nhttps://example.test/lesson", true, 140));
        assertEquals(MiniOwnerActionGate.Decision.NONE, gate.poll("tab-1\nhttps://example.test/lesson", true, 141));
    }

    @Test public void aDifferentTabOrNavigationCannotConsumeTheOwnerTap() {
        var gate = new MiniOwnerActionGate();
        gate.arm("tab-1\nhttps://example.test/lesson", 100);
        assertEquals(MiniOwnerActionGate.Decision.CANCEL, gate.poll("tab-2\nhttps://example.test/lesson", true, 101));
        gate.arm("tab-1\nhttps://example.test/lesson", 100);
        assertEquals(MiniOwnerActionGate.Decision.CANCEL, gate.poll("tab-1\nhttps://example.test/other", true, 101));
    }

    @Test public void aTimeoutOrLifecycleCancellationCannotReplayOnReturn() {
        var gate = new MiniOwnerActionGate();
        gate.arm("tab-1", 100);
        assertEquals(MiniOwnerActionGate.Decision.CANCEL, gate.poll("tab-1", true, 2_100));
        gate.arm("tab-1", 3_000);
        gate.cancel();
        assertEquals(MiniOwnerActionGate.Decision.NONE, gate.poll("tab-1", true, 3_100));
    }
}
