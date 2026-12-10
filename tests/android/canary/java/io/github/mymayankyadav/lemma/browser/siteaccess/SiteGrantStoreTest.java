package io.github.mymayankyadav.lemma.browser.siteaccess;

import io.github.mymayankyadav.lemma.gateway.keys.SiteGrantSignatures;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

public final class SiteGrantStoreTest {
    private static final String OWNER = "owner-b27-fixture";
    private static final String PHONE = "phone-b27-fixture";
    private static final String SESSION = "session-b27-fixture";
    private static final String REVISION = "b".repeat(64);
    private static final long NOW = 1_700_000_120L;
    private static final String RULES_KEY = "rules-b27-vector";
    private static final String APPROVAL_KEY = "approval-b27-vector";

    private record Fixtures(SiteGrantStore.Enrollment enrollment, SignedSiteGrant session, SignedSiteGrant permanent) {}

    private SiteGrantStoreTest() {}

    public static void main(String[] args) throws Exception {
        Fixtures fixtures = canonicalVectors(Path.of(args[0]));
        Path temporary = Files.createTempDirectory("lemma-a20-store-test-");
        try {
            lifetimeAndRestart(temporary.resolve("lifetime"), fixtures);
            stagedProofRequiresAcknowledgment(temporary.resolve("staged"), fixtures);
            revocationAndRollback(temporary.resolve("rollback"), fixtures);
            rotationKeepsPendingDeliveryReadable(temporary.resolve("rotation-delivery"), fixtures);
            tamperingAndCopy(temporary.resolve("copy"), fixtures);
            encryptionAndScopeBinding(temporary.resolve("binding"));
            interruptedWrite(temporary.resolve("interruption"), fixtures);
            lostCommitReply(temporary.resolve("lost-reply"), fixtures);
            auditBeforeActivation(temporary.resolve("audit"), fixtures);
            outstandingDeliveryRequiresExactJournalRow(temporary.resolve("audit-delivery"), fixtures);
            concurrentRevocation(temporary.resolve("concurrent"), fixtures);
            legacyStateAndOperationReplay(temporary.resolve("legacy-revoke"), fixtures);
        } finally {
            try (var paths = Files.walk(temporary)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.delete(path);
            }
        }
        System.out.println("SiteGrantStoreTest passed");
    }

    private static void legacyStateAndOperationReplay(Path path, Fixtures fixtures) throws Exception {
        var keys = new TestKeys();
        var store = open(path, keys, fixtures.enrollment);
        check(store.put(fixtures.permanent, SESSION, REVISION, NOW), "save the legacy permanent grant");
        var file = new SealedSiteGrantFile(path, OWNER, PHONE, () -> keys);
        file.access(transaction -> {
            byte[] current = transaction.read();
            check(java.nio.ByteBuffer.wrap(current).getInt() == 4
                            && java.nio.ByteBuffer.wrap(current, current.length - 4, 4).getInt() == 0,
                    "the pre-revocation state has no format-4 operation records");
            byte[] legacy = Arrays.copyOf(current, current.length - 4);
            java.nio.ByteBuffer.wrap(legacy).putInt(3);
            transaction.replace(legacy);
            return null;
        });
        var restored = open(path, keys, fixtures.enrollment);
        check(restored.snapshot(null, REVISION, NOW).grants().equals(List.of(fixtures.permanent)),
                "reading a previous format keeps the existing grant");
        var first = restored.revokeWithAudit("operation-audit-fixture", null, fixtures.permanent.statement().origin(),
                "ipad", null, NOW * 1000, null);
        var reopened = open(path, keys, fixtures.enrollment);
        var repeated = reopened.revokeWithAudit("operation-audit-fixture", null, fixtures.permanent.statement().origin(),
                "ipad", SESSION, (NOW + 60) * 1000, "read-only");
        check(first.equals(repeated) && repeated.statements().equals(List.of(fixtures.permanent.statement()))
                        && repeated.sessionId() == null && repeated.installedLevel() == null
                        && repeated.auditTimeMillis() == NOW * 1000,
                "operation replay retains the original context and full claims after restart");
        expect(IllegalStateException.class, () -> reopened.revokeWithAudit("operation-audit-fixture", null,
                "https://different.fixture.invalid", "ipad", null, NOW * 1000, null));
        check(reopened.pendingRevocationAudits().equals(List.of(first)), "a changed selector cannot rewrite the intent");
        reopened.acknowledgeRevocationAudit(first);
        check(open(path, keys, fixtures.enrollment).pendingRevocationAudits().isEmpty(), "journal acknowledgment is durable");
    }

    private static Fixtures canonicalVectors(Path path) throws Exception {
        var properties = new Properties();
        try (var input = Files.newInputStream(path)) { properties.load(input); }
        byte[] rules = bytes(properties, "rules_spki_base64");
        byte[] approval = bytes(properties, "approval_spki_base64");
        var pin = new SiteGrantStore.Enrollment(OWNER, PHONE, RULES_KEY, rules, APPROVAL_KEY, approval);
        var signatures = new SiteGrantSignatures(pin.rulesSpki(), pin.approvalSpki(), APPROVAL_KEY);
        var session = new SiteGrant("grant-session-01", OWNER, PHONE, "https://reading.fixture.invalid:8443",
                SiteGrant.REFERENCE, SiteGrant.SESSION, SESSION, 1_700_000_000L, 1_700_086_400L, REVISION);
        var permanent = new SiteGrant("grant-everyday-01", OWNER, PHONE, "https://everyday.fixture.invalid",
                SiteGrant.GENERAL, SiteGrant.UNTIL_REVOKED, null, 1_700_000_000L,
                SiteGrant.UNTIL_REVOKED_EXPIRES_AT_EPOCH_SECOND, REVISION);
        var sessionProof = vector(properties, "session", session, signatures);
        var permanentProof = vector(properties, "until_revoked", permanent, signatures);

        var expanded = new SiteGrant(session.grantId(), OWNER, PHONE, session.origin(), SiteGrant.GENERAL,
                session.duration(), SESSION, session.issuedAtEpochSecond(), session.expiresAtEpochSecond(), REVISION);
        check(!signatures.verifies(new SignedSiteGrant(expanded, sessionProof.signatureBase64(),
                sessionProof.passkeySignatureBase64())), "changing read-only to everyday invalidates both signatures");
        check(!signatures.verifies(new SignedSiteGrant(session, sessionProof.passkeySignatureBase64(),
                sessionProof.signatureBase64())), "signatures cannot trade keys");
        var mismatchedKeyId = new SiteGrantSignatures(rules, approval, "unrelated-approval-key");
        check(!mismatchedKeyId.verifies(sessionProof), "approval signature pins the B27 approval key ID");
        check(!signatures.verifies(new SignedSiteGrant(session, sessionProof.signatureBase64().replace("=", ""),
                sessionProof.passkeySignatureBase64())), "unpadded Base64 is refused");
        byte[] der = Base64.getDecoder().decode(sessionProof.signatureBase64());
        String paddedDer = Base64.getEncoder().encodeToString(Arrays.copyOf(der, der.length + 1));
        check(!signatures.verifies(new SignedSiteGrant(session, paddedDer, sessionProof.passkeySignatureBase64())),
                "DER with trailing data is refused");
        check(!SiteGrant.isCanonicalOrigin("https://reading.fixture.invalid:443"), "reject default port");
        check(!SiteGrant.isCanonicalOrigin("https://reading.fixture.invalid/path"), "reject origins with paths");
        check(!SiteGrant.isCanonicalOrigin("https://reading.fixture.invalid."), "reject a trailing DNS dot");
        check(SiteGrant.isCanonicalOrigin("https://reading.fixture.invalid:8443"), "keep an exact non-default port");
        expect(IllegalArgumentException.class, () -> new SiteGrant("id", OWNER, PHONE, permanent.origin(),
                "transaction", SiteGrant.UNTIL_REVOKED, null, 1, SiteGrant.UNTIL_REVOKED_EXPIRES_AT_EPOCH_SECOND,
                REVISION));
        expect(IllegalArgumentException.class, () -> new SiteGrant("id", OWNER, PHONE, session.origin(),
                SiteGrant.REFERENCE, SiteGrant.SESSION, SESSION, 1, 86_402, REVISION));
        return new Fixtures(pin, sessionProof, permanentProof);
    }

    private static SignedSiteGrant vector(Properties source, String prefix, SiteGrant claims,
            SiteGrantSignatures signatures) {
        check(Arrays.equals(claims.signingBytes(), bytes(source, prefix + "_statement_base64")), "B27 statement bytes");
        String approvalPrefix = "org.lemma.browser.rules/site-grant-approval/v1\n" + APPROVAL_KEY + "\n";
        check(new String(claims.approvalSigningBytes(APPROVAL_KEY), StandardCharsets.US_ASCII)
                .equals(approvalPrefix + new String(claims.signingBytes(), StandardCharsets.US_ASCII)),
                "approval bytes prepend exactly two LF-terminated lines");
        var proof = new SignedSiteGrant(claims, source.getProperty(prefix + "_rules_signature_base64"),
                source.getProperty(prefix + "_approval_signature_base64"));
        check(signatures.verifies(proof), "verify both B27 signatures");
        return proof;
    }

    private static void lifetimeAndRestart(Path path, Fixtures fixtures) throws Exception {
        var keys = new TestKeys();
        var store = open(path, keys, fixtures.enrollment);
        check(!store.put(fixtures.session, "different-session", REVISION, NOW), "wrong session refused");
        check(!store.put(fixtures.session, SESSION, "a".repeat(64), NOW), "wrong defaults revision refused");
        check(!store.put(fixtures.session, SESSION, REVISION, fixtures.session.statement().issuedAtEpochSecond() - 1),
                "a not-yet-valid proof is refused");
        check(store.put(fixtures.session, SESSION, REVISION, NOW), "save session grant");
        check(store.put(fixtures.permanent, SESSION, REVISION, NOW), "save until-revoked grant");
        check(store.snapshot(SESSION, REVISION, NOW).grants().equals(List.of(fixtures.session, fixtures.permanent)),
                "the live session gets both grants");
        check(store.snapshot("different-session", REVISION, NOW).grants().equals(List.of(fixtures.permanent)),
                "a different session has no temporary grant");
        check(store.snapshot(SESSION, REVISION, fixtures.session.statement().expiresAtEpochSecond()).grants()
                .equals(List.of(fixtures.permanent)), "expiry is exclusive");
        check(store.snapshot(SESSION, "a".repeat(64), NOW).grants().isEmpty(), "new defaults revision rejects old proof");
        var restarted = open(path, keys, fixtures.enrollment);
        check(restarted.snapshot(SESSION, REVISION, NOW).grants().equals(List.of(fixtures.permanent)),
                "restart keeps until-revoked access and retires session access despite a repeated session ID");
        check(!restarted.put(fixtures.session, SESSION, REVISION, NOW), "a stored session proof cannot be reactivated");
        store.endSession(SESSION);
        check(store.snapshot(SESSION, REVISION, NOW).grants().equals(List.of(fixtures.permanent)),
                "ending the session immediately retires its grant");
        check(!store.put(fixtures.session, SESSION, REVISION, NOW), "late approval from a closed session is refused");
        var receipt = restarted.revokeWithReceipt(fixtures.session.statement().grantId());
        check(receipt.accepted() && fixtures.session.statement().equals(receipt.statement()),
                "remote revoke retains audit metadata for the expired session");
        check(!new String(Files.readAllBytes(stateAt(path, 3)), StandardCharsets.ISO_8859_1)
                .contains(fixtures.permanent.statement().origin()), "state contains no cleartext site origin");
    }

    private static void revocationAndRollback(Path path, Fixtures fixtures) throws Exception {
        var keys = new TestKeys();
        var store = open(path, keys, fixtures.enrollment);
        check(store.put(fixtures.permanent, SESSION, REVISION, NOW), "save the grant to revoke");
        Path previousFile = stateAt(path, 1);
        byte[] previous = Files.readAllBytes(previousFile);
        String id = fixtures.permanent.statement().grantId();
        check(store.revoke(id), "revoke durably");
        Path currentFile = stateAt(path, 2);
        byte[] revoked = Files.readAllBytes(currentFile);
        var restarted = open(path, keys, fixtures.enrollment);
        check(restarted.snapshot(null, REVISION, NOW).equals(new SiteGrantStore.Snapshot(List.of(), Set.of(id))),
                "restart keeps the tombstone");
        check(!restarted.put(fixtures.permanent, SESSION, REVISION, NOW), "a valid replay is refused after revoke");
        check(restarted.revokeWithReceipt(id).statement().equals(fixtures.permanent.statement()),
                "repeated revoke retains the original audit claims");
        Files.write(previousFile, previous);
        Files.delete(currentFile);
        expect(IllegalStateException.class, () -> restarted.snapshot(SESSION, REVISION, NOW));
        Files.write(currentFile, previous);
        expect(IllegalStateException.class, () -> restarted.snapshot(SESSION, REVISION, NOW));
        Files.write(currentFile, revoked);
        check(restarted.snapshot(null, REVISION, NOW).revokedGrantIds().equals(Set.of(id)),
                "restoring the current commit preserves the revocation");

        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        var rotated = new SiteGrantStore.Enrollment(OWNER, PHONE, RULES_KEY, fixtures.enrollment.rulesSpki(),
                "replacement-approval-key", generator.generateKeyPair().getPublic().getEncoded());
        var reEnrolled = open(path, keys, rotated);
        check(reEnrolled.snapshot(null, REVISION, NOW).revokedGrantIds().contains(id),
                "approval rotation retains the phone's revoked IDs");
    }

    private static void rotationKeepsPendingDeliveryReadable(Path path, Fixtures fixtures) throws Exception {
        var keys = new TestKeys();
        var store = open(path, keys, fixtures.enrollment);
        String tombstone = "unrelated-revoked-grant";
        check(store.revoke(tombstone), "save unrelated revoke history");
        var delivery = new SiteGrantStore.Delivery("local-step-01", SESSION, "step", NOW * 1000,
                fixtures.permanent, null);
        check(store.putPending(fixtures.permanent, SESSION, REVISION, NOW)
                        && store.prepareDelivery(fixtures.permanent, SESSION, REVISION, NOW, delivery),
                "prepare a grant with a durable outstanding delivery");
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        var replacement = new SiteGrantStore.Enrollment(OWNER, PHONE, RULES_KEY, fixtures.enrollment.rulesSpki(),
                "replacement-approval-key", generator.generateKeyPair().getPublic().getEncoded());
        check(store.canJournal(delivery, REVISION, NOW), "old live key can journal its pending delivery");
        store.useApprovalKey(replacement.approvalKeyId(), replacement.approvalSpki());
        check(!store.canJournal(delivery, REVISION, NOW), "a live store must retire a replaced Drive approval key");
        store.useApprovalKey(fixtures.enrollment.approvalKeyId(), fixtures.enrollment.approvalSpki());
        check(store.canJournal(delivery, REVISION, NOW), "the same store must accept the newly installed verifier");
        var rotated = open(path, keys, replacement);
        var snapshot = rotated.snapshot(null, REVISION, NOW);
        check(snapshot.grants().isEmpty() && snapshot.revokedGrantIds().contains(tombstone)
                        && rotated.pendingDeliveries().equals(List.of(delivery)),
                "retired-key proofs have no authority but cannot corrupt authenticated history or recovery intent");
        check(rotated.revokeWithReceipt(fixtures.permanent.statement().grantId()).accepted(),
                "the new enrollment can still tighten old-key records");
        rotated.acknowledgeDelivery(delivery, NOW);
        check(rotated.pendingDeliveries().isEmpty() && rotated.snapshot(null, REVISION, NOW).revokedGrantIds()
                        .containsAll(Set.of(tombstone, fixtures.permanent.statement().grantId())),
                "reconciliation retires the old delivery without discarding unrelated revocations");
    }

    private static void stagedProofRequiresAcknowledgment(Path path, Fixtures fixtures) throws Exception {
        var keys = new TestKeys();
        var store = open(path, keys, fixtures.enrollment);
        check(store.putPending(fixtures.permanent, SESSION, REVISION, NOW), "persist the staged proof");
        check(Files.size(stateAt(path, 1)) > 0 && store.snapshot(null, REVISION, NOW).grants().isEmpty(),
                "the durable proof is excluded from evaluation before acknowledgement");
        var reopened = open(path, keys, fixtures.enrollment);
        check(reopened.snapshot(null, REVISION, NOW).grants().isEmpty()
                        && !reopened.activate(fixtures.permanent, SESSION, REVISION, NOW)
                        && !reopened.put(fixtures.permanent, SESSION, REVISION, NOW),
                "a discarded Drive window cannot revive the staged proof from disk");
        check(!store.activate(fixtures.permanent, "different-session", REVISION, NOW),
                "even a permanent staged proof is tied to the Drive session that requested it");
        check(store.activate(fixtures.permanent, SESSION, REVISION, NOW)
                        && reopened.snapshot(null, REVISION, NOW).grants().equals(List.of(fixtures.permanent)),
                "only the live acknowledged operation can activate the proof across stores");

        check(store.putPending(fixtures.session, SESSION, REVISION, NOW), "keep a pending session proof");
        var receipt = reopened.revokeWithReceipt(fixtures.session.statement().grantId());
        check(receipt.accepted() && fixtures.session.statement().equals(receipt.statement())
                        && !store.activate(fixtures.session, SESSION, REVISION, NOW),
                "durable revoke retains pending proof metadata and wins against a late acknowledgement");
    }

    private static void tamperingAndCopy(Path path, Fixtures fixtures) throws Exception {
        var originalKeys = new TestKeys();
        var copiedKeys = new TestKeys();
        Path first = path.resolve("first");
        Path second = path.resolve("second");
        var original = open(first, originalKeys, fixtures.enrollment);
        var anotherInstallation = open(second, copiedKeys, fixtures.enrollment);
        check(original.put(fixtures.permanent, SESSION, REVISION, NOW), "save original proof");
        check(anotherInstallation.put(fixtures.permanent, SESSION, REVISION, NOW), "independent installation setup");
        Path originalFile = stateAt(first, 1);
        byte[] ciphertext = Files.readAllBytes(originalFile);
        byte[] tampered = ciphertext.clone();
        tampered[tampered.length - 1] ^= 1;
        Files.write(originalFile, tampered);
        expect(IllegalStateException.class, () -> original.snapshot(SESSION, REVISION, NOW));
        Files.write(originalFile, ciphertext);
        check(original.snapshot(null, REVISION, NOW).grants().equals(List.of(fixtures.permanent)), "original is valid");
        Files.write(stateAt(second, 1), ciphertext);
        expect(IllegalStateException.class, () -> anotherInstallation.snapshot(SESSION, REVISION, NOW));
        // Even with a matching test marker, another installation's AES key cannot open the ciphertext.
        copiedKeys.replaceAnchor(originalKeys.anchor());
        expect(IllegalStateException.class, () -> anotherInstallation.snapshot(SESSION, REVISION, NOW));
    }

    private static void encryptionAndScopeBinding(Path root) throws Exception {
        var firstKeys = new TestKeys();
        var otherOwnerKeys = new TestKeys();
        Path firstPath = root.resolve("first");
        Path otherPath = root.resolve("other");
        var first = new SealedSiteGrantFile(firstPath, OWNER, PHONE, () -> firstKeys);
        var other = new SealedSiteGrantFile(otherPath, "different-owner", PHONE, () -> otherOwnerKeys);
        byte[] records = {1, 2, 3};
        first.access(transaction -> { transaction.replace(records); return null; });
        other.access(transaction -> { transaction.replace(records); return null; });
        Path boundState = stateAt(otherPath, 1);
        Files.write(boundState, Files.readAllBytes(stateAt(firstPath, 1)));
        // Hold the test AES key and commit digest constant to isolate authenticated owner binding.
        otherOwnerKeys.values.put(otherOwnerKeys.encryptionAlias(), firstKeys.values.get(firstKeys.encryptionAlias()));
        String originalMarker = firstKeys.anchor();
        String unrelatedMarker = otherOwnerKeys.anchor();
        String markerWithOtherOwner = unrelatedMarker.substring(0, unrelatedMarker.lastIndexOf('.') + 1)
                + originalMarker.substring(originalMarker.lastIndexOf('.') + 1);
        otherOwnerKeys.replaceAnchor(markerWithOtherOwner);
        expect(IllegalStateException.class, () -> other.access(SealedSiteGrantFile.Transaction::read));
    }

    private static void interruptedWrite(Path path, Fixtures fixtures) throws Exception {
        var keys = new TestKeys();
        var store = open(path, keys, fixtures.enrollment);
        check(store.put(fixtures.permanent, SESSION, REVISION, NOW), "save previous state");
        keys.failNextCommit = true;
        expect(IllegalStateException.class, () -> store.put(fixtures.session, SESSION, REVISION, NOW));
        Path next = stateAt(path, 2);
        byte[] orphan = Files.readAllBytes(next);
        check(open(path, keys, fixtures.enrollment).snapshot(SESSION, REVISION, NOW).grants()
                .equals(List.of(fixtures.permanent)), "reopen takes the last complete commit");
        keys.failNextCommit = true;
        String id = fixtures.permanent.statement().grantId();
        expect(IllegalStateException.class, () -> store.revoke(id));
        var pending = store.snapshot(SESSION, REVISION, NOW);
        check(pending.grants().isEmpty() && pending.revokedGrantIds().equals(Set.of(id)),
                "a failed revoke fences the running session until retry");
        keys.failCleanup = true;
        check(store.revoke(id), "retry revoke from previous complete commit");
        var reopened = open(path, keys, fixtures.enrollment);
        check(reopened.snapshot(null, REVISION, NOW).revokedGrantIds().equals(Set.of(id)),
                "old marker left behind cannot override the newer commit");
        Files.write(next, orphan);
        expect(IllegalStateException.class, () -> reopened.snapshot(SESSION, REVISION, NOW));
    }

    private static void concurrentRevocation(Path path, Fixtures fixtures) throws Exception {
        var keys = new TestKeys();
        var writer = open(path, keys, fixtures.enrollment);
        var revoker = open(path, keys, fixtures.enrollment);
        String id = fixtures.permanent.statement().grantId();
        var put = CompletableFuture.supplyAsync(() -> writer.put(fixtures.permanent, SESSION, REVISION, NOW));
        var revoke = CompletableFuture.supplyAsync(() -> revoker.revoke(id));
        put.get();
        check(revoke.get(), "concurrent revoke confirms");
        check(writer.snapshot(null, REVISION, NOW).equals(new SiteGrantStore.Snapshot(List.of(), Set.of(id))),
                "concurrent insert cannot escape the durable revoke");
    }

    private static void lostCommitReply(Path path, Fixtures fixtures) {
        var keys = new TestKeys();
        var store = open(path, keys, fixtures.enrollment);
        keys.failAfterCommit = true;
        check(store.put(fixtures.permanent, SESSION, REVISION, NOW), "recognize the commit despite a lost reply");
        check(open(path, keys, fixtures.enrollment).snapshot(null, REVISION, NOW).grants()
                .equals(List.of(fixtures.permanent)), "reopen the positively confirmed commit");
    }

    private static void auditBeforeActivation(Path path, Fixtures fixtures) throws Exception {
        var keys = new TestKeys();
        var store = open(path, keys, fixtures.enrollment);
        expect(IllegalStateException.class, () -> store.put(fixtures.permanent, SESSION, REVISION, NOW, () -> {
            throw new IllegalStateException("Fixture audit write failed");
        }));
        check(open(path, keys, fixtures.enrollment).snapshot(null, REVISION, NOW).grants().isEmpty(),
                "a failed audit cannot leave an active grant after restart");
        var audited = new AtomicInteger();
        check(store.put(fixtures.permanent, SESSION, REVISION, NOW, audited::incrementAndGet), "audited write succeeds");
        check(store.put(fixtures.permanent, SESSION, REVISION, NOW, audited::incrementAndGet), "idempotent accepted proof");
        check(audited.get() == 1, "audit runs exactly once before the grant is saved");
    }

    private static void outstandingDeliveryRequiresExactJournalRow(Path path, Fixtures fixtures) {
        var keys = new TestKeys();
        var file = new SealedSiteGrantFile(path, OWNER, PHONE, () -> keys);
        var store = new SiteGrantStore(fixtures.enrollment, file);
        var delivery = new SiteGrantStore.Delivery("unaudited-step", SESSION, "step", NOW * 1000,
                fixtures.permanent, null);
        check(store.putPending(fixtures.permanent, SESSION, REVISION, NOW)
                        && store.prepareDelivery(fixtures.permanent, SESSION, REVISION, NOW, delivery),
                "save the format-4 outbox intent before journal availability");

        var reopened = open(path, keys, fixtures.enrollment);
        reopened.acknowledgeDelivery(delivery, NOW);
        check(reopened.pendingDeliveries().equals(List.of(delivery)) && reopened.snapshot(null, REVISION, NOW).grants().isEmpty(),
                "bare reads and premature acknowledgment cannot expose a reopened proof without journal evidence");

        var expected = SiteAccessCoordinator.grantAuditRow(delivery);
        var wrong = new SiteAccessCoordinator.AuditRow(expected.event(), expected.sessionId(), expected.origin(),
                expected.level(), expected.duration(), expected.time().plusMillis(1), expected.source(), expected.refusal());
        var mismatched = new SiteGrantStore(fixtures.enrollment, file, id -> wrong);
        mismatched.acknowledgeDelivery(delivery, NOW);
        check(mismatched.snapshot(null, REVISION, NOW).grants().isEmpty()
                        && mismatched.pendingDeliveries().equals(List.of(delivery)),
                "a row with the right key and a different deadline-independent timestamp cannot remove the gate");

        var unavailable = new SiteGrantStore(fixtures.enrollment, file, id -> { throw new IllegalStateException(); });
        check(unavailable.snapshot(null, REVISION, NOW).grants().isEmpty(), "a journal read failure withholds the grant");
        var audited = new SiteGrantStore(fixtures.enrollment, file, id ->
                fixtures.permanent.statement().grantId().equals(id) ? expected : null);
        check(audited.snapshot(null, REVISION, NOW).grants().equals(List.of(fixtures.permanent)),
                "the exact row activates the previously sealed proof without a second storage write");
        audited.acknowledgeDelivery(delivery, NOW);
        check(reopened.pendingDeliveries().isEmpty() && reopened.snapshot(null, REVISION, NOW).grants().equals(List.of(fixtures.permanent)),
                "the acknowledged proof stays active when the audited delivery is retired");
    }

    private static SiteGrantStore open(Path path, TestKeys keys, SiteGrantStore.Enrollment pin) {
        return new SiteGrantStore(pin, new SealedSiteGrantFile(path, pin.ownerId(), pin.phoneId(), () -> keys));
    }

    private static byte[] bytes(Properties properties, String name) {
        return Base64.getDecoder().decode(properties.getProperty(name));
    }

    private static Path stateAt(Path path, int generation) throws IOException {
        try (var files = Files.walk(path)) {
            return files.filter(file -> file.getFileName().toString().equals("state-" + generation))
                    .findFirst().orElseThrow();
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    @FunctionalInterface
    private interface Checked { void run() throws Exception; }

    private static void expect(Class<? extends Exception> type, Checked check) throws Exception {
        try {
            check.run();
        } catch (Exception failure) {
            if (type.isInstance(failure)) return;
            throw failure;
        }
        throw new AssertionError("Expected " + type.getSimpleName());
    }

    private static final class TestKeys implements SealedSiteGrantFile.KeyRing {
        private final Map<String, SecretKey> values = new HashMap<>();
        private boolean failNextCommit;
        private boolean failAfterCommit;
        private boolean failCleanup;

        @Override public Iterable<String> aliases() { return new ArrayList<>(values.keySet()); }
        @Override public SecretKey get(String alias) { return values.get(alias); }

        @Override public SecretKey create(String alias) throws GeneralSecurityException {
            if (alias.contains(".commit.") && failNextCommit) {
                failNextCommit = false;
                throw new GeneralSecurityException("Fixture lost its commit marker write");
            }
            var generator = KeyGenerator.getInstance("AES");
            generator.init(256);
            SecretKey key = generator.generateKey();
            if (values.putIfAbsent(alias, key) != null) throw new GeneralSecurityException("Alias already exists");
            if (alias.contains(".commit.") && failAfterCommit) {
                failAfterCommit = false;
                throw new GeneralSecurityException("Fixture lost the reply after committing");
            }
            return key;
        }

        @Override public void delete(String alias) throws GeneralSecurityException {
            if (failCleanup) throw new GeneralSecurityException("Fixture lost its old marker cleanup");
            values.remove(alias);
        }

        String anchor() {
            return values.keySet().stream().filter(alias -> alias.contains(".commit.")).findFirst().orElseThrow();
        }

        String encryptionAlias() {
            return values.keySet().stream().filter(alias -> alias.endsWith(".aes")).findFirst().orElseThrow();
        }

        void replaceAnchor(String next) {
            values.put(next, values.remove(anchor()));
        }
    }
}
