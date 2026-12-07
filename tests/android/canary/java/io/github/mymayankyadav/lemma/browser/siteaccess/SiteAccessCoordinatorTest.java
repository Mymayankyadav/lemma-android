package io.github.mymayankyadav.lemma.browser.siteaccess;

import static io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

public final class SiteAccessCoordinatorTest {
    private static final String OWNER = "a20-fixture-owner";
    private static final String PHONE = "a20-fixture-phone";
    private static final String SESSION = "a20-fixture-session";
    private static final String REVISION = "c".repeat(64);
    private static final String APPROVAL = "a20-approval";
    private static final String ORIGIN = "https://reading.fixture.invalid:8443";
    private static final String INSTALLED = "https://installed.fixture.invalid";
    private static final String NEVER = "https://sub.never.fixture.invalid";
    private static final String REASON = "Read the synthetic page for Example Person";
    private static final Instant NOW = Instant.parse("2026-12-07T10:00:00Z");
    private static final Selection READ_FOR_SESSION = new Selection(Level.READ_ONLY, Duration.SESSION);
    private static final Selection EVERYDAY_PERMANENT = new Selection(Level.EVERYDAY, Duration.UNTIL_REVOKED);

    private SiteAccessCoordinatorTest() {}

    public static void main(String[] args) throws Exception {
        var temp = Files.createTempDirectory("a20-coordinator-test-");
        try {
            grantsAndRevokes(new Fixture(temp.resolve("grant")));
            refusesNeverAskDeclineAndTimeout(new Fixture(temp.resolve("refuse")));
            rejectsInvalidReasons(new Fixture(temp.resolve("reason")));
            rejectsInstalledOnlySelections(new Fixture(temp.resolve("selection")));
            observesPhoneAndDeviceInstalledRevokes(new Fixture(temp.resolve("installed")));
            queuedPhoneRevokeDoesNotCreateAnotherOperation(new Fixture(temp.resolve("phone-command")));
            revokesFromIdleSettings(new Fixture(temp.resolve("idle")));
            expiresSessionGrants(new Fixture(temp.resolve("end")));
            activatesBeforePublishingFinalResult(new Fixture(temp.resolve("pending")));
            doesNotGrantAfterMirrorFailure(new Fixture(temp.resolve("mirror")));
            doesNotMirrorAfterStorageFailure(new Fixture(temp.resolve("stage-failed")));
            doesNotGrantAfterActivationFailure(new Fixture(temp.resolve("activate-failed")));
            finalReceiptNeedsNoFurtherStorageWrite(new Fixture(temp.resolve("acknowledged")));
            doesNotSendAnInvalidProof(new Fixture(temp.resolve("invalid-proof")));
            doesNotGrantAfterAuditFailure(new Fixture(temp.resolve("audit")));
            doesNotGrantAfterRevokeDuringMirror(new Fixture(temp.resolve("race")));
            doesNotGrantAfterOwnerLeaves(new Fixture(temp.resolve("left")));
        } finally {
            try (var paths = Files.walk(temp)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        System.out.println("SiteAccessCoordinatorTest passed");
    }

    private static void grantsAndRevokes(Fixture f) {
        var request = new Request("request-1", ORIGIN, Level.EVERYDAY, REASON, Source.CHAT);
        var result = f.coordinator.request(request, f.session);
        var retry = f.coordinator.request(request, f.session);
        check(f.ui.shows == 1 && !result.isDone() && !retry.isDone(), "one pending sheet per request ID");
        check(ORIGIN.equals(f.ui.origin) && REASON.equals(f.ui.reason), "display the exact origin and reason");
        check(f.signatures == 0, "the passkey operation must wait for owner approval");
        f.ui.approve(READ_FOR_SESSION);
        check(f.signatures == 1 && !result.isDone(), "a signed proof waits for gateway confirmation and storage");
        f.worker.drain();
        check(result.join().granted() && result.join().equals(retry.join()), "return the same confirmed grant on repeat");
        var saved = f.coordinator.snapshot(f.session).grants().get(0).statement();
        check(saved.group().equals(SiteGrant.REFERENCE) && saved.sessionId().equals(SESSION)
                && saved.expiresAtEpochSecond() == f.session.expires().getEpochSecond(), "honor the owner's tighter defaults");
        check(f.coordinator.list(f.session).stream().anyMatch(entry -> saved.grantId().equals(entry.grantId())
                        && entry.status() == SiteStatus.ACTIVE),
                "the settings list exposes the verified grant");
        check(f.coordinator.request(new Request("request-2", ORIGIN, Level.EVERYDAY, REASON, Source.CHAT),
                f.session).join().refusal() == Refusal.INVALID && f.ui.shows == 1, "do not stack duplicate active grants");

        var selector = new Revocation(saved.grantId(), null);
        var revocation = f.coordinator.revoke(selector, Source.PHONE, f.session);
        check(!revocation.isDone() && f.coordinator.snapshot(f.session).revokedGrantIds().contains(saved.grantId()),
                "the next evaluation gets the revoke fence before the confirmation goes back");
        check(f.coordinator.list(f.session).stream().anyMatch(entry -> saved.grantId().equals(entry.grantId())
                        && entry.status() == SiteStatus.REVOKING),
                "settings keeps the grant visible as revoking before the worker runs");
        f.gateway.onRevoke = ignored -> check(f.coordinator.list(f.session).stream().anyMatch(entry ->
                        saved.grantId().equals(entry.grantId()) && entry.status() == SiteStatus.REVOKING),
                "settings keeps the grant visible while the gateway confirms the durable revoke");
        f.worker.drain();
        check(revocation.join().revoked() && f.coordinator.snapshot(f.session).grants().isEmpty(), "phone revoke deletes the grant");
        check(f.coordinator.list(f.session).stream().noneMatch(entry -> saved.grantId().equals(entry.grantId())),
                "the confirmed revoke removes the grant from settings");
        f.gateway.onRevoke = ignored -> {};
        var deviceRetry = f.coordinator.revoke(selector, Source.IPAD, f.session);
        f.worker.drain();
        check(deviceRetry.join().revoked(), "a repeated authenticated remote revoke is idempotent");
        var rows = f.audit.stream().filter(row -> row.event() == Event.REVOCATION).toList();
        check(rows.size() == 2 && rows.get(0).source() == Source.PHONE && rows.get(1).source() == Source.IPAD
                && rows.stream().allMatch(row -> ORIGIN.equals(row.origin()) && row.level() == Level.READ_ONLY
                        && row.duration() == Duration.SESSION && row.time().equals(NOW)), "revoke audit metadata on both paths");
        check(f.audit.stream().noneMatch(row -> row.toString().contains(REASON) || row.toString().contains("Example Person")),
                "audit must not contain the chat's reason");
    }

    private static void refusesNeverAskDeclineAndTimeout(Fixture f) {
        var blocked = f.coordinator.request(new Request("never-1", NEVER, Level.EVERYDAY, REASON, Source.CHAT), f.session);
        check(blocked.join().refusal() == Refusal.NEVER_ASK && f.ui.shows == 0 && f.signatures == 0,
                "requestability is checked before showing the sheet");
        for (var refusal : List.of(Refusal.DECLINED, Refusal.TIMEOUT)) {
            var request = new Request("request-" + refusal.wireName, ORIGIN, Level.READ_ONLY, REASON, Source.STEP);
            var reply = f.coordinator.request(request, f.session);
            f.ui.refuse(refusal);
            check(reply.join().refusal() == refusal, "sheet refusal is returned unchanged");
        }
        check(f.signatures == 0 && f.gateway.mirrors == 0 && f.audit.size() == 6,
                "all requests and refusals are audited without signing or mirroring");
    }

    private static void rejectsInvalidReasons(Fixture f) {
        var missing = new Request("empty-reason", ORIGIN, Level.READ_ONLY, "", Source.CHAT);
        check(f.coordinator.request(missing, f.session).join().refusal() == Refusal.INVALID && f.ui.shows == 0,
                "an empty reason is refused without an approval sheet");
        String reason = "\uD83D\uDD0E".repeat(280);
        var withinLimit = new Request("long-reason", ORIGIN, Level.READ_ONLY, reason, Source.CHAT);
        var pending = f.coordinator.request(withinLimit, f.session);
        check(!pending.isDone() && f.ui.shows == 1 && f.ui.reason.equals(reason),
                "280 supplemental code points fit even when their UTF-16 length is greater");
        var malformedRetry = new Request(withinLimit.id(), ORIGIN, Level.READ_ONLY, "", Source.CHAT);
        var rejected = f.coordinator.request(malformedRetry, f.session);
        check(rejected.isDone() && rejected.join().refusal() == Refusal.INVALID,
                "invalid reason on a repeat ID cannot reuse the pending approval");
        f.ui.refuse(Refusal.DECLINED);
        var tooLong = new Request("too-long-reason", ORIGIN, Level.READ_ONLY, reason + "x", Source.CHAT);
        check(f.coordinator.request(tooLong, f.session).join().refusal() == Refusal.INVALID && f.ui.shows == 1,
                "281 code points require refusal without another sheet");
    }

    private static void rejectsInstalledOnlySelections(Fixture f) {
        var transaction = new Request("transaction", ORIGIN, Level.TRANSACTION, REASON, Source.CHAT);
        check(f.coordinator.request(transaction, f.session).join().refusal() == Refusal.INVALID && f.ui.shows == 0,
                "the transaction group is available for installed listings only");
        for (var selection : List.of(new Selection(Level.TRANSACTION, Duration.SESSION),
                new Selection(Level.READ_ONLY, Duration.INSTALLED))) {
            var request = new Request("bad-selection-" + f.ui.shows, ORIGIN, Level.READ_ONLY, REASON, Source.CHAT);
            var answer = f.coordinator.request(request, f.session);
            f.ui.approve(selection);
            check(answer.join().refusal() == Refusal.INVALID, "do not accept installed-only approval selections");
        }
        check(f.signatures == 0 && f.gateway.mirrors == 0, "a rejected selection never reaches a signer or gateway");
    }

    private static void observesPhoneAndDeviceInstalledRevokes(Fixture f) {
        var selector = new Revocation(null, INSTALLED);
        var installed = f.coordinator.list(null).get(0);
        check(installed.origin().equals(INSTALLED) && installed.level() == Level.TRANSACTION
                        && installed.duration() == Duration.INSTALLED && installed.status() == SiteStatus.ACTIVE
                        && installed.since() == null && installed.grantId() == null,
                "settings preserves the installed transaction level without inventing grant metadata");
        f.gateway.onRevoke = ignored -> check(f.coordinator.list(null).get(0).status() == SiteStatus.REVOKING,
                "installed revoke stays pending while the gateway confirms it");
        for (var source : List.of(Source.WEB, Source.PHONE)) {
            var reply = f.coordinator.revoke(selector, source, null);
            check(f.coordinator.installedSiteBlocked(INSTALLED) && !reply.isDone(), "installed site blocks at receipt");
            check(f.coordinator.list(null).get(0).status() == SiteStatus.REVOKING, "pending installed revoke is listed");
            f.worker.drain();
            check(reply.join().revoked() && f.gateway.blocked.contains(INSTALLED), "persist installed site block");
            check(f.coordinator.list(null).stream().noneMatch(entry -> entry.origin().equals(INSTALLED)),
                    "a confirmed installed revoke must not reappear as active in phone Settings");
        }
        check(f.audit.size() == 2 && f.audit.get(0).source() == Source.WEB && f.audit.get(1).source() == Source.PHONE
                        && f.audit.stream().allMatch(row -> row.level() == Level.TRANSACTION
                                && row.duration() == Duration.INSTALLED),
                "audit preserves the installed group, duration and authenticated caller");
    }

    private static void expiresSessionGrants(Fixture f) {
        grant(f, "session", ORIGIN, READ_FOR_SESSION);
        var permanent = "https://everyday.fixture.invalid";
        var approved = grant(f, "permanent", permanent, EVERYDAY_PERMANENT);
        check(approved.granted() && "permanent".equals(f.gateway.lastRequestId) && SESSION.equals(f.gateway.lastSessionId)
                        && f.gateway.lastMirror.statement().sessionId() == null,
                "mirror carries the originating request and Drive session even for an until-revoked statement");
        f.coordinator.endSession(f.session);
        var after = f.coordinator.snapshot(f.session);
        check(after.grants().size() == 1 && after.grants().get(0).statement().origin().equals(permanent),
                "the session grant ends while the permanent proof survives");
        var restarted = f.openStore().snapshot(SESSION, REVISION, NOW.getEpochSecond());
        check(restarted.grants().equals(after.grants()), "reopening the store cannot revive session access");
    }

    private static void queuedPhoneRevokeDoesNotCreateAnotherOperation(Fixture f) {
        var reply = f.coordinator.revokeFromCommand(new Revocation(null, INSTALLED), Source.PHONE, null);
        check(f.coordinator.installedSiteBlocked(INSTALLED), "a verified phone command fences the next step at receipt");
        f.worker.drain();
        check(reply.join().revoked() && f.gateway.revokes.isEmpty()
                        && f.audit.get(0).source() == Source.PHONE && f.coordinator.list(null).isEmpty(),
                "the same phone operation tightens locally and retains provenance without another remote mutation");
    }

    private static void revokesFromIdleSettings(Fixture f) {
        var permanent = grant(f, "idle-permanent", ORIGIN, EVERYDAY_PERMANENT);
        f.coordinator.endSession(f.session);
        var settings = SiteAccessCoordinator.forSettings(OWNER, PHONE, f.policy, f.openStore(), f.gateway,
                f.audit::add, Clock.fixed(NOW, ZoneOffset.UTC), f.worker);
        check(settings.list(null).stream().anyMatch(entry -> permanent.grantId().equals(entry.grantId())),
                "idle Settings reads the durable grant without creating an approval window");
        var revoke = settings.revoke(new Revocation(permanent.grantId(), null), Source.PHONE, null);
        check(f.coordinator.snapshot(f.session).revokedGrantIds().contains(permanent.grantId()),
                "the idle receiver and the Drive engine share the next-evaluation fence");
        f.worker.drain();
        check(revoke.join().revoked() && settings.list(null).stream().noneMatch(entry -> ORIGIN.equals(entry.origin())),
                "idle Settings durably revokes the grant after restart");
    }

    private static void doesNotGrantAfterMirrorFailure(Fixture f) {
        f.gateway.failMirror = true;
        var result = grant(f, "mirror-failure", ORIGIN, READ_FOR_SESSION);
        var saved = f.coordinator.snapshot(f.session);
        check(result.refusal() == Refusal.INVALID && saved.grants().isEmpty()
                && saved.revokedGrantIds().contains(f.lastSigned.grantId())
                && f.gateway.revokes.size() == 1, "a failed mirror removes the unreported local grant");
    }

    private static void activatesBeforePublishingFinalResult(Fixture f) {
        f.gateway.onMirror = proof -> {
            check(f.audit.stream().anyMatch(row -> row.event() == Event.GRANT), "audit is saved before the result leaves");
            check(f.coordinator.snapshot(f.session).grants().equals(List.of(proof)),
                    "the phone can honor the exact grant before Core stores its immutable granted result");
            check(f.openStore().snapshot(null, REVISION, NOW.getEpochSecond()).grants().equals(List.of(proof)),
                    "process death after Core acceptance cannot lose permanent access");
        };
        var result = grant(f, "pending-permanent", ORIGIN, EVERYDAY_PERMANENT);
        check(result.granted() && f.gateway.mirrors == 1
                        && f.coordinator.snapshot(f.session).grants().equals(List.of(f.gateway.lastMirror))
                        && f.openStore().snapshot(null, REVISION, NOW.getEpochSecond()).grants()
                                .equals(List.of(f.gateway.lastMirror)),
                "an acknowledged mirror reports exactly the already committed grant");
    }

    private static void doesNotMirrorAfterStorageFailure(Fixture f) {
        f.ring.failNextCommit = true;
        var result = grant(f, "stage-failed", ORIGIN, EVERYDAY_PERMANENT);
        var reopened = f.openStore().snapshot(null, REVISION, NOW.getEpochSecond());
        check(result.refusal() == Refusal.INVALID && f.gateway.mirrors == 0 && f.gateway.revokes.isEmpty()
                        && reopened.grants().isEmpty() && f.audit.stream().noneMatch(row -> row.event() == Event.GRANT),
                "an uncommitted local stage cannot yield an audit grant or a remote result");
    }

    private static void doesNotGrantAfterActivationFailure(Fixture f) {
        f.failActivation = true;
        var result = grant(f, "activation-failed", ORIGIN, EVERYDAY_PERMANENT);
        var reopened = f.openStore().snapshot(null, REVISION, NOW.getEpochSecond());
        check(result.refusal() == Refusal.INVALID && f.gateway.mirrors == 0
                        && reopened.grants().isEmpty() && reopened.revokedGrantIds().contains(f.lastSigned.grantId())
                        && f.gateway.revokes.isEmpty(),
                "a failed activation never publishes granted to Core");
    }

    private static void finalReceiptNeedsNoFurtherStorageWrite(Fixture f) {
        f.gateway.onMirror = proof -> {
            f.ring.failNextCommit = true;
            f.present.set(false); // The transport retires its claim after accepting the final result.
        };
        var result = grant(f, "final-receipt", ORIGIN, EVERYDAY_PERMANENT);
        check(result.granted() && f.ring.failNextCommit
                        && f.openStore().snapshot(null, REVISION, NOW.getEpochSecond()).grants().equals(List.of(f.gateway.lastMirror)),
                "an accepted final result needs no later storage write or still-pending command claim");
    }

    private static void doesNotGrantAfterAuditFailure(Fixture f) {
        f.failGrantAudit = true;
        var result = grant(f, "audit-failure", ORIGIN, READ_FOR_SESSION);
        var snapshot = f.coordinator.snapshot(f.session);
        check(result.refusal() == Refusal.INVALID && f.gateway.mirrors == 0 && f.gateway.revokes.isEmpty()
                        && snapshot.grants().isEmpty() && snapshot.revokedGrantIds().contains(f.lastSigned.grantId()),
                "a grant whose durable audit failed is tombstoned before any mirror or response");
    }

    private static void doesNotSendAnInvalidProof(Fixture f) {
        f.invalidProof = true;
        var result = grant(f, "invalid-proof", ORIGIN, READ_FOR_SESSION);
        check(result.refusal() == Refusal.INVALID && f.gateway.mirrors == 0
                && f.coordinator.snapshot(f.session).grants().isEmpty(), "invalid proofs do not reach the gateway");
    }

    private static void doesNotGrantAfterRevokeDuringMirror(Fixture f) {
        f.gateway.onMirror = proof -> {
            var revoke = f.coordinator.revoke(new Revocation(proof.statement().grantId(), null), Source.WEB, f.session);
            f.worker.drain();
            check(revoke.join().revoked(), "the revoke commits before the pending grant's mirror returns");
        };
        var result = grant(f, "in-flight", ORIGIN, READ_FOR_SESSION);
        check(result.granted() && f.coordinator.snapshot(f.session).grants().isEmpty()
                && f.coordinator.snapshot(f.session).revokedGrantIds().contains(f.gateway.lastMirror.statement().grantId()),
                "a concurrent revoke blocks the next step even when the historical grant result was accepted");
    }

    private static void doesNotGrantAfterOwnerLeaves(Fixture f) {
        var result = f.coordinator.request(new Request("leaving", ORIGIN, Level.READ_ONLY, REASON, Source.CHAT), f.session);
        f.ui.approve(READ_FOR_SESSION);
        f.present.set(false);
        f.coordinator.cancelPending();
        f.worker.drain();
        check(result.join().refusal() == Refusal.DECLINED && f.gateway.mirrors == 0, "owner leaving retires late signatures");
        var unavailable = new Session(SESSION, f.session.expires(), () -> { throw new IllegalStateException(); });
        var refusal = f.coordinator.request(new Request("unavailable", ORIGIN, Level.READ_ONLY, REASON, Source.CHAT), unavailable);
        check(refusal.join().refusal() == Refusal.INVALID && f.ui.shows == 1, "a failed owner check is a refusal");
    }

    private static Result grant(Fixture f, String id, String origin, Selection selection) {
        var reply = f.coordinator.request(new Request(id, origin, selection.level(), REASON, Source.CHAT), f.session);
        f.ui.approve(selection);
        f.worker.drain();
        return reply.join();
    }

    private static final class Fixture {
        final AtomicBoolean present = new AtomicBoolean(true);
        final Session session = new Session(SESSION, NOW.plusSeconds(900), present::get);
        final Sheet ui = new Sheet();
        final Worker worker = new Worker();
        final Relay gateway = new Relay();
        final List<AuditRow> audit = new ArrayList<>();
        final SiteGrantStore.Enrollment enrollment;
        final Policy policy;
        final SiteAccessCoordinator coordinator;
        final Path directory;
        final KeyRing ring = new KeyRing();
        int signatures;
        SiteGrant lastSigned;
        boolean failGrantAudit;
        boolean failActivation;
        boolean invalidProof;

        Fixture(Path directory) throws GeneralSecurityException {
            this.directory = directory;
            var generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair rules = generator.generateKeyPair();
            KeyPair approval = generator.generateKeyPair();
            enrollment = new SiteGrantStore.Enrollment(OWNER, PHONE, "a20-rules", rules.getPublic().getEncoded(),
                    APPROVAL, approval.getPublic().getEncoded());
            policy = new Policy() {
                public String defaultsRevision() { return REVISION; }
                public List<InstalledSite> installedSites() { return List.of(new InstalledSite(INSTALLED, Level.TRANSACTION)); }
                public boolean requestable(String origin) { return !NEVER.equals(origin); }
            };
            coordinator = new SiteAccessCoordinator(OWNER, PHONE, policy, openStore(), statement -> {
                signatures++;
                lastSigned = statement;
                if (invalidProof) return CompletableFuture.completedFuture(new SignedSiteGrant(statement, "AAAAAAAAAAAA", "AAAAAAAAAAAA"));
                return CompletableFuture.completedFuture(new SignedSiteGrant(statement,
                        signature(rules.getPrivate(), statement.signingBytes()),
                        signature(approval.getPrivate(), statement.approvalSigningBytes(APPROVAL))));
            }, ui, gateway, row -> {
                if (failGrantAudit && row.event() == Event.GRANT) throw new IllegalStateException("audit write failed");
                if (failActivation && row.event() == Event.GRANT) ring.failNextCommit = true;
                audit.add(row);
            }, Clock.fixed(NOW, ZoneOffset.UTC), Runnable::run, worker);
        }

        SiteGrantStore openStore() { return new SiteGrantStore(enrollment, new SealedSiteGrantFile(directory, OWNER, PHONE, () -> ring)); }
    }

    private static final class Sheet implements Approval {
        int shows;
        String origin;
        String reason;
        Function<Selection, CompletableFuture<SignedSiteGrant>> sign;
        CompletableFuture<ApprovalResult> reply;

        public CompletableFuture<ApprovalResult> show(String origin, String reason, BooleanSupplier current,
                Function<Selection, CompletableFuture<SignedSiteGrant>> sign) {
            check(current.getAsBoolean(), "approval opens only while the owner is present");
            shows++;
            this.origin = origin;
            this.reason = reason;
            this.sign = sign;
            reply = new CompletableFuture<>();
            return reply;
        }

        void approve(Selection selection) {
            sign.apply(selection).thenAccept(proof -> reply.complete(new ApprovalResult(selection, proof, null)));
        }

        void refuse(Refusal refusal) { reply.complete(new ApprovalResult(READ_FOR_SESSION, null, refusal)); }

        public void dismiss() { if (reply != null) refuse(Refusal.DECLINED); }
    }

    private static final class Relay implements Gateway {
        int mirrors;
        boolean failMirror;
        String lastRequestId;
        String lastSessionId;
        SignedSiteGrant lastMirror;
        Consumer<SignedSiteGrant> onMirror = ignored -> {};
        Consumer<Revocation> onRevoke = ignored -> {};
        final List<Revocation> revokes = new ArrayList<>();
        final HashSet<String> blocked = new HashSet<>();

        public void mirrorGrant(String requestId, String sessionId, SignedSiteGrant proof, BooleanSupplier current)
                throws IOException {
            check(current.getAsBoolean(), "mirror checks the live approval");
            mirrors++;
            lastRequestId = requestId;
            lastSessionId = sessionId;
            lastMirror = proof;
            onMirror.accept(proof);
            if (failMirror) throw new IOException("fixture unavailable");
        }

        public void mirrorRevocation(Revocation selector, Source source) {
            revokes.add(selector);
            onRevoke.accept(selector);
        }
        public void blockInstalledSite(String origin) { blocked.add(origin); }
        public boolean installedSiteBlocked(String origin) { return blocked.contains(origin); }
    }

    private static final class Worker implements Executor {
        final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        public void execute(Runnable action) { tasks.addLast(action); }
        void drain() { while (!tasks.isEmpty()) tasks.removeFirst().run(); }
    }

    private static final class KeyRing implements SealedSiteGrantFile.KeyRing {
        private final HashMap<String, SecretKey> keys = new HashMap<>();
        boolean failNextCommit;
        public Iterable<String> aliases() { return new ArrayList<>(keys.keySet()); }
        public SecretKey get(String alias) { return keys.get(alias); }
        public SecretKey create(String alias) throws GeneralSecurityException {
            if (alias.contains(".commit.") && failNextCommit) {
                failNextCommit = false;
                throw new GeneralSecurityException("fixture store commit failed");
            }
            var generator = KeyGenerator.getInstance("AES");
            generator.init(256);
            var key = generator.generateKey();
            keys.put(alias, key);
            return key;
        }
        public void delete(String alias) { keys.remove(alias); }
    }

    private static String signature(PrivateKey key, byte[] bytes) {
        try {
            var signer = Signature.getInstance("SHA256withECDSA");
            signer.initSign(key);
            signer.update(bytes);
            return Base64.getEncoder().encodeToString(signer.sign());
        } catch (GeneralSecurityException unavailable) {
            throw new AssertionError(unavailable);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
