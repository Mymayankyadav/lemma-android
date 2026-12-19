package io.github.mymayankyadav.lemma.lookup;

import static io.github.mymayankyadav.lemma.gateway.CommandGateway.*;
import static io.github.mymayankyadav.lemma.gateway.WireValues.put;

import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.AccessRequest;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.UpdateRequired;
import io.github.mymayankyadav.lemma.gateway.CommandGateway;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Authorization;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.AuthorizedPermit;
import io.github.mymayankyadav.lemma.gateway.keys.SignedDeviceResult;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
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
        serverDeadlineEndsTheWindow();
        lookupValidatesContractsAndLock();
        busyWindowDoesNotStartAnotherRecipe();
        lockDuringRecipeStartupDiscardsTheRead();
        gatewayUsesTheLookupResultContract();
        phoneRuntimeKeepsTheReviewedOwner();
        phoneRuntimeCapturesAuthorizationBeforeAsyncApproval();
        phoneRuntimeReportsUnavailableCore();
        phoneRuntimeRetainsTheVerifiedGrantUntilStop();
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
            check(!fixture.window.permitsWorkflowRead(RECIPE), "a pending review looked approved");
            fixture.window.start();
            check(fixture.window.permitsWorkflowRead(RECIPE) && !fixture.window.permitsWorkflowRead("unexpected"),
                    "A43 must see only approved recipes");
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
            check(!fixture.window.permitsWorkflowRead(RECIPE), "a stopped lookup remained eligible");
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
            check(!fixture.window.permitsWorkflowRead(RECIPE), "the installed v1 pin exposed Lookup to workflows");
            check(fixture.window.run(fixture.command(RECIPE, new JSONArray())).get().payload().getString("code")
                    .equals("unsupported") && fixture.reads.get() == 0, "an unpinned v2 contract reached the Kit");
        }
        try (var fixture = new Fixture(15, true)) {
            fixture.window.start();
            check(fixture.window.run(fixture.command("outside-grant", new JSONArray())).get().payload().getString("code")
                    .equals("denied"), "a recipe outside the local grant reached the Kit");
            var typed = new JSONObject().put("name", "count")
                    .put("value", new JSONObject().put("type", "integer").put("value", 3));
            var booleanInput = new JSONObject().put("name", "available")
                    .put("value", new JSONObject().put("type", "boolean").put("value", false));
            var textInput = new JSONObject().put("name", "search")
                    .put("value", new JSONObject().put("type", "text").put("value", "paper"));
            check(fixture.window.run(fixture.command(RECIPE, new JSONArray().put(typed).put(typed))).get()
                    .payload().getString("code").equals("invalid_request"), "duplicate inputs reached the Kit");
            var arbitraryUrl = fixture.command(RECIPE, new JSONArray());
            arbitraryUrl.claim().args().put("url", "https://example.invalid");
            check(fixture.window.run(arbitraryUrl).get().payload().getString("code").equals("invalid_request"),
                    "an unrecognized command field reached the Kit");
            fixture.unlocked = false;
            check(fixture.window.run(fixture.command(RECIPE, new JSONArray())).get().payload().getString("code")
                    .equals("owner_required") && fixture.reads.get() == 0, "a locked device started a recipe");
            fixture.unlocked = true;
            fixture.read = new CompletableFuture<>();
            var work = fixture.command(RECIPE, new JSONArray().put(typed).put(booleanInput).put(textInput));
            work.claim().args().put("task_ref", "read-task");
            var running = fixture.window.run(work);
            check(fixture.arguments.equals(Map.of("count", "3", "available", "false", "search", "paper")),
                    "typed recipe arguments were not preserved");
            fixture.unlocked = false;
            fixture.window.locked();
            check(fixture.read.isCancelled() && running.get().payload().getString("code").equals("owner_required"),
                    "locking the phone released a result");
        }
    }

    private static void serverDeadlineEndsTheWindow() throws Exception {
        try (var fixture = new Fixture(15, true)) {
            fixture.window.start();
            fixture.clock.now = NOW.plusSeconds(900);
            fixture.window.expire();
            fixture.clock.now = NOW;
            check(fixture.closed.get() == 1 && fixture.window.remainingMillis() == 0
                    && fixture.window.run(fixture.command(RECIPE, new JSONArray())).get()
                    .payload().getString("code").equals("expired"), "a clock rollback reopened a closed window");
        }
    }

    private static void busyWindowDoesNotStartAnotherRecipe() throws Exception {
        try (var fixture = new Fixture(15, true)) {
            fixture.window.start();
            fixture.read = new CompletableFuture<>();
            var first = fixture.window.run(fixture.command(RECIPE, new JSONArray()));
            var second = fixture.window.run(fixture.command(RECIPE, new JSONArray())).get();
            check(second.payload().getString("code").equals("offline") && fixture.reads.get() == 1 && !first.isDone(),
                    "a second command started or cancelled the active read");
            fixture.read.complete("One page");
            check(first.get().status().equals("done"), "the active read did not finish");
        }
    }

    private static void lockDuringRecipeStartupDiscardsTheRead() throws Exception {
        var entering = new CountDownLatch(1);
        var ready = new CountDownLatch(1);
        try (var fixture = new Fixture(15, true)) {
            fixture.window.start();
            fixture.read = new CompletableFuture<>();
            fixture.prepareRead = () -> {
                entering.countDown();
                try {
                    check(ready.await(2, TimeUnit.SECONDS), "test did not release recipe startup");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            };
            var work = fixture.command(RECIPE, new JSONArray());
            var result = CompletableFuture.supplyAsync(() -> fixture.window.run(work)).thenCompose(read -> read);
            try {
                check(entering.await(2, TimeUnit.SECONDS), "test did not enter recipe startup");
                fixture.unlocked = false;
                fixture.window.locked();
                fixture.unlocked = true;
            } finally {
                ready.countDown();
            }
            check(result.get(2, TimeUnit.SECONDS).payload().getString("code").equals("owner_required")
                    && fixture.read.isCancelled(), "unlocking revived a read interrupted by the lock");
        }
    }

    private static void gatewayUsesTheLookupResultContract() throws Exception {
        var clock = Clock.fixed(NOW, ZoneOffset.UTC);
        for (boolean pinned : List.of(false, true)) {
            var core = new LookupGatewayFixture();
            var permit = new Permit(Mode.LOOKUP, null, CLIENT, GRANT, 7, NOW.plusSeconds(900));
            var approval = new LookupWindow.Approval(permit, 15, Set.of(RECIPE));
            var reads = new AtomicInteger();
            try (var gateway = new CommandGateway(core.phone, core,
                    (context, json) -> new SignedDeviceResult(context, json, new byte[] {1}), clock, refusal -> {})) {
                var authorized = gateway.beginAuthorization().complete(permit);
                try (var window = new LookupWindow(approval, (local, recipient) -> {
                    check(authorized.permit().equals(local), "lookup used another approval receipt");
                    return gateway.open(authorized, recipient);
                }, (id, values) -> {
                        reads.incrementAndGet();
                        return CompletableFuture.completedFuture("<Fixture>\u0000 read");
                    }, pinned, clock, () -> 400L, authorized::current, () -> {})) {
                    window.start();
                    var sent = core.uploads.poll(2, TimeUnit.SECONDS);
                    check(sent != null && sent.context().commandId().equals(core.command.id())
                            && sent.context().sessionId().equals(core.command.session()), "lookup bypassed the A6 result context");
                    var wire = new JSONObject(new String(sent.resultUtf8(), StandardCharsets.UTF_8));
                    var result = wire.getJSONObject("result");
                    check(wire.getInt("protocol_version") == 2 && wire.length() == 4 && result.length() == 2,
                            "the gateway did not emit the v2 lookup envelope");
                    if (pinned) {
                        check(reads.get() == 1 && result.getString("outcome").equals("done")
                                && result.getString("summary").equals("Fixture   read"), "v2 summary was not projected");
                    } else {
                        check(reads.get() == 0 && result.getString("outcome").equals("refused")
                                && result.getString("code").equals("unsupported"), "unpinned v2 lookup was not refused");
                    }
                }
            }
        }
    }

    private static void phoneRuntimeKeepsTheReviewedOwner() {
        try (var fixture = new PhoneRuntimeFixture()) {
            var other = fixture.runtime.pending(UUID.randomUUID()).toCompletableFuture();
            fixture.io.removeFirst().run();
            check(other.join() == null, "a notification loaded another pending request");
            var review = fixture.review();
            check(review.isCurrent() && review.request().equals(fixture.request) && fixture.approvals == 0,
                    "notification review changed the request or approved it by itself");
            fixture.current = false;
            check(!review.isCurrent() && review.confirm().get().toCompletableFuture().join() == null
                    && fixture.approvals == 0 && fixture.io.isEmpty(), "a stale owner review sent an approval");
        }
    }

    private static void phoneRuntimeCapturesAuthorizationBeforeAsyncApproval() {
        try (var fixture = new PhoneRuntimeFixture()) {
            var confirmation = fixture.review().confirm().get().toCompletableFuture();
            check(!confirmation.isDone() && fixture.approvals == 0, "approval ran I/O on the owner tap");
            fixture.gateway.stopLocal();
            fixture.io.removeFirst().run();
            try {
                confirmation.join();
                throw new AssertionError("an approval queued before Stop returned a live receipt");
            } catch (CompletionException stopped) {
                check(stopped.getCause() instanceof IllegalStateException && !fixture.gateway.hasWindows(),
                        "the stale approval changed gateway authority");
            }
        }
    }

    private static void phoneRuntimeReportsUnavailableCore() {
        try (var fixture = new PhoneRuntimeFixture()) {
            fixture.approvalFailure = new UpdateRequired(null);
            try {
                fixture.approve(fixture.review());
                throw new AssertionError("an unavailable Core approval became a local receipt");
            } catch (CompletionException unavailable) {
                check(unavailable.getCause() == fixture.approvalFailure && fixture.approvals == 1
                        && !fixture.gateway.hasWindows(), "the runtime masked the Core rollout state or opened a lease");
            }
        }
    }

    private static void phoneRuntimeRetainsTheVerifiedGrantUntilStop() throws Exception {
        try (var fixture = new PhoneRuntimeFixture()) {
            var reviewed = fixture.review();
            var discarded = fixture.approve(reviewed);
            discarded.discard();
            check(!discarded.isCurrent() && !fixture.gateway.hasWindows() && fixture.remoteStops == 0,
                    "an unused lookup receipt retained local authority or stopped the owner");

            var approved = fixture.approve(reviewed);
            check(approved.isCurrent() && approved.approval().permit().equals(fixture.permit)
                    && approved.approval().recipes().isEmpty() && approved.recipes() == null && !approved.pinnedLookupV2(),
                    "the installed lookup runtime changed the verified grant or supplied a renderer");
            try (var window = new LookupWindow(approved.approval(), approved.transport(), approved.recipes(),
                    approved.pinnedLookupV2(), fixture.clock, () -> 400L, approved.current(), () -> {})) {
                window.start();
                var sent = fixture.core.uploads.poll(2, TimeUnit.SECONDS);
                check(sent != null, "the verified lookup permit did not reach the gateway");
                var result = new JSONObject(new String(sent.resultUtf8(), StandardCharsets.UTF_8)).getJSONObject("result");
                check(result.getString("outcome").equals("refused") && result.getString("code").equals("unsupported"),
                        "the installed v1 pin did not return the signed unsupported result");
                approved.stopAll().run();
                check(!approved.isCurrent() && !fixture.gateway.hasWindows() && fixture.remoteStops == 0,
                        "owner Stop waited on Core to revoke local authority");
                fixture.io.removeFirst().run();
                check(fixture.remoteStops == 1, "the owner Stop did not notify Core");
            }
        }
    }

    private static final class PhoneRuntimeFixture implements LookupPhoneRuntime.PhoneConnection, AutoCloseable {
        final LookupGatewayFixture core = new LookupGatewayFixture();
        final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        final CommandGateway gateway = new CommandGateway(core.phone, core,
                (context, json) -> new SignedDeviceResult(context, json, new byte[] {1}), clock, refusal -> {});
        final AccessRequest request = new AccessRequest(UUID.randomUUID(), CLIENT, "Fixture chat", Mode.LOOKUP,
                "lookup", null, List.of("fixture-source"), "", 15, NOW.plusSeconds(30));
        final Permit permit = new Permit(Mode.LOOKUP, null, CLIENT, GRANT, 7, NOW.plusSeconds(900));
        final ArrayDeque<Runnable> io = new ArrayDeque<>();
        final LookupPhoneRuntime runtime = new LookupPhoneRuntime(() -> this, io::add, clock);
        boolean current = true;
        IOException approvalFailure;
        int approvals, remoteStops;

        LookupService.Review review() {
            var pending = runtime.pending(request.id()).toCompletableFuture();
            io.removeFirst().run();
            return pending.join();
        }

        LookupService.Authorized approve(LookupService.Review review) {
            var receipt = review.confirm().get().toCompletableFuture();
            io.removeFirst().run();
            return receipt.join();
        }

        @Override public CommandGateway commands() { return gateway; }
        @Override public boolean current() { return current; }
        @Override public List<AccessRequest> requests() { return List.of(request); }
        @Override public AuthorizedPermit approve(Authorization authorization, AccessRequest confirmed) throws IOException {
            check(request.equals(confirmed), "the decision changed what the owner approved");
            approvals++;
            if (approvalFailure != null) throw approvalFailure;
            return authorization.complete(permit);
        }
        @Override public boolean stopLocal() {
            if (!current) return false;
            gateway.stopLocal();
            return true;
        }
        @Override public void notifyCoreOfStop() { remoteStops++; }
        @Override public void close() { gateway.close(); }
    }

    private static final class LookupGatewayFixture implements Backend {
        final Phone phone = new Phone(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        final UUID task = UUID.randomUUID();
        final Queued command = new Queued(task, phone.owner(), phone.device(), phone.key(), task, GRANT, 7, 1, 2,
                Kind.LOOKUP, NOW, NOW.plusSeconds(20), task.toString());
        final LinkedBlockingQueue<SignedDeviceResult> uploads = new LinkedBlockingQueue<>();

        @Override public boolean signedIn(Phone expected) { return phone.equals(expected); }
        @Override public Policy policy(Phone expected) { return new Policy(true, 7); }
        @Override public List<Queued> pending(Phone expected) { return List.of(command); }
        @Override public Authority authority(Phone expected, Queued selected, Permit window) {
            return new Authority(policy(expected), new Session(task, phone.device(), phone.key(), CLIENT, Mode.LOOKUP, 7,
                    "active", command.expires()), new Grant(GRANT, CLIENT, Mode.LOOKUP.scope, 7, NOW, window.ends(), false));
        }
        @Override public Claimed claim(Phone expected, Queued selected) {
            var args = put(put(new JSONObject(), "recipe_id", RECIPE), "inputs", new JSONArray());
            return new Claimed(task, phone.device(), task, 2, Kind.LOOKUP, NOW, command.expires(), command.nonce(), args);
        }
        @Override public Instant claimedAt(Phone expected, Queued selected) { return NOW; }
        @Override public void upload(Phone expected, SignedDeviceResult signed) { uploads.add(signed); }
        @Override public AutoCloseable subscribe(Phone expected, Runnable wake) { return () -> {}; }
    }

    private static final class Fixture implements AutoCloseable {
        final LookupWindow.Approval approval;
        final FakeClock clock = new FakeClock();
        final AtomicInteger opened = new AtomicInteger(), closed = new AtomicInteger(), ended = new AtomicInteger(),
                reads = new AtomicInteger();
        long elapsed = 420L;
        volatile boolean unlocked = true;
        CompletableFuture<String> read = CompletableFuture.completedFuture("Fixture summary");
        Runnable prepareRead = () -> {};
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
                prepareRead.run();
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
