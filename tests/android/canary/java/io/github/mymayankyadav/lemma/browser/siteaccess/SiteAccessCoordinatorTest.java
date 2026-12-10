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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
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
            revokesInstalledOriginAcrossDifferentPhoneDefaults(temp.resolve("two-phone-revoke"));
            retriesOriginRevokeAfterWriteFailure(new Fixture(temp.resolve("origin-revoke-retry")));
            recoversOriginRevokeAuditAfterRestart(new Fixture(temp.resolve("origin-revoke-audit")));
            recoversRevokeAuditAfterJournalCommit(new Fixture(temp.resolve("revoke-audit-committed")));
            queuedPhoneRevokeDoesNotCreateAnotherOperation(new Fixture(temp.resolve("phone-command")));
            revokesFromIdleSettings(new Fixture(temp.resolve("idle")));
            expiresSessionGrants(new Fixture(temp.resolve("end")));
            activatesBeforePublishingFinalResult(new Fixture(temp.resolve("pending")));
            recoversExactResultAfterMirrorFailure(new Fixture(temp.resolve("mirror")));
            recoversCrashBeforeFirstUpload(new Fixture(temp.resolve("crash")));
            recoversGrantAfterJournalCommit(new Fixture(temp.resolve("grant-audit-committed")));
            reconcilesExpiredCommandAndEndedSession(new Fixture(temp.resolve("expired")));
            doesNotReplayRevokedDelivery(new Fixture(temp.resolve("revoked-delivery")));
            localStepUsesSignedInventory(new Fixture(temp.resolve("local-step")));
            localInventoryRetriesAfterQueueFailure(new Fixture(temp.resolve("local-inventory")));
            localInventoryRetryHonorsRevocation(new Fixture(temp.resolve("local-retry-revoked")));
            repeatedStepRecoversSealedApproval(new Fixture(temp.resolve("local-journal")));
            doesNotMirrorAfterStorageFailure(new Fixture(temp.resolve("stage-failed")));
            doesNotGrantAfterActivationFailure(new Fixture(temp.resolve("activate-failed")));
            finalReceiptNeedsNoFurtherStorageWrite(new Fixture(temp.resolve("acknowledged")));
            doesNotSendAnInvalidProof(new Fixture(temp.resolve("invalid-proof")));
            doesNotGrantAfterAuditFailure(new Fixture(temp.resolve("audit-permanent")), EVERYDAY_PERMANENT);
            doesNotGrantAfterAuditFailure(new Fixture(temp.resolve("audit-session")), READ_FOR_SESSION);
            doesNotRecoverUnauditedEndedSession(new Fixture(temp.resolve("audit-session-ended")));
            doesNotListRevokingUnauditedGrant(new Fixture(temp.resolve("audit-revoking")));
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

    private static void revokesInstalledOriginAcrossDifferentPhoneDefaults(Path directory) throws GeneralSecurityException {
        var installedPhone = new Fixture(directory.resolve("installed"));
        String otherRevision = "d".repeat(64);
        var grantPhone = new Fixture(directory.resolve("granted"), PHONE + "-other", otherRevision,
                List.of(new InstalledSite(ORIGIN, Level.READ_ONLY)));
        var earlierSession = new Session("earlier-drive", grantPhone.session.expires(), grantPhone.present::get);
        var earlierGrant = grantPhone.coordinator.request(new Request("earlier-grant", INSTALLED, Level.EVERYDAY,
                REASON, Source.CHAT), earlierSession);
        grantPhone.ui.approve(new Selection(Level.EVERYDAY, Duration.SESSION));
        grantPhone.worker.drain();
        var earlierProof = grantPhone.gateway.lastMirror;
        check(earlierGrant.join().granted(), "the second phone can grant the origin during an earlier session");
        grantPhone.coordinator.endSession(earlierSession);
        var currentGrant = grant(grantPhone, "current-grant", INSTALLED, READ_FOR_SESSION);
        var currentProof = grantPhone.gateway.lastMirror;
        String otherOrigin = INSTALLED + ":8443";
        var otherGrant = grant(grantPhone, "other-port", otherOrigin, EVERYDAY_PERMANENT);
        check(installedPhone.coordinator.list(null).get(0).source() == SiteSource.INSTALLED
                        && grantPhone.coordinator.list(grantPhone.session).stream().anyMatch(entry ->
                                currentGrant.grantId().equals(entry.grantId()) && entry.status() == SiteStatus.ACTIVE),
                "the same exact origin is installed on one phone and has live session access on another");

        var selector = new Revocation(null, INSTALLED);
        var settings = grantPhone.settings();
        check(!settings.revoke(selector, Source.PHONE, null).join().revoked()
                        && !settings.revokeFromCommand(new Revocation(null, INSTALLED + "/"), Source.IPAD, null).join().revoked()
                        && !settings.revokeFromCommand(selector, Source.CHAT, null).join().revoked(),
                "the broader selector requires an authenticated command with a canonical origin");
        var installedReply = installedPhone.coordinator.revokeFromCommand(selector, Source.IPAD, installedPhone.session);
        var grantReply = settings.revokeFromCommand(selector, Source.IPAD, null);
        var nextStep = grantPhone.coordinator.snapshot(grantPhone.session);
        check(!installedReply.isDone() && installedPhone.coordinator.installedSiteBlocked(INSTALLED)
                        && !grantReply.isDone() && nextStep.revokedGrantIds().contains(currentGrant.grantId())
                        && !nextStep.revokedGrantIds().contains(otherGrant.grantId()),
                "both phones fence the next evaluation at receipt, including the active Drive grant from idle Settings");
        check(grantPhone.coordinator.list(grantPhone.session).stream().anyMatch(entry ->
                        currentGrant.grantId().equals(entry.grantId()) && entry.status() == SiteStatus.REVOKING),
                "the affected grant stays visible as revoking until its local write completes");
        installedPhone.worker.drain();
        grantPhone.worker.drain();

        var reopened = grantPhone.openStore();
        var durable = reopened.snapshot(null, otherRevision, NOW.getEpochSecond());
        check(installedReply.join().equals(new RevokeResult(true, selector))
                        && grantReply.join().equals(new RevokeResult(true, selector))
                        && installedPhone.gateway.blocked.contains(INSTALLED) && grantPhone.gateway.blocked.isEmpty()
                        && installedPhone.gateway.revokes.isEmpty() && grantPhone.gateway.revokes.isEmpty(),
                "both devices acknowledge the same selector after applying their local tightening");
        check(durable.revokedGrantIds().equals(java.util.Set.of(earlierGrant.join().grantId(), currentGrant.grantId()))
                        && durable.grants().stream().allMatch(proof -> proof.statement().origin().equals(otherOrigin))
                        && durable.grants().size() == 1
                        && grantPhone.coordinator.snapshot(grantPhone.session).grants().equals(durable.grants()),
                "only grants for the exact origin are deleted and tombstoned, including the ended session proof");
        check(!reopened.put(currentProof, grantPhone.session.id(), otherRevision, NOW.getEpochSecond())
                        && !reopened.put(earlierProof, earlierSession.id(), otherRevision, NOW.getEpochSecond()),
                "the saved tombstones reject re-supplied proofs after reopening storage");
        var rows = grantPhone.audit.stream().filter(row -> row.event() == Event.REVOCATION).toList();
        check(rows.size() == 2 && rows.stream().allMatch(row -> row.origin().equals(INSTALLED)
                        && row.duration() == Duration.SESSION && row.source() == Source.IPAD)
                        && rows.stream().map(AuditRow::level).collect(java.util.stream.Collectors.toSet())
                                .equals(java.util.Set.of(Level.EVERYDAY, Level.READ_ONLY)),
                "audit preserves the exact origin, grant metadata, and authenticated iPad source");

        var retry = settings.revokeFromCommand(selector, Source.IPAD, null);
        var absent = settings.revokeFromCommand(new Revocation(null, "https://absent.fixture.invalid"), Source.WEB, null);
        grantPhone.worker.drain();
        check(retry.join().revoked() && absent.join().revoked() && grantPhone.gateway.blocked.isEmpty()
                        && grantPhone.openStore().snapshot(null, otherRevision, NOW.getEpochSecond()).equals(durable),
                "a repeat delivery and an origin with no local state both acknowledge without changing other access");
    }

    private static void retriesOriginRevokeAfterWriteFailure(Fixture f) {
        var saved = grant(f, "failed-origin-write", ORIGIN, EVERYDAY_PERMANENT);
        var selector = new Revocation(null, ORIGIN);
        f.ring.failNextCommit = true;
        var reply = f.settings().revokeFromCommand(selector, Source.WEB, null);
        f.worker.drain();
        var afterFailure = f.openStore().snapshot(null, REVISION, NOW.getEpochSecond());
        check(reply.isCompletedExceptionally() && afterFailure.grants().size() == 1
                        && !afterFailure.revokedGrantIds().contains(saved.grantId())
                        && f.coordinator.snapshot(f.session).revokedGrantIds().contains(saved.grantId()),
                "a failed sealed-store write withholds acknowledgment and keeps the next step fenced");
        var retry = f.settings().revokeFromCommand(selector, Source.WEB, null);
        f.worker.drain();
        var recovered = f.openStore().snapshot(null, REVISION, NOW.getEpochSecond());
        check(retry.join().revoked() && recovered.grants().isEmpty() && recovered.revokedGrantIds().contains(saved.grantId()),
                "retry acknowledges after committing the tombstone");
    }

    private static void recoversOriginRevokeAuditAfterRestart(Fixture f) {
        var approved = grant(f, "audit-origin-grant", ORIGIN, EVERYDAY_PERMANENT);
        var selector = new Revocation(null, ORIGIN);
        f.failRevocationAudit = true;
        var first = f.settings().revokeFromCommand(selector, Source.IPAD, null);
        f.worker.drain();
        check(first.isCompletedExceptionally()
                        && f.openStore().snapshot(null, REVISION, NOW.getEpochSecond()).revokedGrantIds()
                                .contains(approved.grantId()),
                "a failed journal write must withhold acknowledgment after the local tombstone commits");
        f.failRevocationAudit = false;
        var restarted = SiteAccessCoordinator.forSettings(OWNER, f.enrollment.phoneId(), f.policy, f.openStore(),
                f.gateway, f.journal, Clock.fixed(NOW.plusSeconds(60), ZoneOffset.UTC), f.worker);
        var retry = restarted.revokeFromCommand(selector, Source.IPAD, null);
        f.worker.drain();
        var rows = f.audit.stream().filter(row -> row.event() == Event.REVOCATION).toList();
        check(retry.join().revoked() && rows.size() == 1 && rows.get(0).origin().equals(ORIGIN)
                        && rows.get(0).level() == Level.EVERYDAY && rows.get(0).duration() == Duration.UNTIL_REVOKED
                        && rows.get(0).time().equals(NOW) && rows.get(0).source() == Source.IPAD,
                "restart and retry recover the original revoke audit level, duration, time and provenance");
    }

    private static void recoversRevokeAuditAfterJournalCommit(Fixture f) {
        var approved = grant(f, "audit-commit-grant", ORIGIN, EVERYDAY_PERMANENT);
        var selector = new Revocation(null, ORIGIN);
        String operation = "revoke-audit-operation";
        f.failAfterRevocationAudit = true;
        var first = f.settings().revokeFromCommand(operation, selector, Source.WEB, null);
        f.worker.drain();
        check(first.isCompletedExceptionally() && f.openStore().pendingRevocationAudits().size() == 1,
                "a crash after the journal commit retains the sealed recovery intent");
        f.failAfterRevocationAudit = false;
        var restarted = f.settings();
        var recovered = restarted.synchronize(null);
        f.worker.drain();
        recovered.join();
        var replay = restarted.revokeFromCommand(operation, selector, Source.WEB, null);
        f.worker.drain();
        var rows = f.audit.stream().filter(row -> row.event() == Event.REVOCATION).toList();
        check(replay.join().revoked() && rows.size() == 1 && rows.get(0).level() == Level.EVERYDAY
                        && rows.get(0).duration() == Duration.UNTIL_REVOKED
                        && f.openStore().pendingRevocationAudits().isEmpty()
                        && f.openStore().snapshot(null, REVISION, NOW.getEpochSecond()).revokedGrantIds()
                                .contains(approved.grantId()),
                "idle recovery and repeated operation neither duplicate the audit nor lose its metadata");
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

    private static void recoversExactResultAfterMirrorFailure(Fixture f) {
        f.gateway.failMirror = true;
        var reply = approve(f, "mirror-failure", ORIGIN, EVERYDAY_PERMANENT);
        f.worker.drain();
        check(reply.isCompletedExceptionally(), "transport uncertainty is not a terminal refusal of the committed grant");
        var delivery = f.openStore().pendingDeliveries().get(0);
        check(f.openStore().snapshot(null, REVISION, NOW.getEpochSecond()).grants().equals(List.of(delivery.proof())),
                "activation and exact-result delivery survive together");
        f.gateway.failMirror = false;
        var recovered = f.settings().synchronize(null);
        f.worker.drain();
        recovered.join();
        check(f.gateway.lastDelivery.equals(delivery) && f.openStore().pendingDeliveries().isEmpty()
                        && f.gateway.mirrors == 2 && f.signatures == 1,
                "a lost acknowledgment retries the identical JSON and DER without another approval");
    }

    private static final class ProcessExit extends Error {}

    private static void recoversCrashBeforeFirstUpload(Fixture f) {
        f.crashBeforeAudit = true;
        approve(f, "crash", ORIGIN, EVERYDAY_PERMANENT);
        try { f.worker.drain(); throw new AssertionError("fixture failed to exit"); }
        catch (ProcessExit expected) { /* Process state is discarded below. */ }
        var delivery = f.openStore().pendingDeliveries().get(0);
        check(f.gateway.mirrors == 0 && f.audit.stream().noneMatch(row -> row.event() == Event.GRANT),
                "the crash occurs after the sealed intent commits but before the journal or first upload");
        requireHiddenGrant(f, "after crashing before the journal commit");
        f.crashBeforeAudit = false;
        var recovered = f.settings().synchronize(null);
        f.worker.drain();
        recovered.join();
        check(f.gateway.lastDelivery.equals(delivery) && f.openStore().pendingDeliveries().isEmpty()
                        && f.audit.stream().filter(row -> row.event() == Event.GRANT).count() == 1,
                "a new coordinator journals and delivers the exact proof and result from the sealed intent");
    }

    private static void recoversGrantAfterJournalCommit(Fixture f) {
        f.failAfterGrantAudit = true;
        var reply = approve(f, "grant-audit-lost-reply", ORIGIN, EVERYDAY_PERMANENT);
        f.worker.drain();
        var delivery = f.openStore().pendingDeliveries().get(0);
        check(reply.isCompletedExceptionally() && f.gateway.mirrors == 0
                        && f.openStore().snapshot(null, REVISION, NOW.getEpochSecond()).grants().equals(List.of(delivery.proof())),
                "the durable row activates the sealed proof even if the write confirmation was lost");
        var recovered = f.settings().synchronize(null);
        f.worker.drain(); recovered.join();
        check(f.audit.stream().filter(row -> row.event() == Event.GRANT).count() == 1
                        && delivery.equals(f.gateway.lastDelivery) && f.gateway.mirrors == 1 && f.signatures == 1,
                "restart recognizes the existing row and delivers the same envelope without another signature or audit row");
    }

    private static void reconcilesExpiredCommandAndEndedSession(Fixture f) {
        f.gateway.failMirror = true;
        approve(f, "expired-command", ORIGIN, EVERYDAY_PERMANENT);
        f.worker.drain();
        f.gateway.failMirror = false;
        f.gateway.expiredCommand = true;
        var recovered = f.settings().synchronize(null);
        f.worker.drain(); recovered.join();
        check(f.gateway.inventory.grants().size() == 1 && f.openStore().pendingDeliveries().isEmpty(),
                "a fresh full signed inventory reconciles the permanent grant after the original command expires");
        f.gateway.expiredCommand = false;
        f.gateway.failMirror = true;
        approve(f, "ended-session", "https://session.fixture.invalid", READ_FOR_SESSION);
        f.worker.drain();
        int attempted = f.gateway.mirrors;
        f.coordinator.endSession(f.session);
        f.gateway.failMirror = false;
        var ended = f.settings().synchronize(null);
        f.worker.drain(); ended.join();
        check(f.gateway.mirrors == attempted && f.gateway.inventory.grants().size() == 1
                        && f.gateway.inventory.grants().get(0).statement().sessionId() == null,
                "restore omits the ended session and sends the complete current permanent inventory");
    }

    private static void doesNotReplayRevokedDelivery(Fixture f) {
        f.gateway.failMirror = true;
        approve(f, "revoke-before-retry", ORIGIN, EVERYDAY_PERMANENT);
        f.worker.drain();
        String id = f.lastSigned.grantId();
        var revoke = f.settings().revokeFromCommand(new Revocation(id, null), Source.WEB, null);
        f.worker.drain(); revoke.join();
        int attempted = f.gateway.mirrors;
        f.gateway.failMirror = false;
        var recovered = f.settings().synchronize(null);
        f.worker.drain(); recovered.join();
        check(f.gateway.mirrors == attempted && f.gateway.inventory.grants().isEmpty()
                        && f.openStore().pendingDeliveries().isEmpty(),
                "recovery never uploads the stale positive envelope after local revoke");
    }

    private static void localStepUsesSignedInventory(Fixture f) {
        f.gateway.localStep = true;
        var result = f.coordinator.request(new Request("local-step", ORIGIN, Level.READ_ONLY, REASON, Source.STEP), f.session);
        f.ui.approve(READ_FOR_SESSION);
        f.worker.drain();
        check(result.join().granted() && f.gateway.mirrors == 0 && f.gateway.inventory.grants().size() == 1
                        && f.openStore().pendingDeliveries().isEmpty(),
                "a local step syncs the full signed inventory without inventing an MCP command or result");
    }

    private static void repeatedStepRecoversSealedApproval(Fixture f) {
        f.gateway.localStep = true;
        f.failGrantAudit = true;
        var first = f.coordinator.request(new Request("step-1", ORIGIN, Level.READ_ONLY, REASON, Source.STEP), f.session);
        f.ui.approve(READ_FOR_SESSION);
        f.worker.drain();
        check(first.isCompletedExceptionally(), "the failed journal write keeps the approval unresolved");
        requireHiddenGrant(f, "until the repeated step recovers the original journal row");
        var sealed = f.openStore().pendingDeliveries().get(0);

        var retry = f.coordinator.request(new Request("step-2", ORIGIN, Level.READ_ONLY, REASON, Source.STEP), f.session);
        f.worker.drain();
        check(f.ui.shows == 1 && retry.isCompletedExceptionally(), "a repeated local step must not open a second sheet");
        requireHiddenGrant(f, "while the journal is still unavailable");

        f.failGrantAudit = false;
        var recovered = f.coordinator.request(new Request("step-3", ORIGIN, Level.READ_ONLY, REASON, Source.STEP), f.session);
        f.worker.drain();
        check(recovered.join().grantId().equals(sealed.proof().statement().grantId()) && f.signatures == 1 && f.ui.shows == 1
                        && f.gateway.inventory.grants().equals(List.of(sealed.proof())) && f.openStore().pendingDeliveries().isEmpty()
                        && f.audit.stream().filter(row -> row.event() == Event.GRANT).count() == 1,
                "the next local step recovers, journals and delivers the original approval without another signature");
    }

    private static void localInventoryRetriesAfterQueueFailure(Fixture f) {
        f.gateway.localStep = true;
        f.gateway.inventoryFailures = 1;
        var first = f.coordinator.request(new Request("step-1", ORIGIN, Level.READ_ONLY, REASON, Source.STEP), f.session);
        f.ui.approve(READ_FOR_SESSION);
        f.worker.tasks.removeFirst().run();
        var sealed = f.openStore().pendingDeliveries().get(0);
        check(f.gateway.inventory == null && f.coordinator.snapshot(f.session).grants().equals(List.of(sealed.proof())),
                "a failed inventory queue leaves the journaled grant available locally and pending delivery");
        check(!f.worker.tasks.isEmpty(), "the coordinator must queue inventory recovery without waiting for another step or sync");
        f.worker.tasks.removeFirst().run();
        check(first.isCompletedExceptionally() && f.worker.tasks.isEmpty() && f.gateway.inventoryAttempts == 2 && f.gateway.inventory.grants().equals(List.of(sealed.proof()))
                        && f.openStore().pendingDeliveries().isEmpty() && f.ui.shows == 1 && f.signatures == 1
                        && f.audit.stream().filter(row -> row.event() == Event.GRANT).count() == 1,
                "automatic recovery publishes the original grant once and clears the acknowledged delivery");
    }

    private static void localInventoryRetryHonorsRevocation(Fixture f) {
        f.gateway.localStep = true;
        f.gateway.inventoryFailures = 1;
        f.coordinator.request(new Request("step-1", ORIGIN, Level.READ_ONLY, REASON, Source.STEP), f.session);
        f.ui.approve(READ_FOR_SESSION);
        f.worker.tasks.removeFirst().run();
        var revoke = f.coordinator.revokeFromCommand(new Revocation(f.lastSigned.grantId(), null), Source.WEB, f.session);
        f.worker.drain();
        check(revoke.join().revoked() && f.gateway.inventoryAttempts == 2 && f.gateway.inventory.grants().isEmpty()
                        && f.openStore().pendingDeliveries().isEmpty(),
                "the queued retry rebuilds the inventory after a revocation fence instead of replaying the old snapshot");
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
                        && f.gateway.revokes.isEmpty() && f.audit.stream().noneMatch(row -> row.event() == Event.GRANT)
                        && f.openStore().pendingDeliveries().isEmpty(),
                "failed activation publishes neither a granted result nor a definitive grant audit");
    }

    private static void finalReceiptNeedsNoFurtherStorageWrite(Fixture f) {
        f.gateway.onMirror = proof -> {
            f.ring.failNextCommit = true;
            f.present.set(false); // The transport retires its claim after accepting the final result.
        };
        var result = grant(f, "final-receipt", ORIGIN, EVERYDAY_PERMANENT);
        check(result.granted() && !f.openStore().pendingDeliveries().isEmpty()
                        && f.openStore().snapshot(null, REVISION, NOW.getEpochSecond()).grants().equals(List.of(f.gateway.lastMirror)),
                "an accepted final result needs no later storage write or still-pending command claim");
    }

    private static void doesNotGrantAfterAuditFailure(Fixture f, Selection selection) throws Exception {
        f.failGrantAudit = true;
        var auditStarted = new CompletableFuture<Void>();
        var releaseAudit = new CompletableFuture<Void>();
        f.onGrantAudit = () -> {
            auditStarted.complete(null);
            releaseAudit.join();
        };
        var result = approve(f, "audit-failure", ORIGIN, selection);
        var commit = CompletableFuture.runAsync(f.worker::drain);
        try {
            auditStarted.get(5, TimeUnit.SECONDS);
            // The signed list receiver obtains its grants from the same live or idle snapshot.
            CompletableFuture.runAsync(() -> requireHiddenGrant(f, "while the journal write is pending"))
                    .get(5, TimeUnit.SECONDS);
        } finally {
            releaseAudit.complete(null);
            commit.get(5, TimeUnit.SECONDS);
        }
        requireHiddenGrant(f, "after the journal write fails");
        var deliveries = f.openStore().pendingDeliveries();
        check(result.isCompletedExceptionally() && f.gateway.mirrors == 0
                        && deliveries.size() == 1 && f.audit.stream().noneMatch(row -> row.event() == Event.GRANT),
                "a journal failure leaves only the sealed intent and the exact, unpublished result");
        f.failGrantAudit = false;
        boolean sessionOnly = selection.duration() == Duration.SESSION;
        var retry = sessionOnly ? f.coordinator.synchronize(f.session) : f.settings().synchronize(null);
        f.worker.drain(); retry.join();
        var delivery = deliveries.get(0);
        check(f.audit.stream().filter(row -> row.event() == Event.GRANT).toList().equals(List.of(new AuditRow(
                        Event.GRANT, SESSION, ORIGIN, selection.level(), selection.duration(), NOW, Source.CHAT, null)))
                        && f.gateway.mirrors == 1 && delivery.equals(f.gateway.lastDelivery) && f.signatures == 1
                        && f.coordinator.snapshot(f.session).grants().equals(List.of(delivery.proof()))
                        && f.gateway.inventory.grants().equals(List.of(delivery.proof())),
                "recovery journals the original decision once and publishes the exact saved grant and result");
        check(f.openStore().snapshot(SESSION, REVISION, NOW.getEpochSecond()).grants()
                        .equals(sessionOnly ? List.of() : List.of(delivery.proof())),
                "reopening after recovery retains only until-revoked grants");
    }

    private static void requireHiddenGrant(Fixture f, String phase) {
        var live = f.coordinator.snapshot(f.session).grants();
        var reopened = f.openStore().snapshot(SESSION, REVISION, NOW.getEpochSecond()).grants();
        var active = f.coordinator.list(f.session).stream().filter(site -> site.source() == SiteSource.GRANTED).toList();
        var idle = f.settings().list(null).stream().filter(site -> site.source() == SiteSource.GRANTED).toList();
        check(live.isEmpty() && reopened.isEmpty() && active.isEmpty() && idle.isEmpty(),
                "Grant must stay hidden " + phase + " (live snapshot=" + live.size() + ", reopened snapshot="
                        + reopened.size() + ", live list=" + active.size() + ", idle list=" + idle.size() + ")");
    }

    private static void doesNotRecoverUnauditedEndedSession(Fixture f) {
        f.failGrantAudit = true;
        var result = approve(f, "ended-without-audit", ORIGIN, READ_FOR_SESSION);
        f.worker.drain();
        check(result.isCompletedExceptionally(), "the temporary proof still needs its journal row");
        f.coordinator.endSession(f.session);
        f.failGrantAudit = false;
        var retry = f.coordinator.synchronize(null);
        f.worker.drain(); retry.join();
        requireHiddenGrant(f, "after the unaudited session has ended");
        check(f.audit.stream().noneMatch(row -> row.event() == Event.GRANT) && f.gateway.mirrors == 0
                        && f.gateway.inventory.grants().isEmpty() && f.openStore().pendingDeliveries().isEmpty(),
                "recovery retires the unaudited proof and reconciles the inventory without reporting a grant");
    }

    private static void doesNotListRevokingUnauditedGrant(Fixture f) {
        f.failGrantAudit = true;
        var result = approve(f, "revoked-without-audit", ORIGIN, EVERYDAY_PERMANENT);
        f.worker.drain();
        check(result.isCompletedExceptionally(), "the permanent proof still needs its journal row");
        f.gateway.onRevoke = ignored -> requireHiddenGrant(f, "while the unaudited proof is being revoked");
        var revoke = f.coordinator.revoke(new Revocation(f.lastSigned.grantId(), null), Source.PHONE, f.session);
        f.worker.drain();
        check(revoke.join().revoked(), "the signed revoke can retire a prepared proof");
        f.failGrantAudit = false;
        var retry = f.settings().synchronize(null);
        f.worker.drain(); retry.join();
        check(f.audit.stream().noneMatch(row -> row.event() == Event.GRANT) && f.gateway.mirrors == 0
                        && f.gateway.inventory.grants().isEmpty() && f.openStore().pendingDeliveries().isEmpty(),
                "recovery retains the tombstone without granting a withdrawn proof or leaving it in inventory");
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
        var reply = approve(f, id, origin, selection);
        f.worker.drain();
        return reply.join();
    }

    private static CompletableFuture<Result> approve(Fixture f, String id, String origin, Selection selection) {
        var reply = f.coordinator.request(new Request(id, origin, selection.level(), REASON, Source.CHAT), f.session);
        f.ui.approve(selection);
        return reply;
    }

    /** Reuses the real encrypted store and its two-key approval in the authenticated gateway suite. */
    public static IdleRevocationPhone idleRevocationPhone(Path path, String owner, String phone, String revision,
            String origin, boolean installed, Clock clock) throws GeneralSecurityException {
        var defaults = installed ? List.of(new InstalledSite(origin, Level.TRANSACTION)) : List.<InstalledSite>of();
        var fixture = new Fixture(path, phone, revision, defaults, owner, clock);
        String grantId = null;
        if (!installed) {
            var admitted = grant(fixture, "earlier-approval", origin, EVERYDAY_PERMANENT);
            check(admitted.granted(), "the other phone has an approved permanent grant");
            grantId = admitted.grantId();
        }
        var coordinator = SiteAccessCoordinator.forSettings(owner, phone, fixture.policy, fixture.openStore(),
                fixture.gateway, fixture.journal, clock, Runnable::run);
        return new IdleRevocationPhone(coordinator, grantId, fixture.audit);
    }

    public record IdleRevocationPhone(SiteAccessCoordinator coordinator, String grantId, List<AuditRow> audit) {}

    private static final class Fixture {
        final AtomicBoolean present = new AtomicBoolean(true);
        final Session session;
        final Sheet ui = new Sheet();
        final Worker worker = new Worker();
        final Relay gateway = new Relay();
        final List<AuditRow> audit = new ArrayList<>();
        final SiteGrantStore.Enrollment enrollment;
        final Policy policy;
        final SiteAccessCoordinator coordinator;
        final Path directory;
        final Clock clock;
        final KeyRing ring = new KeyRing();
        int signatures;
        SiteGrant lastSigned;
        boolean failGrantAudit;
        boolean failAfterGrantAudit;
        boolean failRevocationAudit;
        boolean failAfterRevocationAudit;
        boolean failActivation;
        boolean crashBeforeAudit;
        boolean invalidProof;
        Runnable onGrantAudit = () -> {};
        final ConcurrentHashMap<String, AuditRow> auditedGrants = new ConcurrentHashMap<>();
        final HashSet<String> auditedRevocations = new HashSet<>();
        final Audit journal = new Audit() {
            public void record(AuditRow row) {
                if (failRevocationAudit && row.event() == Event.REVOCATION)
                    throw new IllegalStateException("revoke audit write failed");
                audit.add(row);
            }
            public void recordGrantOnce(String id, AuditRow row) {
                onGrantAudit.run();
                if (crashBeforeAudit) throw new ProcessExit();
                if (failGrantAudit) throw new IllegalStateException("audit write failed");
                if (!auditedGrants.containsKey(id)) {
                    audit.add(row);
                    auditedGrants.put(id, row);
                    if (failAfterGrantAudit) throw new IllegalStateException("lost grant journal commit reply");
                }
            }
            public void recordRevocationOnce(String operation, String entry, AuditRow row) {
                if (failRevocationAudit) throw new IllegalStateException("revoke audit write failed");
                if (auditedRevocations.add(operation + ":" + entry)) {
                    audit.add(row);
                    if (failAfterRevocationAudit) throw new IllegalStateException("lost journal commit reply");
                }
            }
        };

        Fixture(Path directory) throws GeneralSecurityException {
            this(directory, PHONE, REVISION, List.of(new InstalledSite(INSTALLED, Level.TRANSACTION)));
        }

        Fixture(Path directory, String phone, String revision, List<InstalledSite> installed) throws GeneralSecurityException {
            this(directory, phone, revision, installed, OWNER, Clock.fixed(NOW, ZoneOffset.UTC));
        }

        Fixture(Path directory, String phone, String revision, List<InstalledSite> installed, String owner, Clock clock)
                throws GeneralSecurityException {
            this.directory = directory;
            this.clock = clock;
            session = new Session(SESSION, clock.instant().plusSeconds(900), present::get);
            var generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair rules = generator.generateKeyPair();
            KeyPair approval = generator.generateKeyPair();
            enrollment = new SiteGrantStore.Enrollment(owner, phone, "a20-rules", rules.getPublic().getEncoded(),
                    APPROVAL, approval.getPublic().getEncoded());
            policy = new Policy() {
                public String defaultsRevision() { return revision; }
                public List<InstalledSite> installedSites() { return installed; }
                public boolean requestable(String origin) { return !NEVER.equals(origin); }
            };
            gateway.onPrepare = () -> { if (failActivation) ring.failNextCommit = true; };
            coordinator = new SiteAccessCoordinator(owner, phone, policy, openStore(), statement -> {
                signatures++;
                lastSigned = statement;
                if (invalidProof) return CompletableFuture.completedFuture(new SignedSiteGrant(statement, "AAAAAAAAAAAA", "AAAAAAAAAAAA"));
                return CompletableFuture.completedFuture(new SignedSiteGrant(statement,
                        signature(rules.getPrivate(), statement.signingBytes()),
                        signature(approval.getPrivate(), statement.approvalSigningBytes(APPROVAL))));
            }, ui, gateway, journal, clock, Runnable::run, worker);
        }

        SiteAccessCoordinator settings() { return SiteAccessCoordinator.forSettings(enrollment.ownerId(), enrollment.phoneId(), policy, openStore(),
                gateway, journal, clock, worker); }

        SiteGrantStore openStore() {
            return new SiteGrantStore(enrollment, new SealedSiteGrantFile(directory, enrollment.ownerId(), enrollment.phoneId(), () -> ring),
                    auditedGrants::get);
        }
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
        boolean expiredCommand;
        boolean localStep;
        int inventoryFailures;
        int inventoryAttempts;
        Runnable onPrepare = () -> {};
        SiteGrantStore.Delivery lastDelivery;
        SiteGrantStore.Snapshot inventory;
        String lastRequestId;
        String lastSessionId;
        SignedSiteGrant lastMirror;
        Consumer<SignedSiteGrant> onMirror = ignored -> {};
        Consumer<Revocation> onRevoke = ignored -> {};
        final List<Revocation> revokes = new ArrayList<>();
        final HashSet<String> blocked = new HashSet<>();

        public SiteGrantStore.GrantResult prepareGrant(String requestId, String sessionId, SignedSiteGrant proof,
                BooleanSupplier current) {
            check(current.getAsBoolean(), "preparation is bound to the live approval");
            onPrepare.run();
            if (localStep) return null;
            return new SiteGrantStore.GrantResult(("exact-json-" + requestId).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    new byte[] {1, 2, 3, 4});
        }

        public boolean mirrorGrant(SiteGrantStore.Delivery delivery, BooleanSupplier current) throws IOException {
            check(current.getAsBoolean(), "mirror checks that the grant is still effective");
            mirrors++;
            lastDelivery = delivery;
            lastRequestId = delivery.requestId();
            lastSessionId = delivery.sessionId();
            lastMirror = delivery.proof();
            onMirror.accept(lastMirror);
            if (failMirror) throw new IOException("fixture unavailable");
            return !expiredCommand;
        }

        public void synchronizeGrants(SiteGrantStore.Snapshot grants, List<SiteEntry> installed, BooleanSupplier current) throws IOException {
            inventoryAttempts++;
            if (inventoryAttempts <= inventoryFailures) throw new IOException("inventory queue unavailable");
            check(current.getAsBoolean(), "the complete inventory is still current at release");
            inventory = grants;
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
