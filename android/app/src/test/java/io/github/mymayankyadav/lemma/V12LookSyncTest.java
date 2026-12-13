package io.github.mymayankyadav.lemma;

import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** A34 · the host copies the Beta testing switch while the app is in front, so the browser opens in v12. */
public class V12LookSyncTest {
    private static final class FakeScheduler implements V12LookSync.Scheduler {
        final List<Runnable> queue = new ArrayList<>();
        long lastDelay = -1;
        @Override public void postDelayed(Runnable work, long delayMillis) { queue.add(work); lastDelay = delayMillis; }
        @Override public void cancel(Runnable work) { queue.remove(work); }
        void fire() { if (!queue.isEmpty()) queue.remove(0).run(); }
    }

    @Test public void readsAtOnceAndThenKeepsReadingWhileStarted() {
        FakeScheduler scheduler = new FakeScheduler();
        int[] reads = {0};
        V12LookSync sync = new V12LookSync(scheduler, () -> reads[0]++);
        sync.start();
        assertEquals("the first read is immediate", 1, reads[0]);
        scheduler.fire();
        scheduler.fire();
        assertEquals(3, reads[0]);
        assertEquals(V12LookSync.INTERVAL_MS, scheduler.lastDelay);
    }

    @Test public void startingTwiceDoesNotDoubleTheReads() {
        FakeScheduler scheduler = new FakeScheduler();
        int[] reads = {0};
        V12LookSync sync = new V12LookSync(scheduler, () -> reads[0]++);
        sync.start();
        sync.start();
        assertEquals(1, reads[0]);
        assertEquals(1, scheduler.queue.size());
    }

    @Test public void stopEndsTheReads() {
        FakeScheduler scheduler = new FakeScheduler();
        int[] reads = {0};
        V12LookSync sync = new V12LookSync(scheduler, () -> reads[0]++);
        sync.start();
        sync.stop();
        scheduler.fire();
        assertEquals(1, reads[0]);
        assertEquals(0, scheduler.queue.size());
        sync.start();
        assertEquals("a resume starts again", 2, reads[0]);
    }
}
