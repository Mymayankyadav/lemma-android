package io.github.mymayankyadav.lemma.browser.siteaccess;

import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.UUID;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

/** Real A20 ECDSA proofs and encrypted grant file. Only the platform key ring lives in memory. */
public final class ProvenanceGrantFixture {
    public final String owner = UUID.randomUUID().toString(), phone = UUID.randomUUID().toString();
    public static final String DRIVE = "drive-test";
    public static final long NOW = 1_700_000_000L;
    private final KeyPair rules = key(), approval = key();
    public final SiteGrantStore.Enrollment pin = new SiteGrantStore.Enrollment(owner, phone, "rules-test",
            rules.getPublic().getEncoded(), "approval-test", approval.getPublic().getEncoded());
    public final SiteGrantStore store;

    public ProvenanceGrantFixture(Path directory) {
        var ring = new SealedSiteGrantFile.KeyRing() {
            private final HashMap<String, SecretKey> keys = new HashMap<>();
            public Iterable<String> aliases() { return new ArrayList<>(keys.keySet()); }
            public SecretKey get(String alias) { return keys.get(alias); }
            public SecretKey create(String alias) throws java.security.GeneralSecurityException {
                var generator = KeyGenerator.getInstance("AES");
                var secret = generator.generateKey();
                if (keys.putIfAbsent(alias, secret) != null) throw new IllegalStateException("duplicate alias");
                return secret;
            }
            public void delete(String alias) { keys.remove(alias); }
        };
        store = new SiteGrantStore(pin, new SealedSiteGrantFile(directory, owner, phone, () -> ring));
    }

    public SignedSiteGrant grant(String origin, String defaults, boolean session) throws Exception {
        var grant = new SiteGrant(UUID.randomUUID().toString(), owner, phone, origin, SiteGrant.REFERENCE,
                session ? SiteGrant.SESSION : SiteGrant.UNTIL_REVOKED, session ? DRIVE : null, NOW,
                session ? NOW + 600 : SiteGrant.UNTIL_REVOKED_EXPIRES_AT_EPOCH_SECOND, defaults);
        var signed = new SignedSiteGrant(grant, sign(rules, grant.signingBytes()),
                sign(approval, grant.approvalSigningBytes(pin.approvalKeyId())));
        if (!store.put(signed, DRIVE, defaults, NOW)) throw new AssertionError("signed grant was not stored");
        return signed;
    }

    private static KeyPair key() {
        try {
            var generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return generator.generateKeyPair();
        } catch (java.security.GeneralSecurityException failure) { throw new AssertionError(failure); }
    }

    private static String sign(KeyPair pair, byte[] bytes) throws Exception {
        var signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(pair.getPrivate());
        signer.update(bytes);
        return Base64.getEncoder().encodeToString(signer.sign());
    }
}
