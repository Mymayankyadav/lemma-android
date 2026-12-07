package io.github.mymayankyadav.lemma.lookup;

import static io.github.mymayankyadav.lemma.gateway.CommandGateway.*;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

/** Host cases for the same approval ticket and recipient used by LookupService. */
public final class LookupWindowTest {
    static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    static final UUID CLIENT = UUID.randomUUID(), GRANT = UUID.randomUUID();
    static final String RECIPE = "catalogue";

    public static void main(String[] args) throws Exception {
        startFromNotificationReview();
        stopCancelsReadAndTransport();
        windowExpiresEvenIfWallClockMovesBack();
        lookupValidatesContractsAndLock();
        System.out.println("A11_LOOKUP_PASS");
    }

    private static void startFromNotificationReview() throws Exception {
        var ownerReview = new LookupStartTicket<LookupWindow.Approval>();
        try (var fixture = new Fixture(30, true)) {
            check(ownerReview.take(null, fixture.elapsed) == null && fixture.opened.get() == 0,
                    "opening a notification alone must not grant lookup access");
            var ticket = ownerReview.issue(fixture.approval, fixture.elapsed);
            check(ownerReview.take(UUID.randomUUID(), fixture.elapsed) == null, "wrong approval ticket worked");
            var authorized = ownerReview.take(ticket, fixture.elapsed + 10);
            check(authorized == fixture.approval && ownerReview.take(ticket, fixture.elapsed + 50) == null,
                    "owner approval was not single use");
            fixture.window.start();
            check(fixture.opened.get() == 1, "confirmed review did not subscribe");
            var result = fixture.window.run(fixture.command(RECIPE, new JSONArray())).get();
            check(result.status().equals("done") && result.payload().getString("summary").equals("Fixture summary"),
                    "the authorized recipe result was not returned");
            UUID expired = ownerReview.issue(fixture.approval, fixture.elapsed);
            check(ownerReview.take(expired, fixture.elapsed + 10_000L) == null, "expired start ticket worked");
        }
    }

    private static void stopCancelsReadAndTransport() throws Exception {
        try (var fixture = new Fixture(15, true)) {
            fixture.read = new CompletableFuture<>();
            fixture.window.start();
            var running = fixture.window.run(fixture.command(RECIPE, new JSONArray()));
            check(fixture.reads.get() == 1, "the test did not enter the recipe");
            fixture.window.close();
            check(fixture.read.isCancelled() && fixture.closed.get() == 1 && fixture.ended.get() == 1,
                    "Stop did not cancel the renderer and Realtime");
            check(running.get().status().equals("refused"), "a cancelled read returned content");
            check(fixture.window.run(fixture.command(RECIPE, new JSONArray())).get().status().equals("refused")
                    && fixture.reads.get() == 1, "a stopped window started new work");
            fixture.window.close();
            check(fixture.closed.get() == 1, "Stop was not idempotent");
        }
    }

    private static void windowExpiresEvenIfWallClockMovesBack() throws Exception {
        for (int minutes : List.of(15, 30, 60)) {
            try (var fixture = new Fixture(minutes, true)) {
                fixture.window.start();
                fixture.clock.now = NOW.minusSeconds(3600);
                fixture.elapsed += minutes * 60_000L - 1;
                fixture.window.expire();
                check(fixture.closed.get() == 0 && fixture.window.remainingMillis() == 1, "closed before its deadline");
                fixture.elapsed++;
                fixture.window.expire();
                check(fixture.closed.get() == 1 && fixture.ended.get() == 1 && fixture.window.remainingMillis() == 0,
                        "wall-clock rollback extended the approved window");
                check(fixture.window.run(fixture.command(RECIPE, new JSONArray())).get().payload().getString("code")
                        .equals("expired"), "expired window returned content");
            }
        }
    }

    private static void lookupValidatesContractsAndLock() throws Exception {
        try (var fixture = new Fixture(15, false)) {
            fixture.window.start();
            check(fixture.window.run(fixture.command(RECIPE, new JSONArray())).get().payload().getString("code")
                    .equals("unsupported") && fixture.reads.get() == 0, "an unpinned v2 contract reached the Kit");
        }
        try (var fixture = new Fixture(15, true)) {
            fixture.window.start();
            check(fixture.window.run(fixture.command("outside-grant", new JSONArray())).get().payload().getString("code")
                    .equals("denied"), "a recipe outside the local grant reached the Kit");
            var typed = new JSONObject().put("name", "count")
                    .put("value", new JSONObject().put("type", "integer").put("value", 3));
            check(fixture.window.run(fixture.command(RECIPE, new JSONArray().put(typed).put(typed))).get()
                    .payload().getString("code").equals("invalid_request"), "duplicate inputs reached the Kit");
            fixture.unlocked = false;
            check(fixture.window.run(fixture.command(RECIPE, new JSONArray())).get().payload().getString("code")
                    .equals("owner_required") && fixture.reads.get() == 0, "a locked device started a recipe");
            fixture.unlocked = true;
            fixture.read = new CompletableFuture<>();
            var running = fixture.window.run(fixture.command(RECIPE, new JSONArray().put(typed)));
            check(fixture.arguments.equals(Map.of("count", "3")), "typed recipe argument was not preserved");
            fixture.unlocked = false;
            fixture.window.locked();
            check(fixture.read.isCancelled() && running.get().payload().getString("code").equals("owner_required"),
                    "locking the phone released a result");
        }
    }

    private static final class Fixture implements AutoCloseable {
        final LookupWindow.Approval approval;
        final FakeClock clock = new FakeClock();
        final AtomicInteger opened = new AtomicInteger(), closed = new AtomicInteger(), ended = new AtomicInteger(),
                reads = new AtomicInteger();
        long elapsed = 420L;
        boolean unlocked = true;
        CompletableFuture<String> read = CompletableFuture.completedFuture("Fixture summary");
        Map<String, String> arguments = Map.of();
        final LookupWindow window;

        Fixture(int minutes, boolean pinned) {
            var permit = new Permit(Mode.LOOKUP, null, CLIENT, GRANT, 7, NOW.plusSeconds(minutes * 60L));
            approval = new LookupWindow.Approval(permit, minutes, Set.of(RECIPE));
            window = new LookupWindow(approval, (scope, recipient) -> {
                check(scope.equals(permit) && recipient instanceof LookupWindow, "wrong approved window");
                opened.incrementAndGet();
                return closed::incrementAndGet;
            }, (id, values) -> {
                check(id.equals(RECIPE), "wrong recipe");
                arguments = values;
                reads.incrementAndGet();
                return read;
            }, pinned, clock, () -> elapsed, () -> unlocked, ended::incrementAndGet);
        }

        Work command(String recipe, JSONArray args) throws org.json.JSONException {
            UUID id = UUID.randomUUID();
            var command = new Queued(id, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), id, GRANT, 7,
                    1, 2, Kind.LOOKUP, NOW, NOW.plusSeconds(20), "lookup-test");
            var json = new JSONObject().put("recipe_id", recipe).put("inputs", args);
            var claim = new Claimed(id, command.device(), id, 2, Kind.LOOKUP, command.issued(), command.expires(),
                    command.nonce(), json);
            return new Work(command, claim, approval.permit(), () -> true);
        }

        @Override public void close() { window.close(); }
    }

    private static final class FakeClock extends Clock {
        Instant now = NOW;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }

    private static void check(boolean passed, String what) {
        if (!passed) throw new AssertionError(what);
    }
}
