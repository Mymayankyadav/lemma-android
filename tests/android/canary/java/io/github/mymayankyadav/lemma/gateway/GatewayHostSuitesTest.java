package io.github.mymayankyadav.lemma.gateway;

import org.junit.Test;

/** Run the gateway's host regressions through the existing Canary CI unit-test task. */
public final class GatewayHostSuitesTest {
    @Test public void commandBoundaryAndClockRecovery() throws Exception {
        CommandGatewayTest.main(new String[0]);
    }

    @Test public void firstPartyCoreTransport() throws Exception {
        CoreTransportTest.main(new String[0]);
    }

    @Test public void siteAccessLeaseInvalidation() throws Exception {
        SiteAccessLeaseClientTest.main(new String[0]);
    }

    @Test public void deviceEnrollment() throws Exception {
        io.github.mymayankyadav.lemma.gateway.keys.LifeDeviceEnrollmentTest.main(new String[0]);
    }
}
