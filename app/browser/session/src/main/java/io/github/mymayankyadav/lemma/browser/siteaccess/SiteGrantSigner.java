package io.github.mymayankyadav.lemma.browser.siteaccess;

import java.util.concurrent.CompletableFuture;

@FunctionalInterface
public interface SiteGrantSigner {
    /** Complete with both signatures or null on refusal. Cancelling retires the native attempt. */
    CompletableFuture<SignedSiteGrant> sign(SiteGrant statement);
}
