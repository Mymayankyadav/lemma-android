package io.github.mymayankyadav.lemma.gateway;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Real worker/reader races with controlled RPC replies, elapsed time and session/enrollment changes. */
public final class SiteAccessLeaseClientTest {
    private static final UUID OWNER = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID PHONE = UUID.fromString("00000000-0000-4000-8000-000000000002");
    private static final long EXPIRES = 500_000;

    public static void main(String[] args) throws Exception {
        joinAgeRefreshAndExpiry();
        epochWhileFetchIsHeld();
        retiredSocketsAndRejoin();
        accountSessionAndEnrollmentChanges();
        failedRefreshAndSlowFetch();
        unavailableRpcBacksOffUntilAnEpoch();
        System.out.println("A27_SITE_ACCESS_LEASE_PASS");
    }

    private static void joinAgeRefreshAndExpiry() throws Exception {
        try (var f = new Fixture()) {
            check(f.client.current() == null && f.calls.isEmpty(), "socket creation gave authority before join");
            var call = f.join();
            check(call.thread != Thread.currentThread(), "join performed the lease RPC on its caller");
            f.elapsed.addAndGet(2_000);
            var snapshot = f.publish(call, 3);
            check(f.worker.requestedDelay == 38_000, "refresh does not account for time spent in the RPC");
            f.elapsed.set(snapshot.fetchedElapsedMs() + 60_000);
            check(f.client.current() == snapshot, "60 s elapsed is still in bounds");
            f.elapsed.incrementAndGet();
            check(f.client.current() == null, "expired lease survived a suspended refresh worker");
            f.runTimer();
            var refreshed = f.publish(f.next(), 4);
            check(refreshed.epoch() == 4, "a fresh post-join snapshot was refused without a broadcast");
            f.wall.set(EXPIRES);
            check(f.client.current() == null, "expired auth token remained live");
        }
    }

    private static void epochWhileFetchIsHeld() throws Exception {
        try (var f = new Fixture()) {
            var old = f.join();
            check(f.channel.epoch(8), "joined epoch rejected");
            old.reply(8); // Even a matching epoch must come from a fetch STARTED after this notification.
            var fresh = f.next();
            for (int i = 0; i < 1000; i++) check(f.client.current() == null, "raced reply published");
            f.publish(fresh, 8);
            check(f.channel.epoch(9) && f.client.current() == null, "epoch failed to synchronously revoke");
            var intermediate = f.next();
            check(f.channel.epoch(10), "newer epoch rejected");
            intermediate.reply(10);
            var latest = f.next();
            check(f.client.current() == null, "earlier in-flight generation republished");
            latest.reply(9);
            f.settled();
            check(f.client.current() == null, "RPC epoch differs from the last broadcast");
            f.publish(f.next(), 10);
            check(!f.channel.epoch(9) && f.client.current() == null, "backwards epoch retained authority");
        }
    }

    private static void retiredSocketsAndRejoin() throws Exception {
        try (var f = new Fixture()) {
            f.publish(f.join(), 4);
            f.channel.left();
            check(f.client.current() == null, "left channel retained authority");
            var held = f.join();
            var retired = f.channel;
            f.channel = f.client.openChannel();
            retired.joined(f.version.get(), EXPIRES);
            f.channel.joined(f.version.get(), EXPIRES);
            held.reply(6);
            var newJoin = f.next();
            check(f.client.current() == null, "rejoin reused prior fetch");
            var snapshot = f.publish(newJoin, 6);
            retired.close();
            retired.left();
            check(!retired.epoch(22) && f.client.current() == snapshot, "retired socket changed the active join");
            f.channel.close();
            f.channel.joined(f.version.get(), EXPIRES);
            check(f.client.current() == null && f.calls.isEmpty(), "closed socket rejoined");
        }
    }

    private static void accountSessionAndEnrollmentChanges() throws Exception {
        try (var f = new Fixture()) {
            f.publish(f.join(), 1);
            f.version.incrementAndGet(); // begin replacement, before storage and session-change notification
            check(f.client.current() == null, "old account visible during write");
            f.channel.joined(f.version.get(), EXPIRES);
            check(f.calls.isEmpty(), "join started under a partial session write");
            f.version.incrementAndGet(); // commit another session of the same owner
            check(f.client.current() == null, "replaced session reused lease");
            var replaced = f.join();
            f.version.addAndGet(2); // switch account while RPC response is in flight
            replaced.reply(2);
            f.settled();
            check(f.client.current() == null, "old owner's reply survived account switch");
            var enrolled = f.join();
            f.identity.set(new Object()); // rules/enrollment replacement while fetching
            enrolled.reply(2);
            f.settled();
            check(f.client.current() == null, "old key's in-flight lease survived re-enrollment");
            f.publish(f.next(), 2);
            f.identity.set(null); // retired connection; owner + phone may still be identical
            check(f.client.current() == null, "disconnected enrollment remained live");
        }
    }

    private static void failedRefreshAndSlowFetch() throws Exception {
        try (var f = new Fixture()) {
            f.publish(f.join(), 3);
            f.runTimer();
            var refresh = f.next();
            refresh.reply.completeExceptionally(new IOException("RPC refused"));
            f.settled();
            check(f.client.current() == null, "failed refresh retained old snapshot");
            var retry = f.next();
            f.elapsed.addAndGet(60_001);
            retry.reply(3);
            f.settled();
            check(f.client.current() == null, "slow fetch acquired a fresh age on completion");
            var blocked = f.next();
            f.channel.left();
            blocked.reply(3);
            f.settled();
            check(f.client.current() == null, "a reply revived authority after disconnect");
        }
    }

    private static void unavailableRpcBacksOffUntilAnEpoch() throws Exception {
        try (var f = new Fixture()) {
            f.worker.holdTimers = true;
            var call = f.join();
            long[] delays = {1, 2, 4, 8, 16, 32, 40, 40};
            for (int i = 0; i < delays.length; i++) {
                call.reply.completeExceptionally(new IOException("RPC unavailable"));
                f.settled();
                check(f.client.current() == null, "unavailable endpoint conferred a lease");
                check(f.worker.requestedDelay == delays[i] * 1_000, "incorrect retry delay");
                if (i + 1 < delays.length) {
                    f.runTimer();
                    call = f.next();
                }
            }
            // An advancing epoch schedules an immediate fresh attempt, regardless of the backoff.
            check(f.channel.epoch(5), "failed lease suppressed epoch notification");
            f.next().reply.completeExceptionally(new IOException("RPC unavailable"));
            f.settled();
            check(f.worker.requestedDelay == 1_000, "epoch did not reset the retry delay");
            f.runTimer();
            f.publish(f.next(), 5);
        }
    }

    private static final class Call {
        final Thread thread = Thread.currentThread();
        final long started;
        final CompletableFuture<SiteAccessLease.Snapshot> reply = new CompletableFuture<>();
        Call(long started) { this.started = started; }
        SiteAccessLease.Snapshot reply(long epoch) {
            var snapshot = new SiteAccessLease.Snapshot(OWNER, PHONE, epoch, "a".repeat(64), started, "{}", "[]", "[]");
            reply.complete(snapshot);
            return snapshot;
        }
    }

    private static final class Scheduler extends ScheduledThreadPoolExecutor {
        volatile long requestedDelay;
        volatile boolean holdTimers;
        Scheduler() { super(1); }

        @Override public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            if (delay > 0) {
                requestedDelay = unit.toMillis(delay);
                if (holdTimers) return super.schedule(command, 1, TimeUnit.DAYS);
            }
            return super.schedule(command, delay, unit);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final AtomicLong elapsed = new AtomicLong(15_000);
        final AtomicLong wall = new AtomicLong(10_000);
        final AtomicLong version = new AtomicLong(2);
        final AtomicReference<Object> identity = new AtomicReference<>(new Object());
        final BlockingQueue<Call> calls = new LinkedBlockingQueue<>();
        final Scheduler worker = new Scheduler();
        final SiteAccessLeaseClient client = new SiteAccessLeaseClient(start -> {
            var call = new Call(start);
            calls.add(call);
            try { return call.reply.get(); }
            catch (ExecutionException refused) { throw new IOException(refused.getCause()); }
            catch (InterruptedException closed) {
                Thread.currentThread().interrupt();
                throw new IOException(closed);
            }
        }, elapsed::get, wall::get, version::get, identity::get, worker);
        SiteAccessLeaseClient.Channel channel = client.openChannel();

        Fixture() { worker.setRemoveOnCancelPolicy(true); }
        Call join() throws Exception { channel.joined(version.get(), EXPIRES); return next(); }
        Call next() throws Exception {
            var call = calls.poll(3, TimeUnit.SECONDS);
            check(call != null, "lease worker did not fetch");
            return call;
        }
        void settled() throws Exception { worker.submit(() -> {}).get(3, TimeUnit.SECONDS); }
        SiteAccessLease.Snapshot publish(Call call, long epoch) throws Exception {
            var reply = call.reply(epoch);
            settled();
            check(client.current() == reply, "valid fetched lease unavailable");
            return reply;
        }
        // Advance the actual scheduled refresh without sleeping for 40 seconds.
        void runTimer() {
            var timer = worker.getQueue().element();
            check(worker.remove(timer), "refresh timer was not scheduled");
            worker.execute(timer);
        }
        @Override public void close() { client.close(); }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
