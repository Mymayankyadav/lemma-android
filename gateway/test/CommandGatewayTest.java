package io.github.mymayankyadav.lemma.gateway;

import static io.github.mymayankyadav.lemma.gateway.CommandGateway.*;
import static io.github.mymayankyadav.lemma.gateway.WireValues.put;

import io.github.mymayankyadav.lemma.gateway.keys.SignedDeviceResult;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import org.json.JSONArray;
import org.json.JSONObject;

/** Fake Core and phone kit. Assertions are against routed and uploaded work at the gateway boundary. */
public final class CommandGatewayTest {
    static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    static final UUID OWNER = id(1), DEVICE = id(2), KEY = id(3), AUTH = id(4), SESSION = id(5),
            CLIENT = id(6), GRANT = id(7), COMMAND = id(8), OTHER = id(9);
    static final Phone PHONE = new Phone(OWNER, DEVICE, KEY, AUTH);
    static final Permit DRIVE = new Permit(Mode.DRIVE, SESSION, CLIENT, GRANT, 2L, NOW.plusSeconds(30));
    static final Grant GOOD_GRANT = new Grant(GRANT, CLIENT, "life.browser", 2L,
            NOW.minusSeconds(10), NOW.plusSeconds(30), false);
    static final Session GOOD_SESSION = new Session(SESSION, DEVICE, KEY, CLIENT, Mode.DRIVE, 2L, "active",
            NOW.plusSeconds(30));
    static final Policy GOOD_POLICY = new Policy(true, 2L);
    static final Queued GOOD = new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 1, 1, Kind.SNAPSHOT,
            NOW.minusSeconds(1), NOW.plusSeconds(20), "test-nonce");

    public static void main(String[] args) throws Exception {
        queuedOwnerIntentCannotCrossSiblingStop();
        connectionFollowsAWindow();
        idleWindowEndsOnExpiryAndSignOut();
        rejectionsBeforeClaim();
        driveV3IsBoundToTheCurrentCommand();
        pausedDriveV3ExcludesPageContent();
        watchRejectsWritesBeforeClaim();
        BrowserViewStepsTest.main(args);
        watchViewActsRequireMatchingSessionAndLiveWindow();
        watchViewReceiptsReachCoreOnce();
        watchRejectsInvalidViewReceipt();
        watchPauseCancelsUnfinishedReceipt();
        refusesTamperedClaimAndBadSignature();
        signsAndUploadsOnlyOnce();
        signedCompletionUsesCoreTime();
        transientClaimClockReadDoesNotLoseOrRepeatAnAction();
        repeatedClockFailuresResumeTheAcquiredAction();
        rateLimitedClockReadResumesTheAcquiredAction();
        terminalClockRejectionDoesNotExecuteAnAction();
        completedAuditDoesNotWaitForAnOldClaimClock();
        futureAuditRetriesOnlyTheExactSignedReceipt();
        stopCancelsFutureAuditRetry();
        ordinaryResultConflictRemainsTerminal();
        recoveredClockCannotRunARevokedAction();
        stopCancelsClaimClockRecovery();
        overlappingLookupsRouteByGrant();
        heldLookupDoesNotDelayBrowser();
        lookupSignsThePerCommandSession();
        lookupAndTabRefusalsHaveTheirContractFields();
        lostResponseRetriesExactSignedResult();
        unavailableCoreDoesNotRouteWork();
        duplicateNonceWithDifferentId();
        takeoverReportsOnlyTheAppliedStep();
        pauseDoesNotReportPageData();
        stopCancelsPausedActionReceipt();
        stopDrill();
        stopInvalidatesPendingApprovalAfterPause();
        stopInvalidatesTheFirstApprovedLookup();
        stopWhileClaimIsInFlight();
        disabledPolicyAllowsItsGenerationAfterReenable();
        ownerlessStopAfterPolicyReenabled();
        stopPushFollowsVerifiedEpochAfterBinding();
        ownerlessStopWhenPolicyIsUnavailable();
        ownerlessStopWhilePolicyReadStalls();
        stopWakeDuringPolicyReadIsChecked();
        stopReceiptRequiresConfirmedEpoch();
        wrongAndStalePushes();
        ruleReadRejectsMembershipFromAnotherRevision();
        System.out.println("A6_GATEWAY_PASS");
    }

    static void queuedOwnerIntentCannotCrossSiblingStop() throws Exception {
        for (String operation : List.of("start-before-first-enrollment", "give-back")) {
            var owner = new OwnerIntentFence();
            var tap = owner.capture();
            var queued = new java.util.ArrayList<Runnable>();
            var writes = new AtomicInteger();
            var future = OwnerIntentFence.submit(tap, queued::add, () -> writes.incrementAndGet());
            owner.revoke(); // Lookup Stop or a fallback Stop push, while browser work is held.
            queued.remove(0).run();
            check(future.isCompletedExceptionally() && writes.get() == 0,
                    operation + " performed Core I/O after another window stopped its owner tap");
            try (var fake = new Fixture()) {
                try {
                    fake.gateway.beginAuthorization(tap);
                    throw new AssertionError("a stopped pre-enrollment tap obtained a fresh authorization");
                } catch (IllegalStateException expected) {}
                var freshTap = owner.capture();
                var approved = fake.gateway.beginAuthorization(freshTap).complete(DRIVE);
                var window = fake.gateway.open(approved, fake.recipient);
                owner.revoke(); // Also invalidate an already-minted permit before local teardown runs.
                check(!approved.current() && !window.active(), "the native intent was dropped after Core approval");
                window.close();
            }
        }
    }

    static void connectionFollowsAWindow() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.gateway.wake();
            check(fixture.core.opened.get() == 0, "FCM wake must not create a realtime connection");
            var window = fixture.open();
            check(fixture.core.opened.get() == 1, "window opens one connection");
            window.close();
            check(fixture.core.closed.get() == 1, "window closes its connection");
        }
    }

    static void idleWindowEndsOnExpiryAndSignOut() throws Exception {
        try (var fixture = new Fixture(Clock.systemUTC())) {
            var window = fixture.open(new Permit(Mode.DRIVE, SESSION, CLIENT, GRANT, 2,
                    Instant.now().plusMillis(450)), fixture.recipient);
            check(window.active(), "test did not start an authorized window");
            check(fixture.stops.poll(2, TimeUnit.SECONDS) != null && fixture.core.closed.get() == 1
                    && !window.active(), "idle Realtime survived window expiry");
        }
        try (var fixture = new Fixture()) {
            var window = fixture.open();
            check(fixture.core.polls.poll(2, TimeUnit.SECONDS) != null, "initial pending read did not run");
            fixture.core.signedIn = false;
            check(fixture.stops.poll(3, TimeUnit.SECONDS) != null && fixture.core.closed.get() == 1
                    && !window.active(), "idle Realtime survived sign-out");
            fixture.noEffects();
        }
    }

    static void driveV3IsBoundToTheCurrentCommand() throws Exception {
        for (Kind kind : List.of(Kind.ACT, Kind.SNAPSHOT, Kind.SCREENSHOT)) {
            Queued command = new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 1, 3,
                    kind, GOOD.issued(), GOOD.expires(), GOOD.nonce());
            try (var fixture = new Fixture()) {
                fixture.core.commands = List.of(command);
                fixture.result = new CompletableFuture<>();
                fixture.open();
                var work = fixture.work.poll(3, TimeUnit.SECONDS);
                check(work != null && work.claim().kind() == kind && work.claim().protocol() == 3,
                        "unexpected v3 claim");
                JSONObject payload = json("kind", kind == Kind.ACT ? "steps" : kind.name().toLowerCase(java.util.Locale.ROOT));
                if (kind == Kind.SCREENSHOT) {
                    payload.put("screenshot", json("id", "s1")).put("image", json("mime", "image/jpeg").put("bytes", 4));
                    var envelope = json("payload", payload).put("image_base64", "iVBORw==");
                    check(Outcome.screenshot(work, envelope).status().equals("refused"), "accepted PNG bytes");
                    fixture.result.complete(Outcome.screenshot(work, envelope.put("image_base64", "/9j/2Q==")));
                } else {
                    fixture.result.complete(Outcome.done(payload));
                }
                var signed = fixture.core.uploads.poll(3, TimeUnit.SECONDS);
                check(signed != null && signed.context().sessionId().equals(SESSION)
                        && signed.context().commandId().equals(COMMAND), "unsigned v3 result");
                var result = new JSONObject(new String(signed.resultUtf8(), StandardCharsets.UTF_8));
                check(result.getInt("protocol_version") == 3 && result.getJSONObject("payload").toString().equals(payload.toString())
                        && (kind == Kind.SCREENSHOT ? "/9j/2Q==".equals(result.opt("image_base64"))
                        : !result.has("image_base64")), "image must be signed beside payload");
                fixture.core.broadcast();
                fixture.refused(Refusal.NONCE);
                check(fixture.signed.get() == 1 && fixture.ran.get() == 1, "v3 command replayed");
            }
            try (var fixture = new Fixture()) {
                fixture.core.commands = List.of(command);
                fixture.core.mutate = claim -> new Claimed(COMMAND, DEVICE, SESSION, 1, kind, claim.issued(),
                        claim.expires(), claim.nonce(), claim.args());
                fixture.open();
                fixture.refused(Refusal.CLAIM);
                check(fixture.ran.get() == 0 && fixture.signed.get() == 0, "accepted downgraded claim");
            }
            try (var fixture = new Fixture()) {
                fixture.core.commands = List.of(command);
                fixture.open(new Permit(Mode.WATCH, SESSION, CLIENT, GRANT, 2, DRIVE.ends()), fixture.recipient);
                fixture.refused(Refusal.SESSION);
                fixture.noEffects();
            }
            reject(new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 1, 3,
                    kind, GOOD.issued(), NOW, GOOD.nonce()), Refusal.EXPIRED);
        }
        reject(new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 1, 1,
                Kind.SCREENSHOT, GOOD.issued(), GOOD.expires(), GOOD.nonce()), Refusal.VERSION);
        reject(new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 1, 3,
                Kind.HISTORY, GOOD.issued(), GOOD.expires(), GOOD.nonce()), Refusal.VERSION);
        try (var fixture = new Fixture()) {
            fixture.core.commands = List.of(new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 1, 3,
                    Kind.SCREENSHOT, GOOD.issued(), GOOD.expires(), GOOD.nonce()));
            fixture.result = new CompletableFuture<>();
            fixture.open();
            var work = fixture.work.poll(3, TimeUnit.SECONDS);
            check(work != null, "missing v3 read");
            fixture.gateway.stopLocal();
            fixture.result.complete(Outcome.done(json("kind", "screenshot")));
            check(!work.active().getAsBoolean() && fixture.core.uploads.poll(200, TimeUnit.MILLISECONDS) == null,
                    "Stop leaked a screenshot");
        }
    }

    static void pausedDriveV3ExcludesPageContent() throws Exception {
        var queued = new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 1, 3, Kind.ACT,
                GOOD.issued(), GOOD.expires(), GOOD.nonce());
        var args = json("steps", new JSONArray().put(json("kind", "back")).put(json("kind", "reload")));
        var claim = new Claimed(COMMAND, DEVICE, SESSION, 3, Kind.ACT, queued.issued(), queued.expires(), queued.nonce(), args);
        var changed = json("title", true).put("url", true).put("content", true);
        var first = json("step_index", 0).put("outcome", "applied").put("changed", changed).put("settled", true);
        var last = json("step_index", 1).put("outcome", "paused").put("changed", changed)
                .put("settled", false).put("code", "human_check");
        var rows = new JSONArray().put(first).put(last);
        var payload = json("kind", "steps").put("results", rows);
        var outcome = new Outcome("paused", payload);
        check(ResultWire.stepReceipt(claim, ResultWire.encode(queued, outcome, NOW)), "lost v3 pause statuses");
        payload.put("page", json("title", "Private page data"));
        check(!ResultWire.stepReceipt(claim, ResultWire.encode(queued, outcome, NOW)), "v3 pause disclosed page");
        payload.remove("page");
        changed.put("title", "Private page data");
        check(!ResultWire.stepReceipt(claim, ResultWire.encode(queued, outcome, NOW)), "v3 pause disclosed text as flags");
        changed.put("title", false);
        last.put("code", "private");
        check(!ResultWire.stepReceipt(claim, ResultWire.encode(queued, outcome, NOW)), "v3 pause disclosed a free-text code");

        // Both actions completed before the guarded post-read became unavailable.
        var applied = json("step_index", 1).put("outcome", "applied").put("changed", changed).put("settled", false);
        rows.put(1, applied);
        check(ResultWire.stepReceipt(claim, ResultWire.encode(queued, outcome, NOW)), "lost full applied v3 pause");
        check(!ResultWire.stepReceipt(claim, ResultWire.encode(queued, Outcome.done(payload), NOW)),
                "post-pause drain accepted done");
        payload.put("page", json("title", "Private"));
        check(!ResultWire.stepReceipt(claim, ResultWire.encode(queued, outcome, NOW)), "complete pause disclosed page");
        payload.remove("page");
        applied.put("code", "owner_required");
        check(!ResultWire.stepReceipt(claim, ResultWire.encode(queued, outcome, NOW)), "applied step carried a code");
        applied.remove("code");
        applied.put("step_index", 0);
        check(!ResultWire.stepReceipt(claim, ResultWire.encode(queued, outcome, NOW)), "duplicate step index");
        applied.put("step_index", 1);
        args.getJSONArray("steps").getJSONObject(1).put("kind", "secure_fill");
        check(!ResultWire.stepReceipt(claim, ResultWire.encode(queued, outcome, NOW)), "secure fill marked applied");
    }

    static void rejectionsBeforeClaim() throws Exception {
        reject(new Queued(COMMAND, OTHER, DEVICE, KEY, SESSION, GRANT, 2, 1, 1, GOOD.kind(),
                GOOD.issued(), GOOD.expires(), GOOD.nonce()), Refusal.DEVICE);
        reject(new Queued(COMMAND, OWNER, OTHER, KEY, SESSION, GRANT, 2, 1, 1, GOOD.kind(),
                GOOD.issued(), GOOD.expires(), GOOD.nonce()), Refusal.DEVICE);
        reject(new Queued(COMMAND, OWNER, DEVICE, OTHER, SESSION, GRANT, 2, 1, 1, GOOD.kind(),
                GOOD.issued(), GOOD.expires(), GOOD.nonce()), Refusal.DEVICE);
        reject(new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 1, 2, GOOD.kind(),
                GOOD.issued(), GOOD.expires(), GOOD.nonce()), Refusal.VERSION);
        reject(new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 0, 1, GOOD.kind(),
                GOOD.issued(), GOOD.expires(), GOOD.nonce()), Refusal.VERSION);
        for (Instant expiry : List.of(NOW, NOW.plusSeconds(301))) {
            reject(new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 1, 1, GOOD.kind(),
                    GOOD.issued(), expiry, GOOD.nonce()), Refusal.EXPIRED);
        }
        reject(new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 1, 1, GOOD.kind(),
                NOW.plusSeconds(4), GOOD.expires(), GOOD.nonce()), Refusal.EXPIRED);
        reject(new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 1, 1, GOOD.kind(),
                GOOD.issued(), GOOD.expires(), "bad nonce"), Refusal.NONCE);
        reject(new Queued(COMMAND, OWNER, DEVICE, KEY, OTHER, GRANT, 2, 1, 1, GOOD.kind(),
                GOOD.issued(), GOOD.expires(), GOOD.nonce()), Refusal.SESSION);
        reject(new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 1, 1, 1, GOOD.kind(),
                GOOD.issued(), GOOD.expires(), GOOD.nonce()), Refusal.POLICY);
        try (var fixture = new Fixture()) {
            fixture.core.commands = List.of(GOOD);
            fixture.core.policy = null;
            fixture.open();
            fixture.refused(Refusal.POLICY);
            check(fixture.core.claims.get() == 0, "policy read failure must block claim");
        }
        rejectAuthority(f -> new Authority(null, GOOD_SESSION, GOOD_GRANT), Refusal.POLICY);
        rejectAuthority(f -> new Authority(new Policy(false, 3L), GOOD_SESSION, GOOD_GRANT), Refusal.POLICY);
        rejectAuthority(f -> new Authority(GOOD_POLICY, null, GOOD_GRANT), Refusal.SESSION);
        rejectAuthority(f -> new Authority(GOOD_POLICY, new Session(SESSION, DEVICE, KEY, CLIENT, Mode.DRIVE, 2,
                "paused", GOOD_SESSION.ends()), GOOD_GRANT), Refusal.SESSION);
        rejectAuthority(f -> new Authority(GOOD_POLICY, new Session(SESSION, DEVICE, KEY, CLIENT, Mode.DRIVE, 2,
                "active", NOW), GOOD_GRANT), Refusal.SESSION);
        rejectAuthority(f -> new Authority(GOOD_POLICY, new Session(SESSION, OTHER, KEY, CLIENT, Mode.DRIVE, 2,
                "active", GOOD_SESSION.ends()), GOOD_GRANT), Refusal.SESSION);
        rejectAuthority(f -> new Authority(GOOD_POLICY, new Session(SESSION, DEVICE, OTHER, CLIENT, Mode.DRIVE, 2,
                "active", GOOD_SESSION.ends()), GOOD_GRANT), Refusal.SESSION);
        rejectAuthority(f -> new Authority(GOOD_POLICY, new Session(SESSION, DEVICE, KEY, CLIENT, Mode.WATCH, 2,
                "active", GOOD_SESSION.ends()), GOOD_GRANT), Refusal.SESSION);
        rejectAuthority(f -> new Authority(GOOD_POLICY, GOOD_SESSION, null), Refusal.GRANT);
        for (Grant invalid : List.of(
                new Grant(OTHER, CLIENT, "life.browser", 2, GOOD_GRANT.begins(), GOOD_GRANT.ends(), false),
                new Grant(GRANT, OTHER, "life.browser", 2, GOOD_GRANT.begins(), GOOD_GRANT.ends(), false),
                new Grant(GRANT, CLIENT, "life.watch", 2, GOOD_GRANT.begins(), GOOD_GRANT.ends(), false),
                new Grant(GRANT, CLIENT, "life.browser", 1, GOOD_GRANT.begins(), GOOD_GRANT.ends(), false),
                new Grant(GRANT, CLIENT, "life.browser", 2, NOW.plusSeconds(1), GOOD_GRANT.ends(), false),
                new Grant(GRANT, CLIENT, "life.browser", 2, GOOD_GRANT.begins(), NOW, false),
                new Grant(GRANT, CLIENT, "life.browser", 2, GOOD_GRANT.begins(), GOOD_GRANT.ends(), true))) {
            rejectAuthority(f -> new Authority(GOOD_POLICY, GOOD_SESSION, invalid), Refusal.GRANT);
        }
    }

    static void reject(Queued command, Refusal expected) throws Exception {
        try (var fixture = new Fixture()) {
            fixture.core.commands = List.of(command);
            fixture.open();
            fixture.refused(expected);
            fixture.noEffects();
        }
    }

    private static final Permit WATCH = new Permit(Mode.WATCH, SESSION, CLIENT, GRANT, 2, GOOD_GRANT.ends());
    private static final Authority WATCH_AUTHORITY = new Authority(GOOD_POLICY,
            new Session(SESSION, DEVICE, KEY, CLIENT, Mode.WATCH, 2, "active", GOOD_SESSION.ends()),
            new Grant(GRANT, CLIENT, Mode.WATCH.scope, 2, GOOD_GRANT.begins(), GOOD_GRANT.ends(), false));

    static void watchRejectsWritesBeforeClaim() throws Exception {
        for (Kind kind : List.of(Kind.ACT, Kind.TAB)) {
            try (var fixture = new Fixture()) {
                fixture.core.authority = WATCH_AUTHORITY;
                fixture.core.commands = List.of(new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT,
                        2, 1, kind == Kind.TAB ? 2 : 1, kind, GOOD.issued(), GOOD.expires(), GOOD.nonce()));
                fixture.open(WATCH, fixture.recipient);
                fixture.refused(Refusal.SESSION);
                if (kind == Kind.TAB) {
                    fixture.noEffects();
                } else {
                    // Steps are visible only after claiming. This original empty-args ACT is still refused.
                    check(fixture.core.claims.get() == 1 && fixture.ran.get() == 0 && fixture.signed.get() == 0
                            && fixture.core.uploads.isEmpty(), "empty Watch ACT escaped claim validation");
                }
            }
        }
    }

    private static JSONObject viewArgs() throws Exception {
        return new JSONObject().put("steps", new JSONArray()
                .put(new JSONObject().put("kind", "say").put("text", "Look at the total"))
                .put(new JSONObject().put("kind", "scroll_to").put("element_id", "pm:total")));
    }

    private static void queueWatch(Fixture fixture, UUID session, UUID claimedSession, JSONObject args) {
        fixture.core.authority = WATCH_AUTHORITY;
        fixture.core.commands = List.of(new Queued(COMMAND, OWNER, DEVICE, KEY, session, GRANT,
                2, 1, 1, Kind.ACT, GOOD.issued(), GOOD.expires(), GOOD.nonce()));
        fixture.core.claim = command -> new Claimed(COMMAND, DEVICE, claimedSession, 1, Kind.ACT,
                command.issued(), command.expires(), command.nonce(), args);
    }

    static void watchViewActsRequireMatchingSessionAndLiveWindow() throws Exception {
        try (var fixture = new Fixture()) {
            var args = viewArgs();
            args.getJSONArray("steps").put(new JSONObject().put("kind", "click").put("target_ref", "e1"));
            queueWatch(fixture, SESSION, SESSION, args);
            fixture.open(WATCH, fixture.recipient);
            fixture.refused(Refusal.SESSION);
            check(fixture.core.claims.get() == 1 && fixture.ran.get() == 0 && fixture.signed.get() == 0
                    && fixture.core.attempts.get() == 0, "a view prefix in a mixed ACT escaped");
        }
        for (UUID queuedSession : new UUID[]{OTHER, SESSION}) {
            try (var fixture = new Fixture()) {
                queueWatch(fixture, queuedSession, OTHER, viewArgs());
                fixture.open(WATCH, fixture.recipient);
                fixture.refused(Refusal.SESSION);
                check(fixture.core.claims.get() == (SESSION.equals(queuedSession) ? 1 : 0) && fixture.ran.get() == 0
                        && fixture.signed.get() == 0 && fixture.core.attempts.get() == 0, "foreign session escaped");
            }
        }
        var release = new CountDownLatch(1);
        try (var fixture = new Fixture()) {
            queueWatch(fixture, SESSION, SESSION, viewArgs());
            var claim = fixture.core.claim;
            var entered = new CountDownLatch(1);
            fixture.core.claim = command -> {
                entered.countDown();
                await(release);
                return claim.apply(command);
            };
            var window = fixture.open(WATCH, fixture.recipient);
            check(entered.await(2, TimeUnit.SECONDS), "Watch claim did not start");
            fixture.gateway.stopLocal();
            release.countDown();
            fixture.refused(Refusal.STOPPED);
            check(!window.active() && fixture.ran.get() == 0 && fixture.signed.get() == 0
                    && fixture.core.attempts.get() == 0, "a late view claim survived Stop");
        } finally {
            release.countDown();
        }
    }

    private static Outcome viewOutcome(String status, JSONArray rows) {
        return new Outcome(status, put(put(new JSONObject(), "kind", "steps"), "results", rows));
    }

    private static JSONObject viewRow(int index, String status) {
        return put(put(new JSONObject(), "step_index", index), "outcome", status);
    }

    static void watchViewReceiptsReachCoreOnce() throws Exception {
        var rows = new JSONArray().put(viewRow(0, "applied")).put(viewRow(1, "applied"));
        for (var outcome : List.of(viewOutcome("done", rows),
                viewOutcome("refused", new JSONArray().put(put(viewRow(0, "refused"), "code", "secure_field"))),
                viewOutcome("paused", new JSONArray().put(viewRow(0, "applied")).put(viewRow(1, "paused"))),
                viewOutcome("stale_ref", new JSONArray().put(viewRow(0, "stale_ref"))))) {
            try (var fixture = new Fixture()) {
                queueWatch(fixture, SESSION, SESSION, viewArgs());
                fixture.result = CompletableFuture.completedFuture(outcome);
                fixture.open(WATCH, fixture.recipient);
                var receipt = fixture.core.uploads.poll(2, TimeUnit.SECONDS);
                var work = fixture.work.poll(2, TimeUnit.SECONDS);
                check(receipt != null && work != null && WATCH.equals(work.permit())
                        && ResultWire.viewReceipt(work.claim(), receipt.resultUtf8()), "Watch receipt was lost");
                var wire = new JSONObject(new String(receipt.resultUtf8(), StandardCharsets.UTF_8));
                check(wire.getInt("protocol_version") == 1 && wire.getString("outcome").equals(outcome.status())
                        && wire.getString("command_id").equals(COMMAND.toString())
                        && wire.getJSONObject("payload").toString().equals(outcome.payload().toString())
                        && SESSION.equals(receipt.context().sessionId()), "wrong signed Watch ACT result");
                fixture.core.broadcast();
                fixture.refused(Refusal.NONCE);
                check(fixture.core.claims.get() == 1 && fixture.ran.get() == 1 && fixture.signed.get() == 1
                        && fixture.core.attempts.get() == 1, "Watch view ACT ran or uploaded twice");
            }
        }
    }

    static void watchRejectsInvalidViewReceipt() throws Exception {
        for (var outcome : List.of(viewOutcome("done", new JSONArray().put(viewRow(0, "applied"))),
                viewOutcome("refused", new JSONArray().put(viewRow(0, "applied"))),
                viewOutcome("refused", new JSONArray().put(put(viewRow(0, "refused"), "code", "invalid_request"))),
                viewOutcome("refused", new JSONArray().put(put(viewRow(0, "refused"), "text", "page data"))))) {
            try (var fixture = new Fixture()) {
                queueWatch(fixture, SESSION, SESSION, viewArgs());
                fixture.result = CompletableFuture.completedFuture(outcome);
                fixture.open(WATCH, fixture.recipient);
                fixture.refused(Refusal.RESULT);
                check(fixture.ran.get() == 1 && fixture.signed.get() == 0 && fixture.core.attempts.get() == 0,
                        "gateway signed a malformed Watch receipt");
            }
        }
        try (var fixture = new Fixture()) {
            queueWatch(fixture, SESSION, SESSION, viewArgs());
            fixture.result = new CompletableFuture<>();
            fixture.result.completeExceptionally(new IOException("view audit unavailable"));
            fixture.open(WATCH, fixture.recipient);
            fixture.refused(Refusal.RESULT);
            check(fixture.ran.get() == 1 && fixture.signed.get() == 0 && fixture.core.attempts.get() == 0,
                    "an unrecorded view outcome was signed");
        }
    }

    static void watchPauseCancelsUnfinishedReceipt() throws Exception {
        try (var fixture = new Fixture()) {
            queueWatch(fixture, SESSION, SESSION, viewArgs());
            fixture.result = new CompletableFuture<>();
            var window = fixture.open(WATCH, fixture.recipient);
            var work = fixture.work.poll(2, TimeUnit.SECONDS);
            check(work != null, "Watch ACT never reached its recipient");
            window.pause();
            check(!work.active().getAsBoolean() && !window.active(), "Watch activity survived pause");
            fixture.result.complete(viewOutcome("done", new JSONArray().put(viewRow(0, "applied")).put(viewRow(1, "applied"))));
            check(fixture.core.uploads.poll(350, TimeUnit.MILLISECONDS) == null && fixture.signed.get() == 0,
                    "Watch received the Drive-only parked receipt exception");
        }
    }

    static void rejectAuthority(UnaryOperator<Authority> edit, Refusal expected) throws Exception {
        try (var fixture = new Fixture()) {
            fixture.core.commands = List.of(GOOD);
            fixture.core.authority = edit.apply(fixture.core.authority);
            fixture.open();
            fixture.refused(expected);
            fixture.noEffects();
        }
    }

    static void refusesTamperedClaimAndBadSignature() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.core.commands = List.of(GOOD);
            fixture.core.claim = command -> new Claimed(OTHER, DEVICE, SESSION, 1, command.kind(),
                    command.issued(), command.expires(), command.nonce(), new JSONObject());
            fixture.open();
            fixture.refused(Refusal.CLAIM);
            check(fixture.ran.get() == 0, "drifted claim reached kit");
            check(fixture.core.uploads.isEmpty(), "drifted claim got signed");
        }
        try (var fixture = new Fixture()) {
            fixture.core.commands = List.of(GOOD);
            fixture.core.claim = command -> null;
            fixture.open();
            fixture.refused(Refusal.CLAIM);
            check(fixture.ran.get() == 0 && fixture.core.uploads.isEmpty(), "a missing atomic claim reached the kit");
        }
        try (var fixture = new Fixture()) {
            fixture.core.commands = List.of(GOOD);
            fixture.signingBroken = true;
            fixture.open();
            fixture.refused(Refusal.RESULT);
            check(fixture.ran.get() == 1, "authorized command should reach the kit");
            check(fixture.core.uploads.isEmpty(), "signer failure must not upload");
        }
        try (var fixture = new Fixture()) {
            fixture.core.commands = List.of(GOOD);
            fixture.changeReceipt = receipt -> new SignedDeviceResult(receipt.context(),
                    "{}".getBytes(StandardCharsets.UTF_8), receipt.signatureDer());
            fixture.open();
            fixture.refused(Refusal.RESULT);
            check(fixture.core.uploads.isEmpty(), "a receipt with changed bytes escaped the signer boundary");
        }
    }

    static void signsAndUploadsOnlyOnce() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.core.commands = List.of(GOOD);
            fixture.open();
            var receipt = fixture.core.uploads.poll(2, TimeUnit.SECONDS);
            check(receipt != null, "Core did not receive a result");
            check(receipt.context().equals(new SignedDeviceResult.Context(OWNER, DEVICE, COMMAND, SESSION)),
                    "wrong A5 frame binding");
            var result = new JSONObject(new String(receipt.resultUtf8(), StandardCharsets.UTF_8));
            check(result.getString("command_id").equals(COMMAND.toString())
                    && result.getJSONObject("payload").getString("code").equals("unsupported"),
                    "signed bytes did not match the uploaded result");
            fixture.core.broadcast();
            fixture.refused(Refusal.NONCE);
            check(fixture.ran.get() == 1 && fixture.core.claims.get() == 1, "command ran twice");
        }
    }

    static void signedCompletionUsesCoreTime() throws Exception {
        try (var fixture = new Fixture(Clock.fixed(NOW.plusSeconds(2), ZoneOffset.UTC))) {
            fixture.core.commands = List.of(GOOD);
            fixture.open();
            var receipt = fixture.core.uploads.poll(2, TimeUnit.SECONDS);
            check(receipt != null, "missing completion");
            var wire = new JSONObject(new String(receipt.resultUtf8(), StandardCharsets.UTF_8));
            var completed = Instant.parse(wire.getString("completed_at"));
            check(completed.equals(NOW), "completion fell outside Core's claim-to-upload second: " + completed);
        }
    }

    static void transientClaimClockReadDoesNotLoseOrRepeatAnAction() throws Exception {
        try (var fixture = new Fixture()) {
            queueTwoStepAct(fixture);
            fixture.result = CompletableFuture.completedFuture(partialAct());
            fixture.core.unavailableClockReads = 2;
            fixture.open();
            var receipt = fixture.core.uploads.poll(2, TimeUnit.SECONDS);
            check(receipt != null && fixture.ran.get() == 1 && fixture.core.claims.get() == 1
                    && fixture.core.clockReads.get() == 3,
                    "a temporary Core outage lost or repeated a claimed ACT");
        }
    }

    static void stopCancelsClaimClockRecovery() throws Exception {
        try (var fixture = new Fixture()) {
            queueTwoStepAct(fixture);
            fixture.result = CompletableFuture.completedFuture(partialAct());
            fixture.core.unavailableClockReads = Integer.MAX_VALUE;
            fixture.open();
            check(fixture.core.failedClockRead.await(2, TimeUnit.SECONDS), "the clock outage was not reached");
            fixture.gateway.stopLocal();
            fixture.core.unavailableClockReads = 0;
            check(fixture.work.poll(350, TimeUnit.MILLISECONDS) == null && fixture.core.uploads.isEmpty(),
                    "the claimed ACT ran after Stop when the clock endpoint recovered");
        }
    }

    static void repeatedClockFailuresResumeTheAcquiredAction() throws Exception {
        try (var fixture = new Fixture(Clock.fixed(NOW.plusSeconds(2), ZoneOffset.UTC))) {
            queueTwoStepAct(fixture);
            fixture.result = CompletableFuture.completedFuture(partialAct());
            var act = fixture.core.commands.get(0);
            var claim = fixture.core.claim;
            fixture.core.claim = command -> {
                fixture.core.commands = List.of(); // Core removes a claimed command from its pending feed.
                return claim.apply(command);
            };
            fixture.core.unavailableClockReads = 2;
            fixture.open();
            check(fixture.core.clockOutages.await(4, TimeUnit.SECONDS), "expected two failed clock reads");
            check(fixture.ran.get() == 0 && fixture.core.commands.isEmpty(), "ACT ran before its timestamp was known");
            var receipt = fixture.core.uploads.poll(4, TimeUnit.SECONDS);
            check(receipt != null && receipt.context().commandId().equals(act.id())
                    && fixture.core.claims.get() == 1 && fixture.ran.get() == 1 && fixture.signed.get() == 1,
                    "two clock outages stranded or repeated the acquired ACT");
            var wire = new JSONObject(new String(receipt.resultUtf8(), StandardCharsets.UTF_8));
            check("handed_over".equals(wire.getString("outcome")), "the ACT step receipt was lost");
            check(Instant.parse(wire.getString("completed_at")).equals(NOW), "recovery used the handset clock");
        }
    }

    static void rateLimitedClockReadResumesTheAcquiredAction() throws Exception {
        try (var fixture = new Fixture()) {
            queueTwoStepAct(fixture);
            fixture.result = CompletableFuture.completedFuture(partialAct());
            var claim = fixture.core.claim;
            fixture.core.claim = command -> {
                fixture.core.commands = List.of();
                return claim.apply(command);
            };
            fixture.core.unavailableClockReads = 1;
            fixture.core.clockFailureStatus = 429;
            fixture.open();
            var receipt = fixture.core.uploads.poll(3, TimeUnit.SECONDS);
            check(receipt != null && fixture.core.commands.isEmpty()
                    && fixture.core.clockReads.get() == 2 && fixture.core.claims.get() == 1
                    && fixture.ran.get() == 1 && fixture.signed.get() == 1,
                    "rate limiting the clock stranded or repeated an acquired ACT");
        }
    }

    static void terminalClockRejectionDoesNotExecuteAnAction() throws Exception {
        for (int status : List.of(403, 409)) {
            try (var fixture = new Fixture()) {
                queueTwoStepAct(fixture);
                fixture.core.unavailableClockReads = Integer.MAX_VALUE;
                fixture.core.clockFailureStatus = status;
                fixture.open();
                fixture.refused(Refusal.UNAVAILABLE);
                check(fixture.work.poll(350, TimeUnit.MILLISECONDS) == null
                        && fixture.core.clockReads.get() == 1 && fixture.core.uploads.isEmpty(),
                        "a terminal clock response was retried or executed an ACT: " + status);
            }
        }
    }

    static void completedAuditDoesNotWaitForAnOldClaimClock() throws Exception {
        // The claim's clock is old after network transit and a long owner interaction.
        // The synchronized phone has already performed the fill, 1.5 seconds before expiry.
        Clock current = tickingFrom(NOW.plusMillis(18_500));
        try (var fixture = new Fixture(current)) {
            Instant performed = current.instant();
            queueAuditedAct(fixture, performed);
            fixture.core.uploadCheck = receipt -> {
                Instant completed = completion(receipt);
                check(!completed.isBefore(performed.truncatedTo(java.time.temporal.ChronoUnit.SECONDS))
                        && !completed.isAfter(current.instant())
                        && current.instant().isBefore(GOOD.expires()),
                        "the receipt fell outside Core's audit/completion/expiry bounds");
            };
            fixture.open();
            var receipt = fixture.core.uploads.poll(3, TimeUnit.SECONDS);
            check(receipt != null && fixture.ran.get() == 1 && fixture.signed.get() == 1
                    && fixture.core.attempts.get() == 1,
                    "waiting for the old claim clock lost a completed near-expiry ACT");
            var wire = new JSONObject(new String(receipt.resultUtf8(), StandardCharsets.UTF_8));
            check(wire.getJSONObject("payload").getJSONArray("audit").getJSONObject(0)
                    .getString("performed_at").equals(performed.toString()), "the precise audit time was changed");
        }
    }

    static void futureAuditRetriesOnlyTheExactSignedReceipt() throws Exception {
        for (boolean delayedConflict : List.of(false, true)) {
            try (var fixture = new Fixture(Clock.fixed(NOW.plusSeconds(2), ZoneOffset.UTC))) {
                queueAuditedAct(fixture, NOW.plusSeconds(1));
                Clock server = tickingFrom(NOW);
                fixture.core.uploadCheck = receipt -> {
                    if (fixture.core.attempts.get() == 1) {
                        check(completion(receipt).equals(NOW.plusSeconds(1)), "audit second was lost");
                        if (delayedConflict) {
                            try {
                                Thread.sleep(1_100);
                            } catch (InterruptedException stopped) {
                                Thread.currentThread().interrupt();
                                throw new IOException(stopped);
                            }
                        }
                        throw new CoreAccess.Unavailable(409);
                    }
                    check(receipt == fixture.core.firstReceipt, "clock recovery re-signed the ACT");
                    check(!completion(receipt).isAfter(server.instant()),
                            "the future receipt was retried before Core could accept it");
                };
                fixture.open();
                var receipt = fixture.core.uploads.poll(4, TimeUnit.SECONDS);
                check(receipt != null && fixture.core.attempts.get() == 2
                        && fixture.core.claims.get() == 1 && fixture.ran.get() == 1 && fixture.signed.get() == 1,
                        "future audit recovery lost or repeated the ACT; delayed conflict=" + delayedConflict);
            }
        }
    }

    static void stopCancelsFutureAuditRetry() throws Exception {
        try (var fixture = new Fixture()) {
            queueAuditedAct(fixture, NOW.plusSeconds(1));
            var conflict = new CountDownLatch(1);
            fixture.core.uploadCheck = receipt -> {
                conflict.countDown();
                throw new CoreAccess.Unavailable(409);
            };
            fixture.open();
            check(conflict.await(2, TimeUnit.SECONDS), "the audit conflict was not reached");
            fixture.gateway.stopLocal();
            check(fixture.core.uploads.poll(1_200, TimeUnit.MILLISECONDS) == null
                    && fixture.core.attempts.get() == 1 && fixture.ran.get() == 1 && fixture.signed.get() == 1,
                    "Stop allowed a pending audit receipt to be uploaded again");
        }
    }

    static void ordinaryResultConflictRemainsTerminal() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.core.commands = List.of(GOOD);
            fixture.core.uploadCheck = receipt -> { throw new CoreAccess.Unavailable(409); };
            fixture.open();
            fixture.refused(Refusal.UNAVAILABLE);
            fixture.gateway.wake();
            fixture.refused(Refusal.NONCE);
            check(fixture.core.attempts.get() == 1 && fixture.ran.get() == 1 && fixture.signed.get() == 1,
                    "an ordinary terminal conflict was retried");
        }
    }

    private static void queueAuditedAct(Fixture fixture, Instant performed) {
        var step = put(put(put(new JSONObject(), "kind", "secure_fill"), "target_ref", "field"), "fill_kind", "code");
        var args = put(put(new JSONObject(), "snapshot_ref", "drive-snapshot"), "steps", new JSONArray().put(step));
        fixture.core.commands = List.of(new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 1, 1, Kind.ACT,
                GOOD.issued(), GOOD.expires(), GOOD.nonce()));
        fixture.core.mutate = claim -> new Claimed(claim.id(), claim.device(), claim.session(), claim.protocol(),
                claim.kind(), claim.issued(), claim.expires(), claim.nonce(), args);
        var row = put(put(new JSONObject(), "step_index", 0), "outcome", "filled");
        var audit = put(put(put(put(new JSONObject(), "step_index", 0), "event", "code_filled"),
                "origin", "https://example.invalid"), "performed_at", performed.toString());
        var payload = put(put(put(new JSONObject(), "kind", "steps"), "results", new JSONArray().put(row)),
                "audit", new JSONArray().put(audit));
        fixture.result = CompletableFuture.completedFuture(Outcome.done(payload));
    }

    private static Instant completion(SignedDeviceResult receipt) throws IOException {
        try {
            return Instant.parse(new JSONObject(new String(receipt.resultUtf8(), StandardCharsets.UTF_8))
                    .getString("completed_at"));
        } catch (org.json.JSONException malformed) {
            throw new IOException(malformed);
        }
    }

    private static Clock tickingFrom(Instant start) {
        return Clock.offset(Clock.systemUTC(), java.time.Duration.between(Instant.now(), start));
    }

    static void recoveredClockCannotRunARevokedAction() throws Exception {
        try (var fixture = new Fixture()) {
            queueTwoStepAct(fixture);
            fixture.core.unavailableClockReads = 2;
            fixture.open();
            check(fixture.core.clockOutages.await(4, TimeUnit.SECONDS), "expected two failed clock reads");
            fixture.core.commands = List.of();
            fixture.core.authority = new Authority(GOOD_POLICY, GOOD_SESSION, null);
            fixture.core.broadcast();
            fixture.refused(Refusal.GRANT);
            check(fixture.core.claims.get() == 1 && fixture.ran.get() == 0 && fixture.core.uploads.isEmpty(),
                    "a recovered clock revived revoked authority");
        }
    }

    static Queued lookup(UUID grant) {
        return new Queued(id(101), OWNER, DEVICE, KEY, id(102), grant, 2, 1, 2, Kind.LOOKUP,
                GOOD.issued(), GOOD.expires(), "lookup-nonce");
    }

    static Authority lookupAuthority(Queued lookup) {
        return new Authority(GOOD_POLICY, new Session(lookup.session(), DEVICE, KEY, CLIENT, Mode.LOOKUP,
                2, "active", GOOD_SESSION.ends()), new Grant(lookup.grant(), CLIENT, "life.lookup", 2,
                GOOD_GRANT.begins(), GOOD_GRANT.ends(), false));
    }

    static void overlappingLookupsRouteByGrant() throws Exception {
        try (var fixture = new Fixture()) {
            var older = new Permit(Mode.LOOKUP, null, CLIENT, GRANT, 2, NOW.plusSeconds(3600));
            var newer = new Permit(Mode.LOOKUP, null, CLIENT, OTHER, 2, NOW.plusSeconds(900));
            var first = fixture.open(older, fixture.recipient);
            var second = fixture.open(newer, fixture.recipient);
            var lookup = lookup(OTHER);
            fixture.core.authority = lookupAuthority(lookup);
            fixture.core.commands = List.of(lookup);
            fixture.gateway.wake();
            var receipt = fixture.core.uploads.poll(2, TimeUnit.SECONDS);
            check(receipt != null && fixture.work.remove().permit().equals(newer), "new grant missed its own command");
            second.close();
            check(first.active() && !second.active(), "closing the short grant ended the 60-minute window");
            fixture.gateway.stopLocal();
            check(!first.active(), "Stop left the 60-minute window open");
        }
    }

    static void heldLookupDoesNotDelayBrowser() throws Exception {
        try (var fixture = new Fixture()) {
            var lookup = lookup(OTHER);
            fixture.core.authority = lookupAuthority(lookup);
            fixture.core.commands = List.of(lookup);
            fixture.result = new CompletableFuture<>();
            fixture.open(new Permit(Mode.LOOKUP, null, CLIENT, OTHER, 2, DRIVE.ends()), fixture.recipient);
            check(fixture.work.poll(2, TimeUnit.SECONDS) != null, "lookup did not enter the renderer");
            fixture.core.authority = new Authority(GOOD_POLICY, GOOD_SESSION, GOOD_GRANT);
            fixture.core.commands = List.of(GOOD);
            fixture.open(DRIVE, new Recipient() {
                public CompletableFuture<Outcome> run(Work work) {
                    return CompletableFuture.completedFuture(Outcome.refused("unsupported"));
                }
                public void stopped() {}
            });
            var receipt = fixture.core.uploads.poll(2, TimeUnit.SECONDS);
            check(receipt != null && receipt.context().commandId().equals(COMMAND) && !fixture.result.isDone(),
                    "browser command waited for an independent lookup renderer");
            fixture.result.complete(Outcome.refused("unsupported"));
            var lookupResult = fixture.core.uploads.poll(2, TimeUnit.SECONDS);
            check(lookupResult != null && lookupResult.context().commandId().equals(lookup.id()),
                    "lookup receipt was lost after browser completion");
        }
    }

    static void lookupSignsThePerCommandSession() throws Exception {
        try (var fixture = new Fixture()) {
            var lookup = new Queued(COMMAND, OWNER, DEVICE, KEY, COMMAND, GRANT, 2, 1, 2, Kind.LOOKUP,
                    GOOD.issued(), GOOD.expires(), "lookup-nonce");
            fixture.core.commands = List.of(lookup);
            fixture.core.authority = new Authority(GOOD_POLICY, new Session(COMMAND, DEVICE, KEY, CLIENT,
                    Mode.LOOKUP, 2, "active", GOOD_SESSION.ends()), new Grant(GRANT, CLIENT, "life.lookup", 2,
                    GOOD_GRANT.begins(), GOOD_GRANT.ends(), false));
            fixture.open(new Permit(Mode.LOOKUP, null, CLIENT, GRANT, 2, DRIVE.ends()), fixture.recipient);
            var receipt = fixture.core.uploads.poll(2, TimeUnit.SECONDS);
            check(receipt != null && receipt.context().sessionId().equals(COMMAND) && fixture.ran.get() == 1,
                    "Lookup result must bind to Core's short command session under the active lookup grant");
        }
    }

    static void unavailableCoreDoesNotRouteWork() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.core.commands = List.of(GOOD);
            fixture.core.pendingError = new IOException("fake Core unavailable");
            fixture.open();
            fixture.refused(Refusal.UNAVAILABLE);
            fixture.noEffects();
            fixture.core.pendingError = null;
            fixture.core.broadcast();
            check(fixture.core.uploads.poll(2, TimeUnit.SECONDS) != null, "live wake did not recover after Core returned");
        }
    }

    static void duplicateNonceWithDifferentId() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.core.commands = List.of(GOOD, new Queued(OTHER, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 1, 1,
                    GOOD.kind(), GOOD.issued(), GOOD.expires(), GOOD.nonce()));
            fixture.open();
            fixture.refused(Refusal.NONCE);
            check(fixture.ran.get() == 1, "nonce reused with a different id");
        }
    }

    static void lostResponseRetriesExactSignedResult() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.core.commands = List.of(GOOD);
            fixture.core.loseFirstResponse = true;
            fixture.open();
            var result = fixture.core.uploads.poll(2, TimeUnit.SECONDS);
            check(result != null && result == fixture.core.firstReceipt && fixture.core.attempts.get() == 2
                    && fixture.ran.get() == 1, "upload retry changed the A5 receipt or repeated the command");
        }
    }

    static void takeoverReportsOnlyTheAppliedStep() throws Exception {
        try (var fixture = new Fixture()) {
            queueTwoStepAct(fixture);
            var effects = new AtomicInteger();
            var trySecond = new CompletableFuture<Void>();
            var guardedKit = new Recipient() {
                @Override public CompletableFuture<Outcome> run(Work work) {
                    check(work.active().getAsBoolean(), "first step had no Drive permit");
                    effects.incrementAndGet();
                    fixture.work.add(work);
                    return trySecond.thenApply(ignored -> {
                        if (work.active().getAsBoolean()) effects.incrementAndGet();
                        return partialAct();
                    });
                }
                @Override public void stopped() {}
            };
            var drive = fixture.open(DRIVE, guardedKit);
            Work work = fixture.work.poll(2, TimeUnit.SECONDS);
            check(work != null && effects.get() == 1, "the first step was never applied");
            drive.pause();
            check(!work.active().getAsBoolean() && !drive.active() && fixture.core.closed.get() == 1,
                    "takeover left execution or Realtime enabled");
            trySecond.complete(null);
            var receipt = fixture.core.uploads.poll(2, TimeUnit.SECONDS);
            check(receipt != null && effects.get() == 1 && fixture.core.claims.get() == 1 && fixture.signed.get() == 1,
                    "takeover must report the first result and block the second effect");
            var result = new JSONObject(new String(receipt.resultUtf8(), StandardCharsets.UTF_8));
            var rows = result.getJSONObject("payload").getJSONArray("results");
            check(receipt.context().equals(new SignedDeviceResult.Context(OWNER, DEVICE, COMMAND, SESSION))
                    && result.getString("outcome").equals("handed_over") && rows.length() == 1
                    && rows.getJSONObject(0).getInt("step_index") == 0
                    && rows.getJSONObject(0).getString("outcome").equals("applied"),
                    "the signed takeover receipt lost or expanded the confirmed effects");
        }
    }

    static void pauseDoesNotReportPageData() throws Exception {
        for (Kind kind : List.of(Kind.SNAPSHOT, Kind.ACT)) {
            try (var fixture = new Fixture()) {
                fixture.result = new CompletableFuture<>();
                if (kind == Kind.ACT) queueTwoStepAct(fixture);
                else fixture.core.commands = List.of(GOOD);
                var drive = fixture.open();
                check(fixture.work.poll(2, TimeUnit.SECONDS) != null, "test did not reach the kit");
                drive.pause();
                var outcome = kind == Kind.ACT ? partialAct() : Outcome.done(put(new JSONObject(), "kind", "snapshot"));
                put(outcome.payload(), "document", put(new JSONObject(), "summary", "Private page data"));
                fixture.result.complete(outcome);
                check(fixture.core.uploads.poll(200, TimeUnit.MILLISECONDS) == null && fixture.signed.get() == 0,
                        "paused " + kind + " signed or uploaded page data");
            }
        }
    }

    static void stopCancelsPausedActionReceipt() throws Exception {
        for (boolean ownerless : List.of(false, true)) {
            try (var fixture = new Fixture()) {
                queueTwoStepAct(fixture);
                fixture.result = new CompletableFuture<>();
                var drive = fixture.open();
                check(fixture.work.poll(2, TimeUnit.SECONDS) != null, "test did not reach the kit");
                drive.pause();
                if (ownerless) {
                    fixture.core.stopPolicy = () -> null;
                    fixture.gateway.checkStop();
                    fixture.result.handle((value, error) -> null).get(2, TimeUnit.SECONDS);
                    check(fixture.result.isCancelled(), "ownerless Stop did not revoke the detached receipt");
                } else {
                    fixture.gateway.stopLocal();
                }
                fixture.result.complete(partialAct());
                check(fixture.core.uploads.poll(200, TimeUnit.MILLISECONDS) == null && fixture.signed.get() == 0,
                        "Stop left a pending paused receipt authorized");
            }
        }
    }

    private static void queueTwoStepAct(Fixture fixture) {
        var first = put(put(new JSONObject(), "kind", "click"), "target_ref", "first-target");
        var second = put(put(new JSONObject(), "kind", "click"), "target_ref", "second-target");
        var args = put(put(new JSONObject(), "snapshot_ref", "drive-snapshot"), "steps", new JSONArray().put(first).put(second));
        fixture.core.commands = List.of(new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 1, 1, Kind.ACT,
                GOOD.issued(), GOOD.expires(), GOOD.nonce()));
        fixture.core.mutate = claim -> new Claimed(claim.id(), claim.device(), claim.session(), claim.protocol(),
                claim.kind(), claim.issued(), claim.expires(), claim.nonce(), args);
    }

    private static Outcome partialAct() {
        var step = put(put(new JSONObject(), "step_index", 0), "outcome", "applied");
        var payload = put(put(new JSONObject(), "reason", "owner_required"), "results", new JSONArray().put(step));
        return new Outcome("handed_over", payload);
    }

    static void stopDrill() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.result = new CompletableFuture<>();
            fixture.core.commands = List.of(GOOD);
            var drive = fixture.open();
            var lookup = fixture.open(new Permit(Mode.LOOKUP, null, CLIENT, GRANT, 2, NOW.plusSeconds(25)),
                    fixture.recipient);
            Work running = fixture.work.poll(2, TimeUnit.SECONDS);
            check(running != null && running.active().getAsBoolean(), "test never reached a live kit operation");
            fixture.gateway.stopBefore(1);
            check(drive.active() && lookup.active(), "old Stop ended a newer window");
            fixture.core.policy = new Policy(false, 3);
            fixture.gateway.checkStop();
            check(fixture.stops.poll(2, TimeUnit.SECONDS) != null && fixture.stops.poll(2, TimeUnit.SECONDS) != null,
                    "remote Stop did not cancel both kit hosts within seconds");
            check(!running.active().getAsBoolean() && !drive.active() && !lookup.active(), "Stop did not revoke authority");
            check(fixture.core.closed.get() == 1, "Stop left Realtime open");
            fixture.result.complete(Outcome.done(put(new JSONObject(), "kind", "ack")));
            fixture.gateway.wake();
            check(fixture.core.uploads.poll(200, TimeUnit.MILLISECONDS) == null, "a result escaped Stop");
            check(fixture.ran.get() == 1, "work ran after Stop");
            try {
                fixture.open();
                throw new AssertionError("stopped epoch reopened");
            } catch (IllegalStateException expected) {
                // Only a later server epoch can re-arm the phone.
            }
        }
    }

    static void stopInvalidatesPendingApprovalAfterPause() throws Exception {
        try (var fixture = new Fixture()) {
            var drive = fixture.open();
            drive.pause();
            var queued = fixture.approve(new Permit(Mode.LOOKUP, null, CLIENT, GRANT, 2, DRIVE.ends()));
            check(!fixture.gateway.hasWindows(), "the test must Stop with no registered leases");
            fixture.core.policy = null;
            fixture.gateway.stopLocal();
            try {
                fixture.gateway.open(queued, fixture.recipient);
                throw new AssertionError("old lookup authorization reopened after offline Stop");
            } catch (IllegalStateException expected) {
                fixture.noEffects();
            }
            fixture.core.policy = GOOD_POLICY;
            var lookup = fixture.open(new Permit(Mode.LOOKUP, null, CLIENT, OTHER, 2, DRIVE.ends()),
                    fixture.recipient);
            check(lookup.active(), "fresh consent in the same Core generation did not re-arm the phone");
        }
    }

    static void stopInvalidatesTheFirstApprovedLookup() throws Exception {
        try (var fixture = new Fixture()) {
            var oldPermit = new Permit(Mode.LOOKUP, null, CLIENT, GRANT, 2, DRIVE.ends());
            var queued = fixture.approve(oldPermit);
            var inFlight = fixture.gateway.beginAuthorization();
            var coreResponse = new CompletableFuture<Permit>();
            var pending = coreResponse.thenApply(inFlight::complete);

            fixture.core.policy = null;
            fixture.gateway.stopLocal();
            check(!queued.current(), "Stop left a first lookup receipt current before any lease opened");
            try {
                fixture.gateway.open(queued, fixture.recipient);
                throw new AssertionError("a first lookup ticket opened after offline Stop");
            } catch (IllegalStateException expected) {
                // An issued but unused receipt belongs to the revoked local authorization.
            }
            coreResponse.complete(oldPermit);
            try {
                pending.get(2, TimeUnit.SECONDS);
                throw new AssertionError("an approval already pending at Stop received a fresh local authorization");
            } catch (ExecutionException refused) {
                check(refused.getCause() instanceof IllegalStateException, "late approval failed for the wrong reason");
            }
            check(fixture.core.opened.get() == 0, "a stopped first approval opened Realtime");
            fixture.noEffects();

            fixture.core.policy = GOOD_POLICY;
            fixture.core.commands = List.of(new Queued(COMMAND, OWNER, DEVICE, KEY, COMMAND, OTHER, 2, 1, 2,
                    Kind.LOOKUP, GOOD.issued(), GOOD.expires(), GOOD.nonce()));
            fixture.core.authority = new Authority(GOOD_POLICY, new Session(COMMAND, DEVICE, KEY, CLIENT,
                    Mode.LOOKUP, 2, "active", DRIVE.ends()), new Grant(OTHER, CLIENT, Mode.LOOKUP.scope, 2,
                    GOOD_GRANT.begins(), GOOD_GRANT.ends(), false));
            var fresh = fixture.approve(new Permit(Mode.LOOKUP, null, CLIENT, OTHER, 2, DRIVE.ends()));
            fixture.gateway.open(fresh, fixture.recipient);
            check(fixture.core.uploads.poll(2, TimeUnit.SECONDS) != null && fixture.ran.get() == 1,
                    "freshly approved lookup did not recover in the unchanged Core generation");
        }
    }

    static void stopWhileClaimIsInFlight() throws Exception {
        var releaseClaim = new CountDownLatch(1);
        try (var fixture = new Fixture()) {
            var claiming = new CountDownLatch(1);
            var claim = fixture.core.claim;
            fixture.core.claim = command -> {
                claiming.countDown();
                await(releaseClaim);
                return claim.apply(command);
            };
            fixture.core.commands = List.of(GOOD);
            var window = fixture.open();
            check(claiming.await(2, TimeUnit.SECONDS), "test did not reach the atomic claim");
            fixture.gateway.stopBefore(3);
            check(!window.active() && fixture.core.closed.get() == 1, "Stop left the claim window authorized");
            releaseClaim.countDown();
            fixture.refused(Refusal.STOPPED);
            check(fixture.ran.get() == 0 && fixture.core.uploads.isEmpty(), "work escaped Stop during claim");
        } finally {
            releaseClaim.countDown();
        }
    }

    static void disabledPolicyAllowsItsGenerationAfterReenable() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.core.policy = new Policy(false, 3);
            var previous = fixture.open();
            check(fixture.stops.poll(2, TimeUnit.SECONDS) != null && !previous.active(),
                    "disabled Core policy did not revoke the previous generation");
            fixture.core.policy = new Policy(true, 3);
            fixture.core.authority = new Authority(fixture.core.policy,
                    new Session(SESSION, DEVICE, KEY, CLIENT, Mode.DRIVE, 3, "active", DRIVE.ends()),
                    new Grant(GRANT, CLIENT, "life.browser", 3, GOOD_GRANT.begins(), GOOD_GRANT.ends(), false));
            fixture.core.commands = List.of(new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 3, 1, 1,
                    Kind.SNAPSHOT, GOOD.issued(), GOOD.expires(), GOOD.nonce()));
            fixture.open(new Permit(Mode.DRIVE, SESSION, CLIENT, GRANT, 3, DRIVE.ends()), fixture.recipient);
            check(fixture.core.uploads.poll(2, TimeUnit.SECONDS) != null,
                    "Core's re-enabled generation could not run its newly granted command");
        }
    }

    static void wrongAndStalePushes() {
        check(LifePush.parse(Map.of("kind", "stop", "epoch", "3", "owner_id", OTHER.toString()), OWNER) == null,
                "other account's push accepted");
        check(LifePush.parse(Map.of("kind", "stop", "epoch", "-1"), OWNER) == null, "invalid epoch accepted");
        check(!LifePush.parse(Map.of("kind", "stop", "epoch", "3"), OWNER).canStopLocally(),
                "ownerless push bypassed Core verification");
        check(LifePush.parse(Map.of("kind", "drive_request", "request_id", "1-1-1-1-1"), OWNER) == null,
                "malformed request accepted");
        check(LifePush.parse(Map.of("kind", "access_request", "request_id", GRANT.toString()), OWNER).request()
                .equals(GRANT), "access request wake lost");
        check(LifePush.parse(Map.of("kind", "drive_request", "request_id", GRANT.toString()), OWNER).kind()
                == LifePush.Kind.DRIVE_REQUEST, "drive request wake lost");
        check(LifePush.parse(Map.of("kind", "command_pending", "command", "ignored"), OWNER).kind()
                == LifePush.Kind.COMMAND_PENDING, "FCM command wake lost");
    }

    static void ownerlessStopAfterPolicyReenabled() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.result = new CompletableFuture<>();
            fixture.core.commands = List.of(GOOD);
            var previous = fixture.open();
            Work work = fixture.work.poll(2, TimeUnit.SECONDS);
            check(work != null && work.active().getAsBoolean(), "old epoch never entered the kit");
            fixture.core.policy = new Policy(true, 3L);
            fixture.core.commands = List.of();
            fixture.gateway.checkStop();
            check(fixture.stops.poll(2, TimeUnit.SECONDS) != null && !previous.active()
                    && !work.active().getAsBoolean(), "old work survived Stop after re-enable");
            var current = fixture.open(new Permit(Mode.DRIVE, SESSION, CLIENT, GRANT, 3L,
                    NOW.plusSeconds(30)), fixture.recipient);
            check(current.active(), "an enabled epoch was stopped along with the old one");
        }
    }

    static void stopPushFollowsVerifiedEpochAfterBinding() throws Exception {
        var push = LifePush.parse(Map.of("kind", "stop", "epoch", "2"), OWNER);
        var beforeEnrollment = new OwnerIntentFence();
        var unbound = beforeEnrollment.capture();
        AndroidLifeGateway.receiveStop(push, null, beforeEnrollment);
        check(!unbound.getAsBoolean(), "Stop left a tap valid before enrollment");

        var finishRead = new CountDownLatch(1);
        try (var fixture = new Fixture()) {
            var sessionCurrent = new AtomicBoolean(true);
            var tap = fixture.ownerIntents.captureTicket().forSession(sessionCurrent::get);
            var approved = fixture.gateway.beginAuthorization(tap).complete(DRIVE);
            var oldEpoch = fixture.gateway.beginAuthorization(fixture.ownerIntents.capture()).complete(
                    new Permit(Mode.LOOKUP, null, CLIENT, GRANT, 1, DRIVE.ends()));
            var inFlight = fixture.gateway.beginAuthorization(fixture.ownerIntents.capture());
            // The installed lookup confirmation captures its gateway authorization directly.
            var lookupInFlight = fixture.gateway.beginAuthorization();
            var reading = new CountDownLatch(1);
            fixture.core.stopPolicy = () -> {
                reading.countDown();
                await(finishRead);
                return GOOD_POLICY;
            };

            try (var window = fixture.gateway.open(approved, fixture.recipient)) {
                AndroidLifeGateway.receiveStop(push, fixture.gateway, fixture.ownerIntents);
                check(!tap.getAsBoolean(), "Stop failed to fence unbound consent immediately");
                check(!lookupInFlight.currentFor(fixture.gateway),
                        "Stop left an outstanding lookup authorization current");
                check(reading.await(2, TimeUnit.SECONDS), "ownerless Stop did not reach Core");
                check(oldEpoch.current() && approved.current() && window.active(),
                        "ownerless Stop invalidated a bound permit before Core verification");
                try {
                    inFlight.complete(DRIVE);
                    throw new AssertionError("an approval still pending at Stop bound a later receipt");
                } catch (IllegalStateException expected) {
                    // The original authorization must still honor its unbound ticket.
                }
                try {
                    lookupInFlight.complete(new Permit(Mode.LOOKUP, null, CLIENT, GRANT, 2, DRIVE.ends()));
                    throw new AssertionError("an outstanding lookup approval bound after Stop");
                } catch (IllegalStateException expected) {
                    // Pending gateway authorizations must be canceled even without a process ticket.
                }

                finishRead.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (oldEpoch.current() && System.nanoTime() < deadline) Thread.sleep(5);
                check(!oldEpoch.current() && approved.current() && window.active(),
                        "verified epoch 2 did not revoke only the older approval");
                check(!lookupInFlight.currentFor(fixture.gateway),
                        "verified current epoch revived the outstanding lookup approval");
                try {
                    lookupInFlight.complete(new Permit(Mode.LOOKUP, null, CLIENT, GRANT, 2, DRIVE.ends()));
                    throw new AssertionError("verified current epoch allowed the outstanding lookup receipt");
                } catch (IllegalStateException expected) {
                    // A new owner confirmation is required even after the delayed Stop is verified.
                }
                sessionCurrent.set(false);
                check(!approved.current() && !window.active(), "binding dropped the app-session guard");
            }
        } finally {
            finishRead.countDown();
        }
    }

    static void lookupAndTabRefusalsHaveTheirContractFields() throws Exception {
        for (var contract : Map.of(Kind.LOOKUP, "code", Kind.TAB, "reason").entrySet()) {
            var command = new Queued(COMMAND, OWNER, DEVICE, KEY, SESSION, GRANT, 2, 1, 2,
                    contract.getKey(), GOOD.issued(), GOOD.expires(), GOOD.nonce());
            byte[] bytes = ResultWire.encode(command, Outcome.refused("unsupported"), NOW);
            var body = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            var result = body.getJSONObject("result");
            check(body.getInt("protocol_version") == 2 && body.getString("command_id").equals(COMMAND.toString())
                            && body.length() == 4 && result.length() == 2 && "refused".equals(result.opt("outcome"))
                            && "unsupported".equals(result.opt(contract.getValue())),
                    "wrong refusal fields for the v2 " + contract.getKey() + " command");
        }
    }

    static void ownerlessStopWhenPolicyIsUnavailable() throws Exception {
        List<FakeCore.PolicyRead> unavailable = List.of(() -> null, () -> new Policy(true, -1), () -> {
            throw new IOException("fixture lost the Stop policy response");
        });
        var push = LifePush.parse(Map.of("kind", "stop", "epoch", "3"), OWNER);
        for (FakeCore.PolicyRead failure : unavailable) {
            var finishRead = new CountDownLatch(1);
            try (var fixture = new Fixture()) {
                fixture.result = new CompletableFuture<>();
                fixture.core.commands = List.of(GOOD);
                var approval = fixture.gateway.beginAuthorization(fixture.ownerIntents.capture()).complete(DRIVE);
                var drive = fixture.gateway.open(approval, fixture.recipient);
                var lookup = fixture.open(new Permit(Mode.LOOKUP, null, CLIENT, GRANT, 2,
                        NOW.plusSeconds(25)), fixture.recipient);
                Work work = fixture.work.poll(2, TimeUnit.SECONDS);
                check(work != null && work.active().getAsBoolean(), "test did not reach the kit");
                var reading = new CountDownLatch(1);
                fixture.core.stopPolicy = () -> {
                    reading.countDown();
                    await(finishRead);
                    return failure.read();
                };
                AndroidLifeGateway.receiveStop(push, fixture.gateway, fixture.ownerIntents);
                check(reading.await(2, TimeUnit.SECONDS), "ownerless Stop did not reach Core");
                var laterTap = fixture.ownerIntents.capture();
                check(laterTap.getAsBoolean() && approval.current(), "test did not reach pending verification");
                finishRead.countDown();
                check(fixture.stops.poll(2, TimeUnit.SECONDS) != null
                                && fixture.stops.poll(2, TimeUnit.SECONDS) != null,
                        "unverifiable Stop left a kit host running");
                check(!laterTap.getAsBoolean() && !approval.current() && !drive.active() && !lookup.active()
                                && !work.active().getAsBoolean() && fixture.core.closed.get() == 1,
                        "unverified Stop left consent, local authority, or Realtime open");
                fixture.result.complete(Outcome.done(put(new JSONObject(), "kind", "ack")));
                check(fixture.core.uploads.poll(200, TimeUnit.MILLISECONDS) == null, "a result escaped Stop");

                fixture.core.stopPolicy = null;
                fixture.core.commands = List.of();
                try (var newApproval = fixture.open()) {
                    check(newApproval.active(), "an unverified push permanently revoked the current epoch");
                }
            } finally {
                finishRead.countDown();
            }
        }
    }

    static void ownerlessStopWhilePolicyReadStalls() throws Exception {
        var finishRead = new CountDownLatch(1);
        try (var fixture = new Fixture()) {
            fixture.result = new CompletableFuture<>();
            fixture.core.commands = List.of(GOOD);
            var drive = fixture.open();
            var lookup = fixture.open(new Permit(Mode.LOOKUP, null, CLIENT, GRANT, 2, DRIVE.ends()),
                    fixture.recipient);
            Work work = fixture.work.poll(2, TimeUnit.SECONDS);
            check(work != null, "test did not enter the kit");
            var reading = new CountDownLatch(1);
            fixture.core.stopPolicy = () -> {
                reading.countDown();
                await(finishRead);
                return new Policy(false, 3);
            };
            fixture.gateway.checkStop();
            check(reading.await(2, TimeUnit.SECONDS), "test did not enter the Stop policy read");
            check(fixture.stops.poll(4, TimeUnit.SECONDS) != null && fixture.stops.poll(1, TimeUnit.SECONDS) != null
                    && !drive.active() && !lookup.active() && !work.active().getAsBoolean()
                    && fixture.core.closed.get() == 1, "a stalled policy read held a local window open");
            fixture.result.complete(Outcome.done(put(new JSONObject(), "kind", "ack")));
            check(fixture.core.uploads.poll(200, TimeUnit.MILLISECONDS) == null, "a result escaped the Stop watchdog");
        } finally {
            finishRead.countDown();
        }
    }

    static void stopWakeDuringPolicyReadIsChecked() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.result = new CompletableFuture<>();
            fixture.core.commands = List.of(GOOD);
            var window = fixture.open();
            Work work = fixture.work.poll(2, TimeUnit.SECONDS);
            check(work != null, "test did not enter the kit");
            var firstRead = new CountDownLatch(1);
            var returnOldPolicy = new CountDownLatch(1);
            var reads = new AtomicInteger();
            fixture.core.stopPolicy = () -> {
                if (reads.incrementAndGet() == 1) {
                    firstRead.countDown();
                    try {
                        check(returnOldPolicy.await(2, TimeUnit.SECONDS), "test did not release the stale policy read");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                    return GOOD_POLICY;
                }
                return new Policy(false, 3L);
            };
            fixture.gateway.checkStop();
            check(firstRead.await(2, TimeUnit.SECONDS), "first Stop policy read did not start");
            fixture.gateway.checkStop();
            returnOldPolicy.countDown();
            check(fixture.stops.poll(2, TimeUnit.SECONDS) != null && reads.get() == 2 && !window.active()
                    && !work.active().getAsBoolean(), "second Stop hint was lost during the stale policy read");
        }
    }

    static void ruleReadRejectsMembershipFromAnotherRevision() throws Exception {
        var allowed = new JSONObject().put("revision", "a".repeat(64))
                .put("defaultsRevision", "d".repeat(64)).put("sessionId", SESSION.toString());
        var tightened = new JSONObject(allowed.toString()).put("revision", "b".repeat(64));
        var members = new JSONArray().put(new JSONObject().put("id", OTHER.toString())
                .put("sites", new JSONArray().put("https://new.example")));
        var policyReads = new AtomicInteger();
        try {
            AndroidLifeGateway.readRules(() -> policyReads.getAndIncrement() == 0 ? allowed : tightened, () -> {
                check(policyReads.get() == 1, "membership read must be between policy reads");
                return members;
            });
            throw new AssertionError("old rule proof could be applied to a new member");
        } catch (IOException changed) {
            check(policyReads.get() == 2, "the policy read did not confirm the membership revision");
        }
        var snapshot = AndroidLifeGateway.readRules(() -> tightened, () -> members);
        check(snapshot.policy() == tightened && snapshot.groups() == members, "stable rule read was rejected");
    }

    static void stopReceiptRequiresConfirmedEpoch() throws Exception {
        var receipt = new JSONObject().put("generation", 3).put("stopped_at", "2026-01-01T00:00:00+00:00");
        check(AndroidLifeGateway.stoppedGeneration(receipt) == 3, "the Core Stop response lost its generation");
        for (var invalid : List.of(new JSONObject(), new JSONObject(receipt.toString()).put("generation", -1),
                new JSONObject(receipt.toString()).put("generation", "3"),
                new JSONObject(receipt.toString()).put("stopped_at", JSONObject.NULL))) {
            try {
                AndroidLifeGateway.stoppedGeneration(invalid);
                throw new AssertionError("an unconfirmed Stop generation was accepted");
            } catch (IOException expected) {
                // A malformed response cannot advance the local stop watermark.
            }
        }
    }

    static final class FakeCore implements Backend {
        @FunctionalInterface
        interface PolicyRead { Policy read() throws IOException; }
        @FunctionalInterface
        interface UploadCheck { void check(SignedDeviceResult receipt) throws IOException; }

        volatile List<Queued> commands = List.of();
        volatile Policy policy = GOOD_POLICY;
        volatile PolicyRead stopPolicy;
        volatile IOException pendingError;
        volatile boolean signedIn = true;
        volatile Authority authority = new Authority(GOOD_POLICY, GOOD_SESSION, GOOD_GRANT);
        volatile UnaryOperator<Claimed> mutate = value -> value;
        volatile java.util.function.Function<Queued, Claimed> claim = command -> mutate.apply(new Claimed(command.id(),
                DEVICE, command.session(), command.protocol(), command.kind(), command.issued(), command.expires(),
                command.nonce(), new JSONObject()));
        volatile Runnable event;
        final AtomicInteger opened = new AtomicInteger(), closed = new AtomicInteger(), claims = new AtomicInteger();
        final AtomicInteger attempts = new AtomicInteger();
        volatile SignedDeviceResult firstReceipt;
        volatile boolean loseFirstResponse;
        volatile UploadCheck uploadCheck = receipt -> {};
        final LinkedBlockingQueue<SignedDeviceResult> uploads = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<Boolean> polls = new LinkedBlockingQueue<>();
        public boolean signedIn(Phone phone) { return signedIn && PHONE.equals(phone); }
        public Policy policy(Phone phone) throws IOException {
            var lookup = stopPolicy;
            return lookup != null && "lemma-gateway-stop".equals(Thread.currentThread().getName())
                    ? lookup.read() : policy;
        }
        public List<Queued> pending(Phone phone) throws IOException {
            polls.add(Boolean.TRUE);
            if (pendingError != null) throw pendingError;
            return commands;
        }
        public Authority authority(Phone phone, Queued command, Permit local) { return authority; }
        public Claimed claim(Phone phone, Queued command) {
            claims.incrementAndGet();
            return claim.apply(command);
        }
        final AtomicInteger clockReads = new AtomicInteger();
        volatile int unavailableClockReads;
        volatile int clockFailureStatus = 503;
        final CountDownLatch failedClockRead = new CountDownLatch(1);
        final CountDownLatch clockOutages = new CountDownLatch(2);
        public Instant claimedAt(Phone phone, Queued command) throws IOException {
            if (clockReads.incrementAndGet() <= unavailableClockReads) {
                failedClockRead.countDown();
                clockOutages.countDown();
                throw new CoreAccess.Unavailable(clockFailureStatus);
            }
            return NOW;
        }
        public void upload(Phone phone, SignedDeviceResult result) throws IOException {
            if (attempts.incrementAndGet() == 1) {
                firstReceipt = result;
                if (loseFirstResponse) throw new IOException("fixture lost the upload acknowledgment");
            }
            uploadCheck.check(result);
            uploads.add(result);
        }
        public AutoCloseable subscribe(Phone phone, Runnable wake) {
            opened.incrementAndGet();
            event = wake;
            return () -> {
                event = null;
                closed.incrementAndGet();
            };
        }
        void broadcast() { event.run(); }
    }

    static final class Fixture implements AutoCloseable {
        final FakeCore core = new FakeCore();
        final OwnerIntentFence ownerIntents = new OwnerIntentFence();
        final AtomicInteger ran = new AtomicInteger();
        final AtomicInteger signed = new AtomicInteger();
        final LinkedBlockingQueue<Refusal> rejections = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<Work> work = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<Boolean> stops = new LinkedBlockingQueue<>();
        volatile CompletableFuture<Outcome> result = CompletableFuture.completedFuture(Outcome.refused("unsupported"));
        volatile boolean signingBroken;
        volatile UnaryOperator<SignedDeviceResult> changeReceipt = UnaryOperator.identity();
        final Recipient recipient = new Recipient() {
            public CompletableFuture<Outcome> run(Work next) {
                ran.incrementAndGet();
                work.add(next);
                return result;
            }
            public void stopped() { stops.add(Boolean.TRUE); }
        };
        final CommandGateway gateway;
        Fixture() { this(Clock.fixed(NOW, ZoneOffset.UTC)); }
        Fixture(Clock clock) {
            gateway = new CommandGateway(PHONE, core, (context, bytes) -> {
                signed.incrementAndGet();
                if (signingBroken) throw new java.security.SignatureException();
                // The A5 vector suite verifies the production signing frame and verifier.
                return changeReceipt.apply(new SignedDeviceResult(context, bytes, new byte[] {1}));
            }, clock, rejections::add, ownerIntents::revoke);
        }
        CommandGateway.AuthorizedPermit approve(Permit permit) { return gateway.beginAuthorization().complete(permit); }
        CommandGateway.Window open(Permit permit, Recipient kit) { return gateway.open(approve(permit), kit); }
        CommandGateway.Window open() { return open(DRIVE, recipient); }
        void refused(Refusal expected) throws InterruptedException {
            Refusal got = rejections.poll(2, TimeUnit.SECONDS);
            check(got == expected, "expected " + expected + ", got " + got);
        }
        void noEffects() {
            check(ran.get() == 0 && core.claims.get() == 0 && core.uploads.isEmpty(), "rejection had side effects");
        }
        public void close() { gateway.close(); }
    }

    static UUID id(long value) { return new UUID(0, value); }
    static void await(CountDownLatch latch) {
        try {
            check(latch.await(8, TimeUnit.SECONDS), "test did not release the blocked Core operation");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
    static void check(boolean passed, String what) {
        if (!passed) throw new AssertionError(what);
    }
}
