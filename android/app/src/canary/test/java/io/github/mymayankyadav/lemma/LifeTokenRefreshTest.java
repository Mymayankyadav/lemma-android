package io.github.mymayankyadav.lemma;

import static org.junit.Assert.*;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

public class LifeTokenRefreshTest {
    @Test public void independentNamedTokenRotationReachesRegistrationWithoutSessionOrDefaultCallback() throws Exception {
        var io = Executors.newSingleThreadScheduledExecutor();
        try {
            var named = new AtomicReference<>("first");
            var registered = new LinkedBlockingQueue<String>();
            var refresh = new LifeTokenRefresh(io, done -> {
                registered.add(named.get());
                done.run();
            });
            refresh.start(Duration.ofMillis(25));
            assertEquals("first", registered.poll(2, TimeUnit.SECONDS));
            named.set("rotated");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < deadline) {
                if ("rotated".equals(registered.poll(50, TimeUnit.MILLISECONDS))) return;
            }
            fail("a surviving Canary process never registered the rotated named token");
        } finally {
            io.shutdownNow();
        }
    }
}
