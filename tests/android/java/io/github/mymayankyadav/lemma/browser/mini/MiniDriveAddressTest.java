package io.github.mymayankyadav.lemma.browser.mini;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import org.junit.Test;

public final class MiniDriveAddressTest {
    @Test public void removesFragmentAndDefaultPortForTheGuardedNetworkOrigin() {
        assertEquals("https://example.invalid/lesson?source=mini", MiniDriveAddress.forGuardedEntry(
                "https://EXAMPLE.invalid:443/lesson?source=mini#reference"));
        assertEquals("https://example.invalid/lesson", MiniDriveAddress.forGuardedEntry(
                "https://example.invalid/lesson#part-two"));
    }

    @Test public void preservesNondefaultPortsAndEscapedPathAndQueryData() {
        assertEquals("https://example.invalid:8443/a%2Fb?q=%23%26", MiniDriveAddress.forGuardedEntry(
                "https://example.invalid:8443/old/../a%2Fb?q=%23%26#anchor"));
        assertEquals("https://example.invalid/", MiniDriveAddress.forGuardedEntry("https://example.invalid/"));
    }

    @Test public void refusesAddressesOutsideTheExistingHttpsAdmission() {
        for (String page : new String[] {null, "", "javascript:alert(1)", "http://example.invalid/",
                "https://owner@example.invalid/", "https://example.invalid:0/", "https://example.invalid:65536/",
                "https://example.invalid/has space", "https:///no-host", "https://example.invalid/" + "a".repeat(4096)}) {
            assertNull(page, MiniDriveAddress.forGuardedEntry(page));
        }
    }
}
