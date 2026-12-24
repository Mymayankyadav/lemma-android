package io.github.mymayankyadav.lemma.browser.session;

import static io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.*;
import static io.github.mymayankyadav.lemma.gateway.CommandGateway.*;

import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement;
import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.Scope;
import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.TargetKind;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.AccessRequest;
import io.github.mymayankyadav.lemma.gateway.CommandGateway;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Action;
import io.github.mymayankyadav.lemma.gateway.keys.RulesRelaxationStatement.Decision;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.json.JSONObject;
import org.json.JSONArray;

public final class BrowserSessionHostTest {
    static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    static final UUID SID = UUID.randomUUID();
    static final Attach LINE = new Attach("LMA-123", "attach-fixture", NOW.plusSeconds(300));
    static final Started STARTED = new Started(new Permit(Mode.DRIVE, SID, null, null, 7, NOW.plusSeconds(900)), LINE);
    static final Setup SELECTION = new Setup(Mode.DRIVE, null, null, "Find a public document", "research", false);

    public static void main(String[] args) throws Exception {
        companionOfferRequiresOwnerBeforeAttach();
        delayedNotificationReadWaitsForTheVisibleOwner();
        attachNoticeSurvivesFocusLossAndExplicitResume();
        backgroundPausesAndRequiresOwnerResume();
        minimiseDisconnectsBeforeReturning();
        pausedExpiryEndsOnlyTheBrowser();
        gatewayRevocationEndsTheSeat();
        repeatedResumeDoesNotDuplicateTheRequest();
        failedResumeCanBeRetried();
        startRequiringCoreUpdateDoesNotActivate();
        receiptExpiringDuringActivationIsRefused();
        stopDuringConnectionDoesNotActivate();
        ownerStopRevokesAQueuedLookupReceipt();
        attachFlowAgainstFakeGateway();
        phoneStartRefusesUnexpectedChatBinding();
        unfamiliarChatApprovalUsesTheExistingAttachSession();
        commandWaitsForAttachApprovalReceipt();
        attachRequiringCoreUpdateRefusesPendingCommand();
        focusLossCancelsPendingStart();
        commandExpiryStopsTheKit();
        hiddenBrowserWithholdsPendingRead();
        coveringTheBrowserRevokesHistoryAndAttach();
        pausedBrowserKeepsOnlyTheRoutedActionReceipt();
        historyRequiresTheOwnersSetupChoice();
        historyProjectionUsesRulesAndAuditWithoutRawTitles();
        importedLooseningRequiresThePhonesProof();
        coreGroupProofDoesNotAuthorizeAnUnrelatedSite();
        ruleSnapshotKeepsItsExactChoicesAndMembership();
        maskedSiteProofKeepsPriorDecisionUntilAnExactProofIsAvailable();
        System.out.println("A8_SESSION_PASS");
    }

    private static void minimiseDisconnectsBeforeReturning() {
        try (var fake = new Fixture()) {
            fake.host.start(SELECTION);
            fake.started.complete(STARTED);
            fake.host.pause(Pause.MINIMISED);
            check(!fake.connected && !fake.keepOn && fake.markedPaused && fake.paused == Pause.MINIMISED,
                    "Minimise returned before the foreground lease was released");
            check(SID.equals(fake.host.pendingSession()), "Lost the paused session's Stop action");
            fake.host.pause(Pause.BACKGROUND);
            check(SID.equals(fake.host.pendingSession()) && !fake.connected, "Activity pause resumed the task");
            for (int i = 0; i < 100; i++) {
                fake.clock.now = NOW.plusMillis((i + 1) * 100L);
                var stale = fake.recipient.run(browserCommand(Kind.SNAPSHOT, new JSONObject()));
                check(stale.isDone() && stale.join().status().equals("refused") && !fake.kitStarted,
                        "A request reached the page after minimising");
            }
            fake.host.stop();
            var stopped = fake.recipient.run(browserCommand(Kind.SNAPSHOT, new JSONObject()));
            check(stopped.isDone() && stopped.join().status().equals("refused") && !fake.kitStarted
                    && fake.stopCalls == 1, "Stop left a usable browser event stream");
            check(fake.host.pendingSession() == null && !fake.connected && fake.idle, "Stop did not end a paused task");
        }
    }

    private static void backgroundPausesAndRequiresOwnerResume() {
        try (var fake = new Fixture()) {
            fake.host.start(SELECTION);
            fake.started.complete(STARTED);
            check(fake.connected && fake.keepOn, "Drive must use Realtime and keep the screen on while visible");
            fake.visible = false;
            fake.host.pause(Pause.BACKGROUND);
            check(!fake.connected && !fake.keepOn && fake.paused == Pause.BACKGROUND && fake.markedPaused,
                    "leaving the browser did not pause and disconnect");
            fake.visible = true;
            check(!fake.connected, "returning must not give back authority");
            fake.host.resume();
            check(fake.connected && fake.keepOn, "owner could not resume");
            fake.host.pause(Pause.LOCKED);
            check(!fake.connected && !fake.keepOn && fake.paused == Pause.LOCKED,
                    "locking left the supervised seat running");
        }
    }

    private static void pausedExpiryEndsOnlyTheBrowser() {
        try (var fake = new Fixture()) {
            fake.host.start(SELECTION);
            fake.started.complete(STARTED);
            fake.host.pause(Pause.BACKGROUND);
            check(!fake.kitEnded && !fake.connected, "backgrounding should retain the browser seat");
            fake.clock.now = STARTED.permit().ends();
            check(fake.expire != null, "the paused seat must retain its original deadline");
            fake.expire.run();
            check(fake.kitEnded && fake.paused == Pause.EXPIRED && fake.stopCalls == 0,
                    "expiring a paused browser must end that seat without an owner-wide Stop");
            fake.host.resume();
            check(fake.resumeCalls == 0, "an expired browser can no longer resume");
        }
    }

    private static void gatewayRevocationEndsTheSeat() {
        try (var fake = new Fixture()) {
            fake.host.start(SELECTION);
            fake.started.complete(STARTED);
            fake.recipient.stopped();
            check(fake.kitEnded && !fake.connected && !fake.keepOn && fake.stopCalls == 0,
                    "gateway revocation must dispose the seat without issuing another Stop");
            check(SID.equals(fake.endedSession), "gateway revocation must release session site access");
        }
    }

    private static void repeatedResumeDoesNotDuplicateTheRequest() {
        try (var fake = new Fixture()) {
            fake.host.start(SELECTION);
            fake.started.complete(STARTED);
            fake.host.pause(Pause.BACKGROUND);
            fake.resumeReply = new CompletableFuture<>();
            fake.host.resume();
            fake.host.resume();
            check(fake.resumeCalls == 1 && !fake.connected, "repeated taps issued parallel resume requests");
            fake.resumeReply.complete(STARTED);
            check(fake.connected && fake.keepOn, "the single accepted resume did not activate Drive");
        }
    }

    private static void failedResumeCanBeRetried() {
        try (var fake = new Fixture()) {
            fake.expectsUnavailable = true;
            fake.host.start(SELECTION);
            fake.started.complete(STARTED);
            fake.host.pause(Pause.BACKGROUND);
            fake.resumeReply = CompletableFuture.failedFuture(new java.io.IOException("offline"));
            fake.host.resume();
            check(fake.sawUnavailable && fake.canRetry && !fake.connected && !fake.keepOn,
                    "resume failure should keep the pane paused and allow an owner retry");
            fake.resumeReply = CompletableFuture.completedFuture(STARTED);
            fake.host.resume();
            check(fake.connected && fake.keepOn, "the owner could not retry a failed resume");
        }
    }

    private static void startRequiringCoreUpdateDoesNotActivate() {
        try (var fake = new Fixture()) {
            fake.host.start(SELECTION);
            fake.started.completeExceptionally(coreUpdate());
            check(fake.needsUpdateCalls == 1 && !fake.updateCanResume && !fake.sawUnavailable,
                    "a visible start must show the Core update state");
            check(fake.connectCalls == 0 && !fake.connected && fake.screenOnCalls == 0 && fake.line == null,
                    "an unavailable Core start activated browser authority");
        }
    }

    private static void receiptExpiringDuringActivationIsRefused() {
        try (var fake = new Fixture()) {
            fake.expectsUnavailable = true;
            fake.host.start(SELECTION);
            var reads = new java.util.concurrent.atomic.AtomicInteger();
            fake.clock.clockReads = () -> reads.getAndIncrement() == 0 ? NOW : STARTED.permit().ends();
            fake.started.complete(STARTED);
            check(fake.sawUnavailable && !fake.connected && !fake.keepOn,
                    "a receipt expiring during activation was not handled");
        }
    }

    private static void stopDuringConnectionDoesNotActivate() {
        try (var fake = new Fixture()) {
            fake.stopOnConnect = true;
            fake.host.start(SELECTION);
            fake.started.complete(STARTED);
            check(!fake.connected && !fake.keepOn && fake.line == null && fake.kitStopped,
                    "a window revoked during connection still activated the pane");
        }
    }

    private static void ownerStopRevokesAQueuedLookupReceipt() {
        for (boolean coreOffline : List.of(false, true)) {
            checkOwnerStopRevokesAQueuedLookupReceipt(coreOffline, false);
            checkOwnerStopRevokesAQueuedLookupReceipt(coreOffline, true);
        }
    }

    private static void checkOwnerStopRevokesAQueuedLookupReceipt(boolean coreOffline, boolean paused) {
        try (var fake = new Fixture(); var commands = new CommandGateway(
                new Phone(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()),
                new Backend() {
                    public boolean signedIn(Phone phone) { return true; }
                    public Policy policy(Phone phone) { return new Policy(true, 7); }
                    public List<Queued> pending(Phone phone) { return List.of(); }
                    public Authority authority(Phone phone, Queued command, Permit permit) {
                        throw new AssertionError("The Stop fixture queues no command");
                    }
                    public Claimed claim(Phone phone, Queued command) {
                        throw new AssertionError("The Stop fixture queues no command");
                    }
                    public Instant claimedAt(Phone phone, Queued command) { throw new AssertionError("No claim"); }
                    public void upload(Phone phone,
                            io.github.mymayankyadav.lemma.gateway.keys.SignedDeviceResult result) {
                        throw new AssertionError("The Stop fixture queues no command");
                    }
                    public AutoCloseable subscribe(Phone phone, Runnable wake) { return () -> {}; }
                }, (context, bytes) -> {
                    throw new AssertionError("The Stop fixture queues no command");
                }, fake.clock, refusal -> {})) {
            fake.nativeGateway = commands;
            fake.stopThrowsAfterRevocation = coreOffline;
            fake.host.start(SELECTION);
            fake.started.complete(STARTED);
            check(commands.hasWindows() && fake.keepOn, "the Drive permit was not registered");
            if (paused) {
                fake.host.pause(Pause.TAKE_OVER);
                check(!commands.hasWindows() && !fake.keepOn, "a paused permit kept the browser window active");
            }
            // This receipt was approved before Stop, but Android has not started its service yet.
            var queuedLookup = new Permit(Mode.LOOKUP, null, UUID.randomUUID(), UUID.randomUUID(), 7,
                    NOW.plusSeconds(900));
            var approvedLookup = commands.beginAuthorization().complete(queuedLookup);
            fake.host.stop();
            check(!commands.hasWindows() && !fake.connected && !fake.keepOn && fake.idle && fake.kitStopped,
                    "owner Stop left the supervised seat active");
            try {
                commands.open(approvedLookup, new Recipient() {
                    public CompletableFuture<Outcome> run(Work work) {
                        throw new AssertionError("A stopped approval must never reach the Kit");
                    }
                    public void stopped() {}
                });
                throw new AssertionError("a queued same-epoch lookup receipt reopened after owner Stop");
            } catch (IllegalStateException expected) {
                // Stop must invalidate the original approval even when no active window remains and Core is offline.
            }
        }
    }

    private static void attachFlowAgainstFakeGateway() throws Exception {
        try (var fake = new Fixture()) {
            fake.host.start(SELECTION);
            check(!fake.connected && fake.line == null, "attach appeared before the authenticated start response");
            fake.started.complete(STARTED);
            check(fake.line.line().equals("Use Lemma's browser_read to attach with code LMA-123.")
                    && fake.host.mayShare(LINE), "attach line cannot be copied or opened");
            var link = fake.line.claudeLink();
            check(link.getScheme().equals("https") && link.getHost().equals("claude.ai")
                    && link.getPath().equals("/new") && link.getQuery().equals("q=" + fake.line.line()),
                    "Open Claude did not prefill the exact line used by Copy");
            check(fake.recipient.run(attachment("LMA-123")).get().status().equals("refused"),
                    "display code was accepted in place of the Core reference");
            var good = fake.recipient.run(attachment("attach-fixture")).get();
            check(good.status().equals("done") && good.payload().getString("session_id").equals(SID.toString()),
                    "core did not receive the active session id");
            check(fake.line == null && !fake.host.mayShare(LINE)
                    && fake.recipient.run(attachment("attach-fixture")).get().status().equals("refused"),
                    "attach code was reusable");
        }
        try (var fake = new Fixture()) {
            fake.host.start(SELECTION);
            fake.started.complete(STARTED);
            fake.clock.now = NOW.plusSeconds(300);
            check(!fake.host.mayShare(LINE)
                    && fake.recipient.run(attachment("attach-fixture")).get().status().equals("refused"),
                    "expired attach line still worked");
            check(fake.connected, "attach expiry ended the session prematurely");
        }
    }

    private static void phoneStartRefusesUnexpectedChatBinding() {
        try (var fake = new Fixture()) {
            fake.expectsUnavailable = true;
            fake.host.start(SELECTION);
            var other = new Permit(Mode.DRIVE, SID, UUID.randomUUID(), UUID.randomUUID(), 7, NOW.plusSeconds(900));
            fake.started.complete(new Started(other, LINE));
            check(fake.sawUnavailable && fake.markedPaused && !fake.connected && fake.line == null,
                    "starting from the phone unexpectedly granted a chat access");
        }
    }

    private static void companionOfferRequiresOwnerBeforeAttach() throws Exception {
        var permit = new Permit(Mode.WATCH, SID, null, null, 7, NOW.plusSeconds(900));
        var setup = new Setup(Mode.WATCH, null, null, "Watch this tab", "research", false);
        for (boolean remainsVisible : new boolean[] { true, false }) {
            try (var fake = new Fixture()) {
                fake.knownChat = new CompletableFuture<>();
                fake.host.start(setup);
                fake.started.complete(new Started(permit, LINE));
                check(fake.offeredPermit == permit && fake.attached == null, "an offer confirmed a chat");
                var raw = attachment(LINE.reference());
                var claimed = new Work(raw.command(), raw.claim(), permit, raw.active());
                var reply = fake.recipient.run(claimed);
                check(!reply.isDone() && fake.attached == null, "trusted chat bypassed owner confirmation");
                if (!remainsVisible) {
                    fake.visible = false;
                    fake.host.pause(Pause.BACKGROUND);
                }
                fake.knownChat.complete(true);
                if (remainsVisible) {
                    check("done".equals(reply.join().status()) && fake.attached == claimed,
                            "the owner-confirmed null-session ATTACH did not bind its WATCH permit");
                    check("refused".equals(fake.recipient.run(claimed).join().status()), "ATTACH replay");
                } else {
                    check("refused".equals(reply.join().status()) && fake.attached == null && !fake.connected,
                            "confirmation after visibility loss revived a released lease");
                }
            }
        }
    }

    private static Work attachment(String code) throws org.json.JSONException {
        return attachment(code, UUID.randomUUID());
    }

    private static Work attachment(String code, UUID grant) throws org.json.JSONException {
        UUID id = UUID.randomUUID();
        var command = new Queued(id, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null,
                grant, 7, 1, 1, Kind.ATTACH, NOW, NOW.plusSeconds(20), "test");
        var fields = new JSONObject().put("attach_ref", code);
        var claim = new Claimed(id, command.device(), null, 1, command.kind(), NOW, command.expires(), "test", fields);
        return new Work(command, claim, STARTED.permit(), () -> true);
    }

    private static void unfamiliarChatApprovalUsesTheExistingAttachSession() throws Exception {
        try (var fake = new Fixture()) {
            var request = new AccessRequest(UUID.randomUUID(), UUID.randomUUID(), "Fixture chat", Mode.DRIVE,
                    "attach", SID, java.util.List.of(), "", 15, NOW.plusSeconds(120));
            fake.host.start(SELECTION);
            fake.started.complete(STARTED);
            var wrongSession = new AccessRequest(UUID.randomUUID(), request.client(), "Fixture chat", Mode.DRIVE,
                    "attach", UUID.randomUUID(), java.util.List.of(), "", 15, request.expires());
            fake.host.approveAttach(wrongSession);
            check(fake.approvedRequest == null, "approval drifted to a different session");
            fake.host.pause(Pause.BACKGROUND);
            fake.host.approveAttach(request);
            check(fake.approvedRequest == null, "a paused session approved an attachment");
            fake.host.resume();
            fake.host.approveAttach(request);
            check(request.id().equals(fake.approvedRequest) && request.client().equals(fake.approvedClient)
                    && SID.equals(fake.approvedSession) && LINE.reference().equals(fake.approvedReference)
                    && fake.startCalls == 1 && fake.attachApprovalSucceeded,
                    "the owner approval did not bind the existing attachment and requesting client");
            check(fake.recipient.run(attachment(LINE.reference())).get().status().equals("refused"),
                    "the attach command used a different grant");
            check(fake.recipient.run(attachment(LINE.reference(), fake.attachGrant)).get().status().equals("done"),
                    "the approved client could not attach");
        }
    }

    private static void commandWaitsForAttachApprovalReceipt() throws Exception {
        try (var fake = new Fixture()) {
            fake.attachReply = new CompletableFuture<>();
            var request = new AccessRequest(UUID.randomUUID(), UUID.randomUUID(), "Fixture chat", Mode.DRIVE,
                    "attach", SID, java.util.List.of(), "", 15, NOW.plusSeconds(120));
            fake.host.start(SELECTION);
            fake.started.complete(STARTED);
            fake.host.approveAttach(request);
            var differentGrant = fake.recipient.run(attachment(LINE.reference()));
            var expectedGrant = fake.recipient.run(attachment(LINE.reference(), fake.attachGrant));
            check(!differentGrant.isDone() && !expectedGrant.isDone(), "command passed before the approval receipt");
            fake.attachReply.complete(fake.attachGrant);
            check(fake.attachApprovalSucceeded && differentGrant.get().status().equals("refused")
                    && expectedGrant.get().status().equals("done"), "the pending command did not check the returned grant");
        }
    }

    private static void attachNoticeSurvivesFocusLossAndExplicitResume() throws Exception {
        try (Fixture fake = new Fixture()) {
            fake.host.start(SELECTION);
            fake.started.complete(STARTED);
            var request = new AccessRequest(UUID.randomUUID(), UUID.randomUUID(), "Exact notified chat", Mode.DRIVE,
                    "attach", SID, List.of(), "", 15, NOW.plusSeconds(120));
            fake.visible = false;
            fake.host.pause(Pause.BACKGROUND);
            fake.visible = true;
            check(fake.host.requestAttach(request) && fake.reviewedAttach == null,
                    "notification shade must leave the exact request waiting for explicit resume");
            fake.host.resume();
            check(fake.reviewedAttach == request && !fake.attachApprovalSucceeded,
                    "resuming lost or automatically approved the notified attach request");
            fake.host.approveAttach(fake.reviewedAttach);
            check(fake.attachApprovalSucceeded, "the original notification could not complete after explicit resume");
        }
    }

    private static void delayedNotificationReadWaitsForTheVisibleOwner() {
        var visible = new java.util.concurrent.atomic.AtomicBoolean(true);
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var request = new AccessRequest(UUID.randomUUID(), UUID.randomUUID(), "Notified chat", Mode.DRIVE,
                "attach", SID, List.of(), "", 15, NOW.plusSeconds(120));
        var reply = new CompletableFuture<AccessRequest>();
        var delivered = new ArrayList<AccessRequest>();
        try (var delivery = new NotificationRequestDelivery<AccessRequest>(id -> {
            check(id.equals(request.id()), "notification read changed the request identity");
            reads.incrementAndGet();
            return reply;
        }, visible::get, (value, failure) -> {
            check(failure == null, "unexpected request read failure");
            delivered.add(value);
        }, Runnable::run)) {
            delivery.request(request.id());
            check(reads.get() == 1, "visible notification did not read its request");
            visible.set(false);
            reply.complete(request);
            delivery.visibilityChanged();
            check(delivered.isEmpty() && reads.get() == 1,
                    "a hidden callback delivered or re-fetched the notification");
            visible.set(true);
            delivery.visibilityChanged();
            delivery.visibilityChanged();
            check(delivered.equals(List.of(request)) && reads.get() == 1,
                    "the authenticated notification reply was lost or delivered more than once");
        }

        visible.set(false);
        var abandoned = new CompletableFuture<AccessRequest>();
        var delivery = new NotificationRequestDelivery<AccessRequest>(id -> {
            reads.incrementAndGet();
            return abandoned;
        }, visible::get, (value, failure) -> delivered.add(value), Runnable::run);
        delivery.request(request.id());
        check(reads.get() == 1, "hidden notification initiated a network read");
        visible.set(true);
        delivery.visibilityChanged();
        delivery.close();
        abandoned.complete(request);
        check(delivered.size() == 1, "destroyed activity received a delayed notification");
    }

    private static void attachRequiringCoreUpdateRefusesPendingCommand() throws Exception {
        try (var fake = new Fixture()) {
            fake.attachReply = new CompletableFuture<>();
            var request = new AccessRequest(UUID.randomUUID(), UUID.randomUUID(), "Fixture chat", Mode.DRIVE,
                    "attach", SID, List.of(), "", 15, NOW.plusSeconds(120));
            fake.host.start(SELECTION);
            fake.started.complete(STARTED);
            fake.host.approveAttach(request);
            var pending = fake.recipient.run(attachment(LINE.reference(), fake.attachGrant));
            check(request.id().equals(fake.approvedRequest) && !pending.isDone(),
                    "the command must wait for the requested attach approval");
            fake.attachReply.completeExceptionally(coreUpdate());
            check(fake.attachNeedsUpdateCalls == 1 && fake.attachApprovalCalls == 0,
                    "attach refusal did not show its specific Core update state");
            check("refused".equals(pending.join().status()) && fake.line == LINE && fake.connectCalls == 1,
                    "the unavailable approval consumed the attach code or opened another window");
        }
    }

    private static CompletionException coreUpdate() {
        return new CompletionException(new UpdateRequired(new AndroidLifeGateway.UpdateRequired(null)));
    }

    private static void focusLossCancelsPendingStart() {
        try (var fake = new Fixture()) {
            fake.host.start(SELECTION);
            check(fake.startCalls == 1 && !fake.started.isDone(), "test did not reach a pending start");
            fake.visible = false;
            fake.host.pause(Pause.BACKGROUND);
            check(fake.cancelPendingCalls == 1 && fake.idle, "focus loss did not cancel the pending Core start");
            fake.visible = true;
            fake.started.complete(STARTED);
            check(fake.connectCalls == 0 && !fake.connected && fake.line == null && fake.markedPaused
                    && fake.screenOnCalls == 0 && fake.idle,
                    "a canceled start activated after focus returned");
        }
    }

    private static void commandExpiryStopsTheKit() {
        try (var fake = new Fixture()) {
            fake.host.start(SELECTION);
            fake.started.complete(STARTED);
            var result = fake.recipient.run(browserCommand(Kind.SNAPSHOT, new JSONObject()));
            check(!result.isDone() && fake.kitStarted, "test did not enter the Kit");
            result.cancel(false);
            check(fake.kitStopped && fake.kitWork.isCancelled() && !fake.connected && !fake.keepOn,
                    "expired command kept the real Kit batch active");
        }
    }

    private static void hiddenBrowserWithholdsPendingRead() {
        try (var fake = new Fixture()) {
            fake.host.start(SELECTION);
            fake.started.complete(STARTED);
            var result = fake.recipient.run(browserCommand(Kind.SNAPSHOT, new JSONObject()));
            check(!result.isDone() && fake.kitStarted, "test did not enter the Kit");
            fake.visible = false;
            fake.kitWork.complete(Outcome.done(new JSONObject()));
            check(result.join().status().equals("refused"), "a pending page result crossed the visibility boundary");
        }
    }

    private static void coveringTheBrowserRevokesHistoryAndAttach() throws Exception {
        try (var fake = new Fixture()) {
            fake.host.start(new Setup(Mode.DRIVE, null, null, "Read public history", "research", true));
            fake.started.complete(STARTED);
            fake.attachReply = new CompletableFuture<>();
            var request = new AccessRequest(UUID.randomUUID(), UUID.randomUUID(), "Fixture chat", Mode.DRIVE,
                    "attach", SID, List.of(), "", 15, NOW.plusSeconds(120));
            fake.host.approveAttach(request);
            var attach = fake.recipient.run(attachment(LINE.reference(), fake.attachGrant));
            var history = fake.recipient.run(browserCommand(Kind.HISTORY, new JSONObject().put("limit", 1)));
            check(!attach.isDone() && !history.isDone(), "expected pending history and attach");
            fake.visible = false;
            check(!fake.host.mayShare(LINE) && !fake.host.mayApproveAttach(request), "cover did not withdraw consent");
            fake.host.pause(Pause.BACKGROUND);
            fake.attachReply.complete(fake.attachGrant);
            fake.kitWork.complete(Outcome.done(new JSONObject().put("kind", "history").put("items", new JSONArray())));
            check(!fake.connected && fake.leasePaused && !fake.keepOn && fake.line == null
                    && history.join().status().equals("refused") && attach.join().status().equals("refused"),
                    "covered browser retained Realtime or released pending history or attach");
        }
    }

    private static void pausedBrowserKeepsOnlyTheRoutedActionReceipt() throws Exception {
        try (var fake = new Fixture()) {
            fake.host.start(SELECTION);
            fake.started.complete(STARTED);
            var work = browserCommand(Kind.ACT, new JSONObject());
            var routed = fake.recipient.run(work);
            check(!routed.isDone() && fake.kitStarted, "fixture did not route an action");
            fake.host.pause(Pause.TAKE_OVER);
            check(fake.leasePaused && fake.kitStopped && !fake.connected && !routed.isDone(),
                    "owner takeover lost the action receipt or kept the command window open");
            var rows = new JSONArray().put(new JSONObject().put("step_index", 0).put("outcome", "applied"));
            var partial = new Outcome("paused", new JSONObject().put("reason", "owner_required").put("results", rows));
            fake.kitWork.complete(partial);
            check(routed.join() == partial && fake.recipient.run(work).join().status().equals("refused"),
                    "pause lost the applied prefix or let another action reach the Kit");
        }
    }

    private static void historyRequiresTheOwnersSetupChoice() throws Exception {
        var history = browserCommand(Kind.HISTORY, new JSONObject().put("limit", 1));
        try (var fake = new Fixture()) {
            fake.host.start(SELECTION);
            fake.started.complete(STARTED);
            check(fake.recipient.run(history).join().status().equals("refused") && !fake.kitStarted,
                    "the host sent history to the Kit without owner consent");
        }
        try (var fake = new Fixture()) {
            fake.host.start(new Setup(Mode.DRIVE, null, null, "Find a public document", "research", true));
            fake.started.complete(STARTED);
            fake.host.pause(Pause.BACKGROUND);
            fake.host.resume();
            var result = fake.recipient.run(history);
            check(fake.kitStarted && !result.isDone(), "owner-approved history did not reach the Kit after resume");
        }
    }

    private static Work browserCommand(Kind kind, JSONObject args) {
        UUID id = UUID.randomUUID();
        var command = new Queued(id, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), SID,
                UUID.randomUUID(), 7, 1, 1, kind, NOW, NOW.plusSeconds(1), "test");
        var claim = new Claimed(id, command.device(), SID, 1, command.kind(), command.issued(),
                command.expires(), command.nonce(), args);
        return new Work(command, claim, STARTED.permit(), () -> true);
    }

    private static void historyProjectionUsesRulesAndAuditWithoutRawTitles() throws Exception {
        var events = new ArrayList<String>();
        var work = browserCommand(Kind.HISTORY, new JSONObject().put("limit", 3));
        var source = List.of(
                new GuardedHistory.Entry("permitted", "https://Public.Fixture.invalid:443/login?secret=fixture-token",
                        "Your verification code is 801234"),
                new GuardedHistory.Entry("blocked", "https://blocked.fixture.invalid/path", "Blocked title"),
                new GuardedHistory.Entry("unsafe", "https://user:fixture-password@public.fixture.invalid/path", "Sign in"));
        var history = new GuardedHistory(count -> CompletableFuture.completedFuture(source), (requested, origin) -> {
            check(work == requested, "history rule check lost its command authority");
            events.add("policy " + origin);
            return origin.equals("https://public.fixture.invalid");
        }, (origin, allowed) -> events.add("audit " + origin + " " + allowed));
        var outcome = history.read(work, 3).join();
        check(events.equals(List.of("policy https://public.fixture.invalid", "audit https://public.fixture.invalid true",
                    "policy https://blocked.fixture.invalid", "audit https://blocked.fixture.invalid false", "audit null false")),
                "history did not record each origin policy decision before returning");
        var items = outcome.payload().getJSONArray("items");
        check(outcome.status().equals("done") && items.length() == 1
                    && items.getJSONObject(0).getString("tab_ref").equals("permitted")
                    && items.getJSONObject(0).getString("title").equals("https://public.fixture.invalid"),
                "history exposed a blocked origin, a raw label, or URL credentials");
        var unavailableAudit = new GuardedHistory(count -> CompletableFuture.completedFuture(source),
                (command, origin) -> true, (origin, allowed) -> { throw new IllegalStateException("no audit"); });
        check(unavailableAudit.read(work, 1).isCompletedExceptionally(), "history left the guard when audit was unavailable");
    }

    private static void importedLooseningRequiresThePhonesProof() throws Exception {
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        var pair = generator.generateKeyPair();
        byte[] spki = pair.getPublic().getEncoded();
        var keyId = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(spki));
        var enrollment = new RuleStore.Enrollment("owner", "phone", keyId, "a".repeat(64), spki);
        var rejected = new ArrayList<RuleStore.Rejected>();
        class InMemoryPermanent implements RuleStore.PermanentRules {
            String persisted = "{}";
            public Map<RuleStore.Key, RuleStore.Row> load(RuleStore.Enrollment pin) {
                return AndroidRuleStore.decode(pin, persisted);
            }
            public void replace(RuleStore.Enrollment pin, Map<RuleStore.Key, RuleStore.Row> current) {
                persisted = AndroidRuleStore.encode(pin, current);
            }
        }
        var disk = new InMemoryPermanent();
        var clock = Clock.fixed(NOW, ZoneOffset.UTC);
        var rules = new RuleStore(enrollment, disk, clock, key -> Decision.BLOCKED, rejected::add);
        var key = new RuleStore.Key(TargetKind.GROUP, "_fixture-group", Action.READ, null);
        var statement = new PolicyEditStatement(keyId, enrollment.ownerId(), enrollment.phoneId(), "b".repeat(64),
                enrollment.defaultsRevision(), key.kind(), key.target(), key.action(), Scope.PERMANENT,
                Decision.BLOCKED, Decision.SESSION_ONLY, NOW.getEpochSecond(), NOW.plusSeconds(60).getEpochSecond());
        byte[] bytes = statement.signingBytes();
        var signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(pair.getPrivate());
        signer.update(bytes);
        String signature = Base64.getEncoder().encodeToString(signer.sign());
        rules.importEdits(List.of(new RuleStore.Edit(key, Decision.ALLOW, statement.policyRevision(), null, null),
                new RuleStore.Edit(key, Decision.ALLOW, statement.policyRevision(), bytes, signature)));
        check(rules.decision(key) == Decision.BLOCKED && rejected.size() == 2,
                "unsigned or mismatched loosening changed policy");
        var accepted = new RuleStore.Edit(key, Decision.SESSION_ONLY, statement.policyRevision(), bytes, signature);
        rules.importEdits(List.of(accepted));
        check(rules.decision(key) == Decision.SESSION_ONLY, "valid A9 signature not accepted");
        var blocked = new RuleStore.Edit(key, Decision.BLOCKED, null, null, null);
        rules.importEdits(List.of(blocked));
        check(rules.decision(key) == Decision.BLOCKED, "unsigned tightening failed");

        // The earlier preference format kept one revision on the tightened rule.
        disk.persisted = new JSONObject().put("keyId", keyId).put("defaults", enrollment.defaultsRevision())
                .put("rows", new JSONArray().put(new JSONObject().put("kind", "GROUP").put("target", key.target())
                        .put("action", "READ").put("decision", "BLOCKED").put("revision", statement.policyRevision())))
                .toString();
        rules = new RuleStore(enrollment, disk, clock, ignored -> Decision.BLOCKED, rejected::add);
        var later = new PolicyEditStatement(keyId, enrollment.ownerId(), enrollment.phoneId(), "0".repeat(63) + "5",
                enrollment.defaultsRevision(), key.kind(), key.target(), key.action(), Scope.PERMANENT,
                Decision.BLOCKED, Decision.SESSION_ONLY, NOW.getEpochSecond(), NOW.plusSeconds(60).getEpochSecond());
        signer.initSign(pair.getPrivate());
        signer.update(later.signingBytes());
        var unordered = new RuleStore.Edit(key, Decision.SESSION_ONLY, later.policyRevision(), later.signingBytes(),
                Base64.getEncoder().encodeToString(signer.sign()));
        rules.importEdits(List.of(unordered));
        check(rules.decision(key) == Decision.SESSION_ONLY, "fresh unordered revision was treated as a replay");
        rules.importEdits(List.of(blocked));
        var restored = new RuleStore(enrollment, disk, clock, ignored -> Decision.BLOCKED, rejected::add);
        restored.importEdits(List.of(accepted, unordered));
        check(restored.decision(key) == Decision.BLOCKED && rejected.size() == 4
                && rejected.get(rejected.size() - 2).reason() == RuleStore.Refusal.STALE_REVISION
                && rejected.get(rejected.size() - 1).reason() == RuleStore.Refusal.STALE_REVISION,
                "replayed statement loosened a tightened rule after reopening");
    }

    private static void ruleSnapshotKeepsItsExactChoicesAndMembership() throws Exception {
        var defaults = "a".repeat(64);
        var store = new RuleStore(new RuleStore.Enrollment("owner", "phone", "b".repeat(64), defaults, new byte[0]),
                new MemoryRules(Map.of()), Clock.fixed(NOW, ZoneOffset.UTC), ignored -> Decision.ALLOW, ignored -> {});
        String origin = "https://member.fixture.invalid";
        var group = UUID.randomUUID();
        var blocked = new JSONObject().put("action", "read").put("decision", "blocked").put("scopedDecision", "blocked");
        var siteChoice = new JSONObject().put("action", "read").put("decision", "blocked")
                .put("scopedDecision", "session-only");
        var groupRow = new JSONObject().put("kind", "group").put("target", "_" + group)
                .put("permanent", new JSONArray().put(blocked));
        var siteRow = new JSONObject().put("kind", "site").put("target", origin)
                .put("permanent", new JSONArray().put(siteChoice));
        var policy = new JSONObject().put("revision", "c".repeat(64)).put("defaultsRevision", defaults)
                .put("targets", new JSONArray().put(groupRow).put(siteRow));
        var member = new JSONObject().put("id", group.toString()).put("sites", new JSONArray().put(origin));
        var first = BrowserRuleSnapshot.importPolicy(new AndroidLifeGateway.RulesSnapshot(policy, new JSONArray().put(member)),
                null, defaults, store);
        check(first.scoped(origin, Action.READ, false) == Decision.BLOCKED, "a group's restriction must apply to its member");
        policy.put("revision", "d".repeat(64));
        siteChoice.put("decision", "session-only");
        member.put("sites", new JSONArray());
        var second = BrowserRuleSnapshot.importPolicy(new AndroidLifeGateway.RulesSnapshot(policy, new JSONArray().put(member)),
                null, defaults, store);
        check(first.scoped(origin, Action.READ, false) == Decision.BLOCKED
                && second.scoped(origin, Action.READ, false) == Decision.SESSION_ONLY,
                "the inherited group rule overwrote the site's exact choice or prior membership changed");
        var siteKey = new RuleStore.Key(TargetKind.SITE, origin, Action.READ, null);
        store.importEdits(List.of(new RuleStore.Edit(siteKey, Decision.BLOCKED, null, null, null)));
        check(second.scoped(origin, Action.READ, false) == Decision.SESSION_ONLY,
                "a newer rule was read through an older policy snapshot");
    }

    private static void coreGroupProofDoesNotAuthorizeAnUnrelatedSite() throws Exception {
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        var pair = generator.generateKeyPair();
        byte[] spki = pair.getPublic().getEncoded();
        var keyId = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(spki));
        var enrollment = new RuleStore.Enrollment("owner", "phone", keyId, "a".repeat(64), spki);
        var later = Clock.fixed(NOW.plusSeconds(300), ZoneOffset.UTC);
        var rejected = new ArrayList<RuleStore.Rejected>();
        var store = new RuleStore(enrollment, new MemoryRules(Map.of()), later,
                key -> Decision.BLOCKED, rejected::add);
        var group = UUID.randomUUID();
        String member = "https://member.fixture.invalid";
        String unrelated = "https://unrelated.fixture.invalid";
        var statement = new PolicyEditStatement(keyId, enrollment.ownerId(), enrollment.phoneId(), "b".repeat(64),
                enrollment.defaultsRevision(), TargetKind.GROUP, "_" + group, Action.READ, Scope.PERMANENT,
                Decision.BLOCKED, Decision.SESSION_ONLY, NOW.getEpochSecond(), NOW.plusSeconds(60).getEpochSecond());
        var signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(pair.getPrivate());
        signer.update(statement.signingBytes());
        var proof = new JSONObject().put("statement", new String(statement.signingBytes(), java.nio.charset.StandardCharsets.US_ASCII))
                .put("signatureBase64", Base64.getEncoder().encodeToString(signer.sign()));
        var choice = new JSONObject().put("action", "read").put("decision", "session-only")
                .put("scopedDecision", "session-only").put("unsigned", false).put("policyEdit", proof)
                .put("acceptedAt", NOW.plusSeconds(5).toString());
        var groupRule = new JSONObject().put("kind", "group").put("target", "_" + group)
                .put("permanent", new JSONArray().put(choice));
        var wrongSite = new JSONObject().put("kind", "site").put("target", unrelated)
                .put("permanent", new JSONArray().put(choice));
        var policy = new JSONObject().put("revision", "c".repeat(64)).put("defaultsRevision", enrollment.defaultsRevision())
                .put("targets", new JSONArray().put(groupRule).put(wrongSite));
        var membership = new JSONArray().put(new JSONObject().put("id", group.toString())
                .put("sites", new JSONArray().put(member)));
        var snapshot = BrowserRuleSnapshot.importPolicy(new AndroidLifeGateway.RulesSnapshot(policy, membership),
                null, enrollment.defaultsRevision(), store);
        check(snapshot.scoped(member, Action.READ, false) == Decision.SESSION_ONLY
                && snapshot.scoped(unrelated, Action.READ, false) == null && rejected.size() == 1,
                "an inherited group proof escaped its scope or a permanent proof expired after acceptance");
    }

    private static void maskedSiteProofKeepsPriorDecisionUntilAnExactProofIsAvailable() throws Exception {
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        var pair = generator.generateKeyPair();
        byte[] spki = pair.getPublic().getEncoded();
        var keyId = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(spki));
        var pin = new RuleStore.Enrollment("owner", "phone", keyId, "a".repeat(64), spki);
        String origin = "https://masked.fixture.invalid";
        var siteKey = new RuleStore.Key(TargetKind.SITE, origin, Action.READ, null);
        var group = UUID.randomUUID();
        var groupKey = new RuleStore.Key(TargetKind.GROUP, "_" + group, Action.READ, null);
        var signer = Signature.getInstance("SHA256withECDSA");
        var rejected = new ArrayList<RuleStore.Rejected>();
        var store = new RuleStore(pin,
                new MemoryRules(Map.of(siteKey, new RuleStore.Row(Decision.BLOCKED, java.util.Set.of()))),
                Clock.fixed(NOW.plusSeconds(10), ZoneOffset.UTC), ignored -> Decision.BLOCKED, rejected::add);

        var groupEdit = new PolicyEditStatement(keyId, pin.ownerId(), pin.phoneId(), "b".repeat(64),
                pin.defaultsRevision(), groupKey.kind(), groupKey.target(), Action.READ, Scope.PERMANENT,
                Decision.BLOCKED, Decision.ASK_EVERY_TIME, NOW.getEpochSecond(), NOW.plusSeconds(60).getEpochSecond());
        var siteEdit = new PolicyEditStatement(keyId, pin.ownerId(), pin.phoneId(), "c".repeat(64),
                pin.defaultsRevision(), siteKey.kind(), siteKey.target(), Action.READ, Scope.PERMANENT,
                Decision.BLOCKED, Decision.ALLOW, NOW.getEpochSecond(), NOW.plusSeconds(60).getEpochSecond());
        var groupProof = signedChoice(signer, pair, groupEdit, "ask-every-time");
        var maskedSite = new JSONObject(groupProof.toString()).put("scopedDecision", "allow");
        var groupRow = new JSONObject().put("kind", "group").put("target", groupKey.target())
                .put("permanent", new JSONArray().put(groupProof));
        var siteRow = new JSONObject().put("kind", "site").put("target", origin)
                .put("permanent", new JSONArray().put(maskedSite));
        var policy = new JSONObject().put("revision", "d".repeat(64)).put("defaultsRevision", pin.defaultsRevision())
                .put("targets", new JSONArray().put(groupRow).put(siteRow));
        var membership = new JSONArray().put(new JSONObject().put("id", group.toString())
                .put("sites", new JSONArray().put(origin)));

        var masked = BrowserRuleSnapshot.importPolicy(new AndroidLifeGateway.RulesSnapshot(policy, membership),
                null, pin.defaultsRevision(), store);
        check(masked.scoped(origin, Action.READ, false) == Decision.BLOCKED
                    && rejected.equals(List.of(new RuleStore.Rejected(siteKey, RuleStore.Refusal.MISSING_PROOF))),
                "an inherited group receipt opened a locally blocked site");

        siteRow.put("permanent", new JSONArray().put(signedChoice(signer, pair, siteEdit, "allow")));
        policy.put("revision", "e".repeat(64));
        var exact = BrowserRuleSnapshot.importPolicy(new AndroidLifeGateway.RulesSnapshot(policy, new JSONArray()),
                null, pin.defaultsRevision(), store);
        check(exact.scoped(origin, Action.READ, false) == Decision.ALLOW, "a valid exact received proof did not open the site");
        siteRow.put("permanent", new JSONArray().put(maskedSite));
        policy.put("revision", "f".repeat(64));
        var withAcceptedSite = BrowserRuleSnapshot.importPolicy(new AndroidLifeGateway.RulesSnapshot(policy, membership),
                null, pin.defaultsRevision(), store);
        check(withAcceptedSite.scoped(origin, Action.READ, false) == Decision.ASK_EVERY_TIME,
                "the inherited group decision did not tighten the locally verified site preference");
    }

    private static JSONObject signedChoice(Signature signer, java.security.KeyPair keys,
            PolicyEditStatement statement, String decision) throws Exception {
        var bytes = statement.signingBytes();
        signer.initSign(keys.getPrivate());
        signer.update(bytes);
        var proof = new JSONObject().put("statement", new String(bytes, java.nio.charset.StandardCharsets.US_ASCII))
                .put("signatureBase64", Base64.getEncoder().encodeToString(signer.sign()));
        return new JSONObject().put("action", "read").put("decision", decision).put("scopedDecision", decision)
                .put("unsigned", false).put("policyEdit", proof).put("acceptedAt", NOW.plusSeconds(5).toString());
    }

    private static final class MemoryRules implements RuleStore.PermanentRules {
        private Map<RuleStore.Key, RuleStore.Row> rows;
        MemoryRules(Map<RuleStore.Key, RuleStore.Row> initial) { rows = Map.copyOf(initial); }
        public Map<RuleStore.Key, RuleStore.Row> load(RuleStore.Enrollment enrollment) { return rows; }
        public void replace(RuleStore.Enrollment enrollment, Map<RuleStore.Key, RuleStore.Row> updated) {
            rows = Map.copyOf(updated);
        }
    }

    private static final class Fixture implements Gateway, Surface, AutoCloseable {
        final CompletableFuture<Started> started = new CompletableFuture<>();
        CompletableFuture<Started> resumeReply = CompletableFuture.completedFuture(STARTED);
        CompletableFuture<Boolean> knownChat;
        Permit offeredPermit;
        Work attached;
        final CompletableFuture<Outcome> kitWork = new CompletableFuture<>();
        final FakeClock clock = new FakeClock();
        Runnable expire;
        final BrowserSessionHost host = new BrowserSessionHost(this, this, new Kit() {
            @Override public CompletableFuture<Outcome> execute(Work work) {
                kitStarted = true;
                return kitWork;
            }
            @Override public void offered(Permit permit, Attach line) { offeredPermit = permit; }
            @Override public CompletableFuture<Boolean> confirmKnownAttach(Work work) { return knownChat; }
            @Override public void attachAccepted(Work work) { attached = work; }
            @Override public void pause() { kitStopped = true; }
            @Override public void end() { kitStopped = true; kitEnded = true; }
        }, new ApprovalStore(clock), clock, Runnable::run, (delay, task) -> {
            if (delay != 900_000) return () -> {};
            expire = task;
            return () -> expire = null;
        });
        boolean connected, keepOn, markedPaused, idle, kitStarted, kitStopped, expectsUnavailable, sawUnavailable;
        boolean canRetry, stopOnConnect, leasePaused, kitEnded;
        CommandGateway nativeGateway;
        CommandGateway.AuthorizedPermit nativeApproval;
        boolean stopThrowsAfterRevocation;
        boolean visible = true;
        boolean updateCanResume;
        int resumeCalls, startCalls, cancelPendingCalls, connectCalls, screenOnCalls, stopCalls;
        int needsUpdateCalls, attachNeedsUpdateCalls, attachApprovalCalls;
        AccessRequest reviewedAttach;
        UUID approvedRequest, approvedClient, approvedSession, endedSession;
        final UUID attachGrant = UUID.randomUUID();
        CompletableFuture<UUID> attachReply = CompletableFuture.completedFuture(attachGrant);
        String approvedReference;
        boolean attachApprovalSucceeded;
        Pause paused;
        Attach line;
        Recipient recipient;

        public CompletableFuture<Started> start(Setup selection) {
            startCalls++;
            if (nativeGateway != null) {
                var authorization = nativeGateway.beginAuthorization();
                return started.thenApply(receipt -> {
                    if (receipt != null) nativeApproval = authorization.complete(receipt.permit());
                    return receipt;
                });
            }
            return started;
        }
        public CompletableFuture<Started> resume(Started paused) {
            resumeCalls++;
            return resumeReply;
        }
        public CompletableFuture<UUID> approveAttach(UUID session, String reference, UUID request, UUID client) {
            approvedSession = session;
            approvedReference = reference;
            approvedRequest = request;
            approvedClient = client;
            return attachReply;
        }
        public Lease connect(Permit permit, Recipient recipient) {
            connectCalls++;
            this.recipient = recipient;
            connected = true;
            if (nativeGateway != null) {
                check(nativeApproval != null && nativeApproval.permit().equals(permit),
                        "the browser used another approval receipt");
            }
            var window = nativeGateway == null ? null : nativeGateway.open(nativeApproval, recipient);
            if (stopOnConnect) recipient.stopped();
            return new Lease() {
                public void pause() {
                    if (window != null) window.pause();
                    leasePaused = true;
                    connected = false;
                }
                public void close() {
                    if (window != null) window.close();
                    connected = false;
                }
            };
        }
        public void pause(UUID id, Pause reason) { markedPaused = id.equals(SID); }
        public void sessionEnded(UUID id) { endedSession = id; }
        public void cancelPending() { cancelPendingCalls++; }
        public void stop() {
            stopCalls++;
            if (nativeGateway != null) nativeGateway.stopLocal();
            connected = false;
            if (stopThrowsAfterRevocation) throw new IllegalStateException("Core is offline");
        }
        public boolean visibleAndUnlocked() { return visible; }
        public void prepare(Setup selection) {}
        public void active(Mode mode) {}
        public void keepScreenOn(boolean on) {
            if (on) screenOnCalls++;
            keepOn = on;
        }
        public void attach(Attach line) { this.line = line; }
        public void attachApproval(boolean approved) {
            attachApprovalCalls++;
            attachApprovalSucceeded = approved;
        }
        public void attachNeedsUpdate() { attachNeedsUpdateCalls++; }
        public void reviewAttach(AccessRequest request) { reviewedAttach = request; }
        public void paused(Pause reason) { paused = reason; }
        public void idle() { idle = true; }
        public void unavailable(boolean canResume) {
            check(expectsUnavailable, "unexpected host error");
            sawUnavailable = true;
            canRetry = canResume;
        }
        public void needsUpdate(boolean canResume) {
            needsUpdateCalls++;
            updateCanResume = canResume;
        }
        public void close() { host.close(); }
    }

    private static final class FakeClock extends Clock {
        Instant now = NOW;
        java.util.function.Supplier<Instant> clockReads = () -> now;

        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        public Instant instant() { return clockReads.get(); }
    }

    private static void check(boolean passed, String what) {
        if (!passed) throw new AssertionError(what);
    }
}
