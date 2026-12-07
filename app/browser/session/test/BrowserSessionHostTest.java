package io.github.mymayankyadav.lemma.browser.session;

import static io.github.mymayankyadav.lemma.browser.session.BrowserSessionHost.*;
import static io.github.mymayankyadav.lemma.gateway.CommandGateway.*;

import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement;
import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.Scope;
import io.github.mymayankyadav.lemma.bridge.PolicyEditStatement.TargetKind;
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

public final class BrowserSessionHostTest {
    static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    static final UUID SID = UUID.randomUUID();
    static final Attach LINE = new Attach("test-code", NOW.plusSeconds(300));
    static final Started STARTED = new Started(new Permit(Mode.DRIVE, SID, null, null, 7, NOW.plusSeconds(900)), LINE);
    static final Setup SELECTION = new Setup(Mode.DRIVE, null, null, "Find a public document", "research", false);

    public static void main(String[] args) throws Exception {
        backgroundPausesAndRequiresOwnerResume();
        attachFlowAgainstFakeGateway();
        lateStartDoesNotConnect();
        importedLooseningRequiresThePhonesProof();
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

    private static void attachFlowAgainstFakeGateway() throws Exception {
        try (var fake = new Fixture()) {
            fake.host.start(SELECTION);
            check(!fake.connected && fake.line == null, "attach appeared before the authenticated start response");
            fake.started.complete(STARTED);
            check(fake.line.line().equals("Use Lemma's browser_read to attach with code test-code.")
                    && fake.host.mayShare(LINE), "attach line cannot be copied or opened");
            check(fake.recipient.run(attachment("wrong-code")).get().status().equals("refused"), "wrong code accepted");
            var good = fake.recipient.run(attachment("test-code")).get();
            check(good.status().equals("done") && good.payload().getString("session_id").equals(SID.toString()),
                    "core did not receive the active session id");
            check(fake.line == null && !fake.host.mayShare(LINE)
                    && fake.recipient.run(attachment("test-code")).get().status().equals("refused"),
                    "attach code was reusable");
        }
        try (var fake = new Fixture()) {
            fake.host.start(SELECTION);
            fake.started.complete(STARTED);
            fake.clock.now = NOW.plusSeconds(300);
            check(!fake.host.mayShare(LINE)
                    && fake.recipient.run(attachment("test-code")).get().status().equals("refused"),
                    "expired attach line still worked");
            check(fake.connected, "attach expiry ended the session prematurely");
        }
    }

    private static Work attachment(String code) throws org.json.JSONException {
        UUID id = UUID.randomUUID();
        var command = new Queued(id, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null,
                UUID.randomUUID(), 7, 1, 1, Kind.ATTACH, NOW, NOW.plusSeconds(20), "test");
        var fields = new JSONObject().put("attach_ref", code);
        var claim = new Claimed(id, command.device(), null, 1, command.kind(), NOW, command.expires(), "test", fields);
        return new Work(command, claim, STARTED.permit(), () -> true);
    }

    private static void lateStartDoesNotConnect() {
        try (var fake = new Fixture()) {
            fake.host.start(SELECTION);
            fake.visible = false;
            fake.host.pause(Pause.BACKGROUND);
            fake.started.complete(STARTED);
            check(!fake.connected && fake.line == null && fake.markedPaused && !fake.keepOn,
                    "a late start opened an unobserved seat");
        }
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
            Map<RuleStore.Key, RuleStore.Row> persisted = Map.of();
            public Map<RuleStore.Key, RuleStore.Row> load(RuleStore.Enrollment pin) { return persisted; }
            public void replace(RuleStore.Enrollment pin, Map<RuleStore.Key, RuleStore.Row> current) {
                persisted = Map.copyOf(current);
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
        rules.importEdits(List.of(new RuleStore.Edit(key, Decision.BLOCKED, null, null, null)));
        check(rules.decision(key) == Decision.BLOCKED, "unsigned tightening failed");
        var restored = new RuleStore(enrollment, disk, clock, ignored -> Decision.BLOCKED, rejected::add);
        restored.importEdits(List.of(accepted));
        check(restored.decision(key) == Decision.BLOCKED
                && rejected.get(rejected.size() - 1).reason() == RuleStore.Refusal.STALE_REVISION,
                "replayed statement loosened a tightened rule");
    }

    private static final class Fixture implements Gateway, Surface, AutoCloseable {
        final CompletableFuture<Started> started = new CompletableFuture<>();
        final FakeClock clock = new FakeClock();
        final BrowserSessionHost host = new BrowserSessionHost(this, this,
                work -> CompletableFuture.completedFuture(Outcome.refused("unsupported")),
                new ApprovalStore(clock), clock, Runnable::run, (delay, task) -> () -> {});
        boolean connected, keepOn, markedPaused;
        boolean visible = true;
        Pause paused;
        Attach line;
        Recipient recipient;

        public CompletableFuture<Started> start(Setup selection) { return started; }
        public CompletableFuture<Started> resume(Started paused) { return CompletableFuture.completedFuture(paused); }
        public AutoCloseable connect(Permit permit, Recipient recipient) {
            this.recipient = recipient;
            connected = true;
            return () -> connected = false;
        }
        public void pause(UUID id, Pause reason) { markedPaused = id.equals(SID); }
        public void stop() { connected = false; }
        public boolean visibleAndUnlocked() { return visible; }
        public void prepare(Setup selection) {}
        public void active(Mode mode) {}
        public void keepScreenOn(boolean on) { keepOn = on; }
        public void attach(Attach line) { this.line = line; }
        public void paused(Pause reason) { paused = reason; }
        public void unavailable() { throw new AssertionError("unexpected host error"); }
        public void close() { host.close(); }
    }

    private static final class FakeClock extends Clock {
        Instant now = NOW;

        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        public Instant instant() { return now; }
    }

    private static void check(boolean passed, String what) {
        if (!passed) throw new AssertionError(what);
    }
}
