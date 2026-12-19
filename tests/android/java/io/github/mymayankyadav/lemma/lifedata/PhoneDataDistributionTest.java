package io.github.mymayankyadav.lemma.lifedata;

import static org.junit.Assert.*;

import io.github.mymayankyadav.lemma.BuildConfig;
import org.junit.Test;

public final class PhoneDataDistributionTest {
    @Test public void onlyCanaryContainsTheModulesAndTheirApplicationHost() throws Exception {
        String[] classes = {
            "io.github.mymayankyadav.lemma.health.HealthHost",
            "io.github.mymayankyadav.lemma.usage.UsageHost",
            "io.github.mymayankyadav.lemma.mail.MailHost",
            "io.github.mymayankyadav.lemma.lifedata.DeviceMeasures",
            "io.github.mymayankyadav.lemma.lifedata.CanaryDeviceMeasures",
            "io.github.mymayankyadav.lemma.lifedata.CanaryLemmaApplication"};
        for (String name : classes) {
            if ("canary".equals(BuildConfig.FLAVOR)) assertNotNull(Class.forName(name));
            else assertThrows(ClassNotFoundException.class, () -> Class.forName(name));
        }
    }
}
