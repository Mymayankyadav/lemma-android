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
import org.junit.Test;

public final class UsageConsentTest {
    @Test public void anotherAccountTurningScreenTimeOffDoesNotRemoveTheSharedOptIn() {
        SharedPreferences preferences = preferences();
        UsageConsent first = new UsageConsent(preferences, "first-owner");
        UsageConsent second = new UsageConsent(preferences, "second-owner");
        LocalDate today = LocalDate.of(2026, 12, 6);
        assertFalse(first.hasAnyOptIn());
        first.setEnabled(true, today);
        second.setEnabled(true, today);
        first.setApps(Set.of("fixture.app"));
        String firstEpoch = first.epoch();

        second.setEnabled(false, today);

        assertFalse(second.enabled());
        assertTrue(second.hasAnyOptIn());
        assertEquals(firstEpoch, first.epoch());
        assertEquals(today.minusDays(1), first.cursor(firstEpoch).nextDay());

        first.setEnabled(false, today);
        assertFalse(first.hasAnyOptIn());
    }

    private static SharedPreferences preferences() {
        Map<String, Object> values = new HashMap<>();
        return (SharedPreferences) Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),
            new Class<?>[]{SharedPreferences.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getAll" -> new HashMap<>(values);
                case "getString" -> values.getOrDefault(args[0], args[1]);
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
