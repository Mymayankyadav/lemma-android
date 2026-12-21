package io.github.mymayankyadav.lemma.usage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public final class UsageConsentTest {
    @Test public void anotherAccountTurningScreenTimeOffDoesNotRemoveTheFirstAccountsSettings() {
        SharedPreferences preferences = preferences(new HashMap<>());
        UsageConsent first = new UsageConsent(preferences, "first-owner");
        UsageConsent second = new UsageConsent(preferences, "second-owner");
        LocalDate today = LocalDate.of(2026, 12, 6);
        assertFalse(first.enabled());
        first.setEnabled(true, today);
        UsageConsent.setCollectionOwner(preferences, "first-owner", today);
        second.setEnabled(true, today);
        first.setApps(Set.of("fixture.app"));
        String firstEpoch = first.epoch();

        second.setEnabled(false, today);

        assertFalse(second.enabled());
        assertTrue(first.enabled());
        assertEquals(firstEpoch, first.epoch());
        assertEquals(today, first.pendingDays(firstEpoch, first.apps()).nextDay());
        assertEquals(Set.of("fixture.app"), first.apps());
        assertTrue(second.apps().isEmpty());

        first.setEnabled(false, today);
        assertFalse(first.enabled());
    }

    @Test public void settingsCheckUsageAccessOnlyAfterOptInAndPreserveSelectedApps() {
        SharedPreferences preferences = preferences(new HashMap<>());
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
        assertFalse(settings.enabled());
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

    @Test public void onlyOneLocalDayVersionSurvivesUploadCorrectionAndLogout() {
        Map<String, Object> storage = new HashMap<>();
        SharedPreferences prefs = preferences(storage);
        UsageConsent consent = new UsageConsent(prefs, "fixture-owner");
        LocalDate day = LocalDate.of(2020, 1, 1);
        java.time.ZoneId zone = java.time.ZoneId.of("UTC");
        consent.setEnabled(true, day);
        consent.setApps(Set.of("fixture.app"));
        UsageConsent.setCollectionOwner(prefs, "fixture-owner", day);
        var access = new UsageSettings(consent, () -> true).appAccess("fixture.app");
        assertTrue(access.getAsBoolean());
        var ledger = consent.pendingDays(consent.epoch(), consent.apps());
        var rows = java.util.List.of(new UsageHost.Row(UsageHost.Dimension.APP, "fixture.app", 17));
        assertTrue(ledger.save(day, rows, "same-events", zone));
        AppTotals before = consent.totals("fixture.app", day, day.plusDays(1), zone);
        assertEquals(1020, before.seconds());
        assertTrue(ledger.acknowledge(day, day, rows));
        assertEquals(before, consent.totals("fixture.app", day, day.plusDays(1), zone));
        assertEquals(null, consent.totals("fixture.app", day, day.plusDays(1), java.time.ZoneId.of("Asia/Kolkata")));
        assertEquals(null, consent.totals("another.app", day, day.plusDays(1), zone));
        var correction = java.util.List.of(new UsageHost.Row(UsageHost.Dimension.APP, "fixture.app", 11));
        assertTrue(ledger.save(day, correction, "same-events", zone));
        assertTrue(ledger.save(day, correction, "same-events", zone));
        assertEquals(660, consent.totals("fixture.app", day, day.plusDays(1), zone).seconds());
        consent.setApps(Set.of());
        assertEquals(null, consent.totals("fixture.app", day, day.plusDays(1), zone));
        assertFalse(access.getAsBoolean());
        UsageConsent.setCollectionOwner(prefs, "other-owner", day);
        consent.setApps(Set.of("fixture.app"));
        assertFalse(access.getAsBoolean());
        assertFalse(storage.keySet().stream().anyMatch(key -> key.startsWith("zone.")));
        assertEquals(null, consent.totals("fixture.app", day, day.plusDays(1), zone));
    }

    static SharedPreferences preferences(Map<String, Object> values) {
        return (SharedPreferences) Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),
            new Class<?>[]{SharedPreferences.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getAll" -> new HashMap<>(values);
                case "getString", "getStringSet" -> values.getOrDefault(args[0], args[1]);
                case "edit" -> editor(values);
                default -> throw new AssertionError(method.getName());
            });
    }

    private static SharedPreferences.Editor editor(Map<String, Object> values) {
        Map<String, Object> pending = new HashMap<>();
        Set<Object> removed = new HashSet<>();
        return (SharedPreferences.Editor) Proxy.newProxyInstance(SharedPreferences.Editor.class.getClassLoader(),
            new Class<?>[]{SharedPreferences.Editor.class}, (proxy, method, args) -> switch (method.getName()) {
                case "putString", "putStringSet" -> {
                    pending.put((String) args[0], args[1]);
                    removed.remove(args[0]);
                    yield proxy;
                }
                case "remove" -> {
                    pending.remove(args[0]);
                    removed.add(args[0]);
                    yield proxy;
                }
                case "apply", "commit" -> {
                    removed.forEach(values::remove);
                    values.putAll(pending);
                    yield method.getName().equals("commit") ? true : null;
                }
                default -> throw new AssertionError(method.getName());
            });
    }
}
