package io.github.mymayankyadav.lemma.browser.siteaccess;

import android.content.Context;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Exercises the production no-backup store with the device's actual Android Keystore provider. */
public final class SiteAccessStoreInstrumentationChecks {
    private static final long NOW = 1_700_000_120L;
    private static final String REVISION = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String APPROVAL_KEY = "a20-test-approval-key";

    private SiteAccessStoreInstrumentationChecks() {}

    public static void run(Context context) throws Exception {
        String owner = "a20-owner-" + UUID.randomUUID();
        String phone = "a20-phone-" + UUID.randomUUID();
        String sessionId = UUID.randomUUID().toString();
        var keyGenerator = KeyPairGenerator.getInstance("EC");
        keyGenerator.initialize(new ECGenParameterSpec("secp256r1"));
        var rules = keyGenerator.generateKeyPair();
        var approval = keyGenerator.generateKeyPair();
        var enrollment = new SiteGrantStore.Enrollment(owner, phone, "a20-test-rules-key", rules.getPublic().getEncoded(),
                APPROVAL_KEY, approval.getPublic().getEncoded());
        var temporary = signed(new SiteGrant("temporary-site", owner, phone, "https://temporary.a20.invalid",
                SiteGrant.REFERENCE, SiteGrant.SESSION, sessionId, NOW, NOW + 60, REVISION), rules, approval);
        var persistent = signed(new SiteGrant("persistent-site", owner, phone, "https://persistent.a20.invalid",
                SiteGrant.GENERAL, SiteGrant.UNTIL_REVOKED, null, NOW, SiteGrant.UNTIL_REVOKED_EXPIRES_AT_EPOCH_SECOND,
                REVISION), rules, approval);

        String binding = binding(owner, phone);
        Path directory = context.getNoBackupFilesDir().toPath().resolve("lemma.a20." + binding);
        String aliases = "lemma.a20.v1." + binding + ".";
        check(!Files.exists(directory), "The instrumentation store must have a fresh namespace");
        var journal = new AndroidSiteAccessAudit(context, owner, phone);
        try (journal; var reopenedJournal = new AndroidSiteAccessAudit(context, owner, phone)) {
            var store = AndroidSiteGrantStore.open(context, enrollment, journal);
            check(store.put(temporary, sessionId, REVISION, NOW), "Save session grant in Android Keystore-backed store");
            var delivery = new SiteGrantStore.Delivery("local-request", sessionId, "step", NOW * 1000, persistent, null);
            check(store.putPending(persistent, sessionId, REVISION, NOW)
                            && store.prepareDelivery(persistent, sessionId, REVISION, NOW, delivery),
                    "Seal the until-revoked proof and delivery intent");
            var reopened = AndroidSiteGrantStore.open(context, enrollment, reopenedJournal);
            check(store.snapshot(sessionId, REVISION, NOW).grants().equals(List.of(temporary))
                            && reopened.snapshot(null, REVISION, NOW).grants().isEmpty(),
                    "A prepared proof has no authority before the actual SQLite journal commits");
            journal.recordGrantOnce(persistent.statement().grantId(), SiteAccessCoordinator.grantAuditRow(delivery));
            check(store.snapshot(sessionId, REVISION, NOW).grants().equals(List.of(temporary, persistent)),
                    "Both proofs are present in the active session");
            check(reopened.snapshot(sessionId, REVISION, NOW).grants().equals(List.of(persistent)),
                    "Reopening the store only restores until-revoked access");
            store.endSession(sessionId);
            check(store.snapshot(sessionId, REVISION, NOW).grants().equals(List.of(persistent)), "Retire session access");

            Path previous = directory.resolve("state-3");
            byte[] valid = Files.readAllBytes(previous);
            byte[] modified = valid.clone();
            modified[modified.length - 1] ^= 1;
            Files.write(previous, modified);
            expectUnavailable(reopened, sessionId);
            Files.write(previous, valid);
            check(reopened.snapshot(null, REVISION, NOW).grants().equals(List.of(persistent)),
                    "The authentic sealed state still loads");

            String revoked = persistent.statement().grantId();
            check(reopened.revoke(revoked), "Commit the revocation");
            var afterRevoke = AndroidSiteGrantStore.open(context, enrollment, reopenedJournal);
            check(afterRevoke.snapshot(null, REVISION, NOW).equals(new SiteGrantStore.Snapshot(List.of(), Set.of(revoked))),
                    "Reopen with the same durable tombstone");
            check(!afterRevoke.put(persistent, sessionId, REVISION, NOW), "Reject the same valid signatures after revoke");
            Files.write(directory.resolve("state-4"), valid);
            expectUnavailable(afterRevoke, sessionId);
        } finally {
            try {
                var keystore = KeyStore.getInstance("AndroidKeyStore");
                keystore.load(null);
                for (String alias : Collections.list(keystore.aliases())) {
                    if (alias.startsWith(aliases)) keystore.deleteEntry(alias);
                }
            } finally {
                context.deleteDatabase(journal.getDatabaseName());
                if (Files.isDirectory(directory)) {
                    try (var files = Files.walk(directory)) {
                        for (Path file : files.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.delete(file);
                    }
                }
            }
        }
    }

    private static SignedSiteGrant signed(SiteGrant grant, KeyPair rules, KeyPair approval) throws Exception {
        return new SignedSiteGrant(grant, sign(rules, grant.signingBytes()),
                sign(approval, grant.approvalSigningBytes(APPROVAL_KEY)));
    }

    private static String sign(KeyPair keys, byte[] bytes) throws Exception {
        var signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(keys.getPrivate());
        signer.update(bytes);
        return Base64.getEncoder().encodeToString(signer.sign());
    }

    private static String binding(String owner, String phone) throws Exception {
        byte[] scope = ("org.lemma.android/site-grant-store/v1\n" + owner + "\n" + phone + "\n")
                .getBytes(StandardCharsets.US_ASCII);
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(MessageDigest.getInstance("SHA-256").digest(scope));
    }

    private static void expectUnavailable(SiteGrantStore store, String session) {
        try {
            store.snapshot(session, REVISION, NOW);
        } catch (IllegalStateException refused) {
            return;
        }
        throw new AssertionError("The altered grant store must fail closed");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
