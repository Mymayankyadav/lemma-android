package io.github.mymayankyadav.lemma;

import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public final class MoneyIntakeQueueTest {
    private static class FixtureStore implements MoneyIntakeQueue.Store {
        JSONArray rows = new JSONArray();
        int issues;
        int writes;
        boolean unwritable;

        @Override public JSONArray read() throws Exception { return rows; }
        @Override public void write(JSONArray replacement) throws Exception {
            if (unwritable) throw new IllegalStateException("synthetic private storage error");
            writes++;
            rows = replacement;
        }
        @Override public void mark(int issue, boolean newGap) { issues |= issue; }
    }

    private static JSONObject observation(int sequence) throws Exception {
        return new JSONObject().put("id", "fixture-" + sequence).put("source", "sms")
            .put("at", 10_000L + sequence).put("bodyHash", "hash-" + sequence)
            .put("merchantText", "synthetic private fixture");
    }

    @Test public void overflowKeepsRecentAlertsAndReportsIncompleteCoverage() throws Exception {
        FixtureStore store = new FixtureStore();
        for (int index = 0; index < MoneyIntakeQueue.LIMIT; index++) {
            assertTrue(MoneyIntakeQueue.append(store, observation(index), 0, source -> true));
        }
        assertEquals(0, store.issues);
        assertFalse(MoneyIntakeQueue.append(store, observation(3), 0, source -> true));
        assertEquals(0, store.issues);
        assertTrue(MoneyIntakeQueue.append(store, observation(MoneyIntakeQueue.LIMIT), 0, source -> true));
        assertEquals(MoneyIntakeQueue.OVERFLOW, store.issues);
        assertEquals(MoneyIntakeQueue.LIMIT, store.rows.length());
        assertEquals("fixture-1", store.rows.getJSONObject(0).getString("id"));
        assertEquals("fixture-500", store.rows.getJSONObject(499).getString("id"));
        MoneyIntakeQueue.save(store, new JSONArray(), false);
        assertEquals(0, MoneyIntakeQueue.active(store, 0, source -> true, true).length());
        assertEquals(MoneyIntakeQueue.OVERFLOW, store.issues);
    }

    @Test public void damagedCiphertextReportsStorageErrorWithoutOverwritingTheQueue() throws Exception {
        SecretKey key = new SecretKeySpec(new byte[32], "AES");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        cipher.updateAAD(MoneyIntakeQueue.ownerTag("fixture-owner"));
        byte[] iv = cipher.getIV();
        byte[] ciphertext = cipher.doFinal(new JSONArray().put(observation(1)).toString().getBytes(StandardCharsets.UTF_8));
        assertEquals(1, MoneyIntakeQueue.decrypt(key, iv, ciphertext, "fixture-owner").length());
        assertThrows(Exception.class, () -> MoneyIntakeQueue.decrypt(key, iv, ciphertext, "another-owner"));
        ciphertext[ciphertext.length - 1] ^= 1;
        FixtureStore store = new FixtureStore() {
            @Override public JSONArray read() throws Exception {
                return MoneyIntakeQueue.decrypt(key, iv, ciphertext, "fixture-owner");
            }
        };
        assertThrows(MoneyIntakeQueue.Unavailable.class, () -> MoneyIntakeQueue.active(store, 0, source -> true, true));
        assertThrows(MoneyIntakeQueue.Unavailable.class, () -> MoneyIntakeQueue.append(store, observation(2), 0, source -> true));
        assertEquals(MoneyIntakeQueue.STORAGE_ERROR, store.issues);
        assertEquals(0, store.writes);
    }

    @Test public void unavailableWritesLeaveExistingAlertsAndExposeOnlyAGenericError() throws Exception {
        FixtureStore store = new FixtureStore();
        assertTrue(MoneyIntakeQueue.append(store, observation(1), 0, source -> true));
        store.unwritable = true;
        Exception error = assertThrows(MoneyIntakeQueue.Unavailable.class,
            () -> MoneyIntakeQueue.append(store, observation(2), 0, source -> true));
        assertEquals("Money alert storage is unavailable", error.getMessage());
        assertNull(error.getCause());
        assertEquals(MoneyIntakeQueue.STORAGE_ERROR, store.issues);
        assertEquals(1, store.rows.length());
        assertEquals("fixture-1", store.rows.getJSONObject(0).getString("id"));
        assertThrows(MoneyIntakeQueue.Unavailable.class, () -> MoneyIntakeQueue.save(store, new JSONArray(), false));
        assertEquals(1, store.rows.length());
    }

    @Test public void expiredUnacknowledgedAlertsLeaveAWarningAfterPruning() throws Exception {
        FixtureStore store = new FixtureStore();
        MoneyIntakeQueue.append(store, observation(1), 0, source -> true);
        assertEquals(0, MoneyIntakeQueue.active(store, 10_002, source -> true, true).length());
        assertEquals(0, store.rows.length());
        assertEquals(MoneyIntakeQueue.EXPIRED, store.issues);
    }

    private static FixtureStore pendingConsentStore() throws Exception {
        FixtureStore store = new FixtureStore() {
            @Override public void write(JSONArray replacement) throws Exception {
                assertEquals(MoneyIntakeQueue.CONSENT_LOSS, issues);
                super.write(replacement);
            }
        };
        store.rows.put(observation(1)).put(observation(2).put("source", "notification"));
        return store;
    }

    @Test public void disablingOneSourceMarksCoverageBeforeDiscardingOnlyItsAlerts() throws Exception {
        FixtureStore store = pendingConsentStore();
        MoneyIntakeQueue.updateConsent(store, 0, "notification"::equals, true);
        assertEquals(MoneyIntakeQueue.CONSENT_LOSS, store.issues);
        assertEquals(1, store.rows.length());
        assertEquals("fixture-2", store.rows.getJSONObject(0).getString("id"));
    }

    @Test public void disablingBothSourcesMarksCoverageBeforeDiscardingAllAlerts() throws Exception {
        FixtureStore store = pendingConsentStore();
        MoneyIntakeQueue.updateConsent(store, 0, source -> false, true);
        assertEquals(MoneyIntakeQueue.CONSENT_LOSS, store.issues);
        assertEquals(0, store.rows.length());
    }

    @Test public void disablingAnEmptyQueueKeepsCoverageComplete() {
        FixtureStore store = new FixtureStore();
        MoneyIntakeQueue.updateConsent(store, 0, source -> false, true);
        assertEquals(0, store.issues);
        assertEquals(0, store.rows.length());
    }

    @Test public void revokingConsentClearsTheQueueWhenItCannotBeRead() throws Exception {
        FixtureStore store = new FixtureStore() {
            @Override public JSONArray read() throws Exception {
                throw new IllegalStateException("Unusable fixture key");
            }
        };
        store.rows.put(observation(1));
        MoneyIntakeQueue.updateConsent(store, 0, "notification"::equals, true);
        assertEquals(MoneyIntakeQueue.CONSENT_LOSS | MoneyIntakeQueue.STORAGE_ERROR, store.issues);
        assertEquals(0, store.rows.length());
    }

    @Test public void revokingConsentClearsTheQueueWhenAllowedAlertsCannotBeResealed() throws Exception {
        FixtureStore store = new FixtureStore() {
            @Override public void write(JSONArray replacement) throws Exception {
                if (replacement.length() > 0) throw new IllegalStateException("Unusable fixture key");
                super.write(replacement);
            }
        };
        store.rows.put(observation(1)).put(observation(2).put("source", "notification"));
        MoneyIntakeQueue.updateConsent(store, 0, "notification"::equals, true);
        assertEquals(MoneyIntakeQueue.CONSENT_LOSS | MoneyIntakeQueue.STORAGE_ERROR, store.issues);
        assertEquals(0, store.rows.length());
    }
}
