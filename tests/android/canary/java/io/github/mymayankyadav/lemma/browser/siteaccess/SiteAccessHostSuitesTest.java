package io.github.mymayankyadav.lemma.browser.siteaccess;

import io.github.mymayankyadav.lemma.gateway.keys.SiteGrantPromptFocusTest;
import java.nio.file.Path;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

/** Runs the same behavior suites through the existing Canary Gradle unit-test source set. */
public final class SiteAccessHostSuitesTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test public void provenanceHistoryAndRetriedDenials() throws Exception {
        ProvenanceAuditChecks.main(new String[] {folder.newFolder().getAbsolutePath()});
    }

    @Test public void approvalGuardTimeoutAndCancellation() {
        SiteAccessApprovalDecisionTest.main(new String[0]);
    }

    @Test public void nativeGrantPromptOwnsFocusOnlyAfterLaunch() {
        SiteGrantPromptFocusTest.main(new String[0]);
    }

    @Test public void signedEncryptedGrantLifecycle() throws Exception {
        Path checkout = Path.of(System.getProperty("lemma.checkout"));
        SiteGrantStoreTest.main(new String[] {checkout.resolve(
                "app/browser/siteaccess/test/vectors/b27-site-grant-v1.properties").toString()});
    }

    @Test public void requestGrantAuditAndRevocation() throws Exception {
        SiteAccessCoordinatorTest.main(new String[0]);
    }
}
