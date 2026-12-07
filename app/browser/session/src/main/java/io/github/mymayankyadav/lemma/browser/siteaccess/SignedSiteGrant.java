package io.github.mymayankyadav.lemma.browser.siteaccess;

/** The two B27 signatures use P-256 ECDSA DER and standard padded Base64. */
public record SignedSiteGrant(SiteGrant statement, String signatureBase64, String passkeySignatureBase64) {
    public SignedSiteGrant {
        if (statement == null || !signatureLength(signatureBase64) || !signatureLength(passkeySignatureBase64)) {
            throw new IllegalArgumentException("A site grant requires both signatures");
        }
    }

    private static boolean signatureLength(String signature) {
        return signature != null && signature.length() >= 12 && signature.length() <= 96;
    }
}
