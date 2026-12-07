package io.github.mymayankyadav.lemma.gateway.keys;

import io.github.mymayankyadav.lemma.browser.siteaccess.SignedSiteGrant;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.interfaces.ECPublicKey;
import java.util.Base64;

/** Reuses A5's P-256 and canonical DER checks for the two pinned site-grant keys. */
public final class SiteGrantSignatures {
    private final ECPublicKey rules;
    private final ECPublicKey approval;
    private final String approvalKeyId;

    public SiteGrantSignatures(byte[] rulesSpki, byte[] approvalSpki, String approvalKeyId)
            throws GeneralSecurityException {
        if (approvalKeyId == null || !approvalKeyId.matches("[a-z0-9_-]{1,64}")) {
            throw new InvalidKeyException("Invalid approval key ID");
        }
        rules = LocalKeyRegistration.decodePublicKey(rulesSpki);
        approval = LocalKeyRegistration.decodePublicKey(approvalSpki);
        if (rules.getW().equals(approval.getW())) throw new InvalidKeyException("Site grants require two distinct keys");
        this.approvalKeyId = approvalKeyId;
    }

    public boolean verifies(SignedSiteGrant grant) {
        return verifies(rules, grant.statement().signingBytes(), grant.signatureBase64())
                && verifies(approval, grant.statement().approvalSigningBytes(approvalKeyId),
                        grant.passkeySignatureBase64());
    }

    private static boolean verifies(ECPublicKey key, byte[] message, String encoded) {
        try {
            byte[] signature = Base64.getDecoder().decode(encoded);
            return Base64.getEncoder().encodeToString(signature).equals(encoded)
                    && LocalKeyRegistration.verifySignature(key, message, signature);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }
}
