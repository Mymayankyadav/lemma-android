package io.github.mymayankyadav.lemma.usage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public final class UsageConsentTest {
    @Test public void anotherAccountTurningScreenTimeOffDoesNotRemoveTheSharedOptIn() {
        SharedPreferences preferences = preferences();
        UsageConsent first = new UsageConsent(preferences, "first-owner");
        UsageConsent second = new UsageConsent(preferences, "second-owner");
        LocalDate today = LocalDate.of(2026, 12, 6);
        assertFalse(UsageConsent.hasAnyOptIn(preferences));
        first.setEnabled(true, today);
        second.setEnabled(true, today);
        first.setApps(Set.of("fixture.app"));
        String firstEpoch = first.epoch();

        second.setEnabled(false, today);

        assertFalse(second.enabled());
        assertTrue(UsageConsent.hasAnyOptIn(preferences));
        assertEquals(firstEpoch, first.epoch());
        assertEquals(today.minusDays(1), first.cursor(firstEpoch).nextDay());
        assertEquals(Set.of("fixture.app"), first.apps());
        assertTrue(second.apps().isEmpty());

        first.setEnabled(false, today);
        assertFalse(UsageConsent.hasAnyOptIn(preferences));
    }

    @Test public void settingsCheckUsageAccessOnlyAfterOptInAndPreserveSelectedApps() {
        SharedPreferences preferences = preferences();
        AtomicInteger checks = new AtomicInteger();
        AtomicBoolean granted = new AtomicBoolean();
        UsageSettings settings = new UsageSettings(new UsageConsent(preferences, "owner"), () -> {
            checks.incrementAndGet();
            return granted.get();
        });
        LocalDate today = LocalDate.of(2026, 12, 6);

        assertTrue(settings.setApps(Set.of("fixture.app")));
        assertFalse(settings.setApps(Set.of("https://example.test")));
        assertFalse(settings.access());
        assertFalse(UsageConsent.hasAnyOptIn(preferences));
        assertEquals(0, checks.get());

        settings.setEnabled(true, today);
        assertFalse(settings.access());
        assertEquals(1, checks.get());
        granted.set(true);
        assertTrue(settings.access());

        settings.setEnabled(false, today);
        assertFalse(settings.access());
        assertEquals(2, checks.get());
        assertEquals(Set.of("fixture.app"), settings.apps());
        settings.setEnabled(true, today);
        assertEquals(Set.of("fixture.app"), settings.apps());
    }

    private static SharedPreferences preferences() {
        Map<String, Object> values = new HashMap<>();
        return (SharedPreferences) Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),
            new Class<?>[]{SharedPreferences.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getAll" -> new HashMap<>(values);
                case "getString", "getStringSet" -> values.getOrDefault(args[0], args[1]);
                case "edit" -> editor(values);
                default -> throw new AssertionError(method.getName());
            });
    }

    private static SharedPreferences.Editor editor(Map<String, Object> values) {
        Map<String, Object> pending = new HashMap<>(values);
        return (SharedPreferences.Editor) Proxy.newProxyInstance(SharedPreferences.Editor.class.getClassLoader(),
            new Class<?>[]{SharedPreferences.Editor.class}, (proxy, method, args) -> switch (method.getName()) {
                case "putString", "putStringSet" -> {
                    pending.put((String) args[0], args[1]);
                    yield proxy;
                }
                case "remove" -> {
                    pending.remove(args[0]);
                    yield proxy;
                }
                case "apply" -> {
                    values.clear();
                    values.putAll(pending);
                    yield null;
                }
                default -> throw new AssertionError(method.getName());
            });
    }
}
