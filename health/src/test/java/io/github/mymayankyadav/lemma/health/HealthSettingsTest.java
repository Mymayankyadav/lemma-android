package io.github.mymayankyadav.lemma.health;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import androidx.health.connect.client.HealthConnectClient;
import androidx.health.connect.client.HealthConnectFeatures;
import androidx.health.connect.client.PermissionController;
import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
import org.junit.Test;

public final class HealthSettingsTest {
    private final HealthConsent consent = new HealthConsent(HealthConsentTest.preferences(), "owner");

    @Test public void offReportsProviderAvailabilityWithoutContactingItsPermissionController() throws Exception {
        HealthConnectSource source = new HealthConnectSource(() -> true, () -> {
            fail("Health Connect permissions are read only after the owner turns on Health");
            return null;
        });
        assertEquals(new HealthSettings.Status(true, false, List.of(), false, false),
            HealthSettings.status(consent, source));
    }

    @Test public void reportsOnlyOwnerConsentedAndProviderSupportedPermissions() throws Exception {
        consent.setEnabled(true);
        Set<String> grants = new HashSet<>(HealthConnectSource.BASIC);
        grants.add(HealthConnectSource.BACKGROUND);
        grants.add(HealthConnectSource.HISTORY);
        HealthConnectSource source = provider(grants,
            Set.of(HealthConnectSource.BACKGROUND_FEATURE, HealthConnectSource.HISTORY_FEATURE), () -> {});
        HealthSettings.Status status = HealthSettings.status(consent, source);
        assertEquals(List.of("sleep", "steps", "exercise"), status.types());
        assertFalse(status.background());
        assertTrue(status.history());

        consent.setBackground(true);
        assertTrue(HealthSettings.status(consent, source).background());
        HealthConnectSource unsupported = provider(grants, Set.of(), () -> {});
        HealthSettings.Status withoutOptional = HealthSettings.status(consent, unsupported);
        assertFalse(withoutOptional.background());
        assertFalse(withoutOptional.history());
    }

    @Test public void revocationAndOptOutDuringPermissionCheckNeverReportActiveAccess() throws Exception {
        consent.setEnabled(true);
        HealthConnectSource revoked = provider(Set.of(), Set.of(), () -> { throw new SecurityException(); });
        assertEquals(new HealthSettings.Status(true, true, List.of(), false, false),
            HealthSettings.status(consent, revoked));
        HealthConnectSource optedOut = provider(HealthConnectSource.BASIC, Set.of(), () -> consent.setEnabled(false));
        assertEquals(new HealthSettings.Status(true, false, List.of(), false, false),
            HealthSettings.status(consent, optedOut));
    }

    private static HealthConnectSource provider(Set<String> granted, Set<Integer> supported, Runnable onRead) {
        PermissionController permissions = new PermissionController() {
            @Override public Object getGrantedPermissions(Continuation<? super Set<String>> continuation) {
                onRead.run();
                return granted;
            }

            @Override public Object revokeAllPermissions(Continuation<? super Unit> continuation) {
                throw new AssertionError("Unexpected permission revoke");
            }
        };
        HealthConnectFeatures features = feature -> supported.contains(feature)
            ? HealthConnectFeatures.FEATURE_STATUS_AVAILABLE : HealthConnectFeatures.FEATURE_STATUS_UNAVAILABLE;
        HealthConnectClient client = (HealthConnectClient) Proxy.newProxyInstance(
            HealthConnectClient.class.getClassLoader(), new Class<?>[]{HealthConnectClient.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getPermissionController" -> permissions;
                case "getFeatures" -> features;
                default -> throw new AssertionError(method.getName());
            });
        return new HealthConnectSource(() -> true, () -> client);
    }
}
