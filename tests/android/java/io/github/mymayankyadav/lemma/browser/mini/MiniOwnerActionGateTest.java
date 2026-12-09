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

    @Test public void watchWaitsForThePageAfterMenuFocusReturns() {
        var gate = new MiniOwnerActionGate();
        var target = new Target("tab-1", "https://example.test/lesson", 2);
        gate.arm(target, 100, 1_000);
        assertEquals(MiniOwnerActionGate.Decision.WAIT, gate.poll(target, false, true, 120));
        assertEquals(MiniOwnerActionGate.Decision.WAIT, gate.poll(target, true, false, 140));
        assertEquals(MiniOwnerActionGate.Decision.RUN, gate.poll(target, true, true, 160));
        assertEquals(MiniOwnerActionGate.Decision.NONE, gate.poll(target, true, true, 161));
    }

    @Test public void watchCannotReplayAfterTheWorkspaceOrPageChangesWhileWaiting() {
        var gate = new MiniOwnerActionGate();
        var target = new Target("tab-1", "https://example.test/lesson", 2);
        gate.arm(target, 100, 1_000);
        assertEquals(MiniOwnerActionGate.Decision.WAIT, gate.poll(target, true, false, 140));
        assertEquals(MiniOwnerActionGate.Decision.CANCEL, gate.poll(new Target(target.tab(), target.url(), 3), true, false, 160));
        assertEquals(MiniOwnerActionGate.Decision.NONE, gate.poll(target, true, true, 180));
        gate.arm(target, 200, 1_000);
        assertEquals(MiniOwnerActionGate.Decision.CANCEL, gate.poll(null, true, false, 220));
        assertEquals(MiniOwnerActionGate.Decision.NONE, gate.poll(target, true, true, 240));
    }

    @Test public void aTimeoutOrLifecycleCancellationCannotReplayOnReturn() {
        var gate = new MiniOwnerActionGate();
        gate.arm("tab-1", 100);
        assertEquals(MiniOwnerActionGate.Decision.CANCEL, gate.poll("tab-1", true, 2_100));
        gate.arm("tab-1", 3_000);
        gate.cancel();
        assertEquals(MiniOwnerActionGate.Decision.NONE, gate.poll("tab-1", true, 3_100));
    }

    private record Target(String tab, String url, long workspaceDocument) {}
}
