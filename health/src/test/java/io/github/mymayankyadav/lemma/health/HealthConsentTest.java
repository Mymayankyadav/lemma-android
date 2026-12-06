package io.github.mymayankyadav.lemma.health;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.time.LocalDate;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.junit.Test;

public final class HealthConsentTest {
    @Test public void anotherAccountTurningHealthOffDoesNotRemoveTheSharedBackgroundOptIn() {
        SharedPreferences preferences = preferences();
        HealthConsent first = new HealthConsent(preferences, "first-owner");
        HealthConsent second = new HealthConsent(preferences, "second-owner");
        first.setEnabled(true);
        second.setEnabled(true);
        assertFalse(HealthConsent.hasAnyBackgroundOptIn(preferences));

        first.setBackground(true);
        second.setBackground(true);
        String firstEpoch = first.backgroundEpoch();
        LocalDate firstDay = first.pendingDay(firstEpoch);
        second.setEnabled(false);

        assertFalse(second.background());
        assertTrue(HealthConsent.hasAnyBackgroundOptIn(preferences));
        assertEquals(firstEpoch, first.backgroundEpoch());
        assertEquals(firstDay, first.pendingDay(firstEpoch));

        first.setBackground(false);
        assertTrue(first.enabled());
        assertFalse(HealthConsent.hasAnyBackgroundOptIn(preferences));
    }

    @Test public void reenablingHealthInvalidatesTheOldForegroundConsentIncludingLegacyPreferences() {
        SharedPreferences prefs = preferences();
        prefs.edit().putBoolean("enabled.owner", true).apply();
        HealthConsent consent = new HealthConsent(prefs, "owner");
        String previous = consent.enabledEpoch();
        assertNotNull(previous);
        consent.setEnabled(false);
        assertNull(consent.enabledEpoch());
        consent.setEnabled(true);
        assertNotNull(consent.enabledEpoch());
        assertNotEquals(previous, consent.enabledEpoch());
    }

    @Test public void movesExpiredCursorWithoutAcknowledgingWorkFromAnotherConsent() {
        HealthConsent consent = new HealthConsent(preferences(), "owner");
        consent.setEnabled(true);
        consent.setBackground(true);
        String epoch = consent.backgroundEpoch();
        LocalDate previous = consent.pendingDay(epoch);
        LocalDate oldest = HealthHost.firstUploadDay(previous.plusDays(37));
        assertTrue(consent.advance(epoch, previous, oldest));
        assertEquals(oldest, consent.pendingDay(epoch));
        assertFalse(consent.advance(epoch, previous, oldest.plusDays(1)));

        consent.setBackground(false);
        consent.setBackground(true);
        assertFalse(consent.advance(epoch, oldest, oldest.plusDays(1)));
        assertNotEquals(oldest, consent.pendingDay(consent.backgroundEpoch()));
    }

    @Test public void acknowledgedDaysPersistWithTheCursorAndExpireAtTheUtcWriterBoundary() {
        SharedPreferences preferences = preferences();
        HealthConsent consent = new HealthConsent(preferences, "owner");
        consent.setEnabled(true);
        consent.setBackground(true);
        String epoch = consent.backgroundEpoch();
        LocalDate day = consent.pendingDay(epoch);
        assertTrue(consent.acknowledgedDays(epoch, day).isEmpty());
        assertFalse(consent.advance("stale", day, day.plusDays(1), ZoneOffset.UTC));
        assertTrue(consent.advance(epoch, day, day.plusDays(1), ZoneOffset.UTC));

        HealthConsent restored = new HealthConsent(preferences, "owner");
        assertEquals(day.plusDays(1), restored.pendingDay(epoch));
        assertEquals(Map.of(day, ZoneOffset.UTC), restored.acknowledgedDays(epoch, day.plusDays(30)));
        assertTrue(restored.acknowledgedDays(epoch, day.plusDays(31)).isEmpty());
        assertFalse(preferences.getAll().keySet().stream().anyMatch(key -> key.startsWith("acknowledgedZone.")));
        assertFalse(preferences.getAll().keySet().stream().anyMatch(key -> key.startsWith("dayZone.")));
    }

    @Test public void backgroundResetPreservesDayBoundariesWhileHealthResetClearsOnlyThatOwner() {
        SharedPreferences preferences = preferences();
        HealthConsent first = new HealthConsent(preferences, "owner");
        HealthConsent second = new HealthConsent(preferences, "owner:child");
        first.setEnabled(true);
        second.setEnabled(true);
        first.setBackground(true);
        second.setBackground(true);
        String firstEpoch = first.backgroundEpoch();
        String secondEpoch = second.backgroundEpoch();
        LocalDate day = first.pendingDay(firstEpoch);
        assertTrue(first.advance(firstEpoch, day, day.plusDays(1), ZoneOffset.UTC));
        assertTrue(second.advance(secondEpoch, day, day.plusDays(1), ZoneOffset.ofHours(1)));
        // Simulate an older installation whose acknowledged journal predates reservations.
        preferences.edit().remove("dayZone.5:owner:" + day).apply();

        first.setBackground(false);
        assertTrue(first.acknowledgedDays(firstEpoch, day.plusDays(1)).isEmpty());
        assertEquals(Map.of(day, ZoneOffset.ofHours(1)), second.acknowledgedDays(secondEpoch, day.plusDays(1)));
        Clock moved = Clock.fixed(day.plusDays(1).atTime(12, 0).toInstant(ZoneOffset.UTC), ZoneOffset.ofHours(2));
        assertNull(first.backgroundDayZone(firstEpoch, day, moved));
        assertEquals(ZoneOffset.UTC, first.dayZone(first.enabledEpoch(), day, moved));
        first.setBackground(true);
        assertTrue(first.acknowledgedDays(first.backgroundEpoch(), day.plusDays(1)).isEmpty());
        assertEquals(ZoneOffset.UTC, first.backgroundDayZone(first.backgroundEpoch(), day, moved));
        assertFalse(first.advance(firstEpoch, day, day.plusDays(1), ZoneOffset.UTC));
        second.setEnabled(false);
        assertTrue(second.acknowledgedDays(secondEpoch, day.plusDays(1)).isEmpty());
        assertFalse(preferences.getAll().keySet().stream().anyMatch(key -> key.startsWith("acknowledgedZone.")));
        first.setEnabled(false);
        assertFalse(preferences.getAll().keySet().stream().anyMatch(key -> key.startsWith("dayZone.")));
    }

    static SharedPreferences preferences() {
        return preferences(() -> true);
    }

    static SharedPreferences preferences(BooleanSupplier commitAvailable) {
        Map<String, Object> values = new HashMap<>();
        return (SharedPreferences) Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),
            new Class<?>[]{SharedPreferences.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getAll" -> new HashMap<>(values);
                case "getBoolean", "getString" -> values.getOrDefault(args[0], args[1]);
                case "edit" -> editor(values, commitAvailable);
                default -> throw new AssertionError(method.getName());
            });
    }

    private static SharedPreferences.Editor editor(Map<String, Object> values, BooleanSupplier commitAvailable) {
        Map<String, Object> pending = new HashMap<>(values);
        return (SharedPreferences.Editor) Proxy.newProxyInstance(SharedPreferences.Editor.class.getClassLoader(),
            new Class<?>[]{SharedPreferences.Editor.class}, (proxy, method, args) -> switch (method.getName()) {
                case "putBoolean", "putString" -> {
                    pending.put((String) args[0], args[1]);
                    yield proxy;
                }
                case "remove" -> {
                    pending.remove(args[0]);
                    yield proxy;
                }
                case "apply", "commit" -> {
                    values.clear();
                    values.putAll(pending);
                    yield "commit".equals(method.getName()) ? commitAvailable.getAsBoolean() : null;
                }
                default -> throw new AssertionError(method.getName());
            });
    }
}
