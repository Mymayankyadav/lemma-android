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
import java.util.HashMap;
import java.util.Map;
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

    static SharedPreferences preferences() {
        Map<String, Object> values = new HashMap<>();
        return (SharedPreferences) Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),
            new Class<?>[]{SharedPreferences.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getAll" -> new HashMap<>(values);
                case "getBoolean", "getString" -> values.getOrDefault(args[0], args[1]);
                case "edit" -> editor(values);
                default -> throw new AssertionError(method.getName());
            });
    }

    private static SharedPreferences.Editor editor(Map<String, Object> values) {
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
                    yield "commit".equals(method.getName()) ? Boolean.TRUE : null;
                }
                default -> throw new AssertionError(method.getName());
            });
    }
}
