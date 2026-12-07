package io.github.mymayankyadav.lemma.browser.session;

import static io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.*;
import static io.github.mymayankyadav.lemma.gateway.CommandGateway.*;

import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement;
import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.Scope;
import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.TargetKind;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.AccessRequest;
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
import org.json.JSONObject;
import org.json.JSONArray;

public final class BrowserSessionHostTest {
    static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    static final UUID SID = UUID.randomUUID();
    static final Attach LINE = new Attach("LMA-123", "attach-fixture", NOW.plusSeconds(300));
    static final Started STARTED = new Started(new Permit(Mode.DRIVE, SID, null, null, 7, NOW.plusSeconds(900)), LINE);
    static final Setup SELECTION = new Setup(Mode.DRIVE, null, null, "Find a public document", "research", false);

    public static void main(String[] args) throws Exception {
        backgroundPausesAndRequiresOwnerResume();
        repeatedResumeDoesNotDuplicateTheRequest();
        failedResumeCanBeRetried();
        receiptExpiringDuringActivationIsRefused();
        stopDuringConnectionDoesNotActivate();
        attachFlowAgainstFakeGateway();
        phoneStartRefusesUnexpectedChatBinding();
        unfamiliarChatApprovalUsesTheExistingAttachSession();
        commandWaitsForAttachApprovalReceipt();
        lateStartDoesNotConnect();
        commandExpiryStopsTheKit();
        hiddenBrowserWithholdsPendingRead();
        historyRequiresTheOwnersSetupChoice();
        importedLooseningRequiresThePhonesProof();
        coreGroupProofDoesNotAuthorizeAnUnrelatedSite();
        ruleSnapshotKeepsItsExactChoicesAndMembership();
        System.out.println("A8_SESSION_PASS");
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

    private static void lateStartDoesNotConnect() {
        try (var fake = new Fixture()) {
            fake.host.start(SELECTION);
            fake.visible = false;
            fake.host.pause(Pause.BACKGROUND);
            fake.started.complete(STARTED);
            check(!fake.connected && fake.line == null && fake.markedPaused && !fake.keepOn && fake.idle,
                    "a late start opened an unobserved seat");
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
                new RuleStore.PermanentRules() {
                    public Map<RuleStore.Key, RuleStore.Row> load(RuleStore.Enrollment pin) { return Map.of(); }
                    public void replace(RuleStore.Enrollment pin, Map<RuleStore.Key, RuleStore.Row> rows) {}
                }, Clock.fixed(NOW, ZoneOffset.UTC), ignored -> Decision.ALLOW, ignored -> {});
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
        var store = new RuleStore(enrollment, new RuleStore.PermanentRules() {
            public Map<RuleStore.Key, RuleStore.Row> load(RuleStore.Enrollment current) { return Map.of(); }
            public void replace(RuleStore.Enrollment current, Map<RuleStore.Key, RuleStore.Row> output) {}
        }, later, key -> Decision.BLOCKED, rejected::add);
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

    private static final class Fixture implements Gateway, Surface, AutoCloseable {
        final CompletableFuture<Started> started = new CompletableFuture<>();
        CompletableFuture<Started> resumeReply = CompletableFuture.completedFuture(STARTED);
        final CompletableFuture<Outcome> kitWork = new CompletableFuture<>();
        final FakeClock clock = new FakeClock();
        final BrowserSessionHost host = new BrowserSessionHost(this, this, new Kit() {
            @Override public CompletableFuture<Outcome> execute(Work work) {
                kitStarted = true;
                return kitWork;
            }
            @Override public void pause() { kitStopped = true; }
        }, new ApprovalStore(clock), clock, Runnable::run, (delay, task) -> () -> {});
        boolean connected, keepOn, markedPaused, idle, kitStarted, kitStopped, expectsUnavailable, sawUnavailable;
        boolean canRetry, stopOnConnect;
        boolean visible = true;
        int resumeCalls, startCalls;
        UUID approvedRequest, approvedClient, approvedSession;
        final UUID attachGrant = UUID.randomUUID();
        CompletableFuture<UUID> attachReply = CompletableFuture.completedFuture(attachGrant);
        String approvedReference;
        boolean attachApprovalSucceeded;
        Pause paused;
        Attach line;
        Recipient recipient;

        public CompletableFuture<Started> start(Setup selection) {
            startCalls++;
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
        public AutoCloseable connect(Permit permit, Recipient recipient) {
            this.recipient = recipient;
            connected = true;
            if (stopOnConnect) recipient.stopped();
            return () -> connected = false;
        }
        public void pause(UUID id, Pause reason) { markedPaused = id.equals(SID); }
        public void stop() { connected = false; }
        public boolean visibleAndUnlocked() { return visible; }
        public void prepare(Setup selection) {}
        public void active(Mode mode) {}
        public void keepScreenOn(boolean on) { keepOn = on; }
        public void attach(Attach line) { this.line = line; }
        public void attachApproval(boolean approved) { attachApprovalSucceeded = approved; }
        public void paused(Pause reason) { paused = reason; }
        public void idle() { idle = true; }
        public void unavailable(boolean canResume) {
            check(expectsUnavailable, "unexpected host error");
            sawUnavailable = true;
            canRetry = canResume;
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
