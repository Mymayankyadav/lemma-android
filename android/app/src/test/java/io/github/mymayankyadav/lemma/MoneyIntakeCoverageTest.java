package io.github.mymayankyadav.lemma;

import static org.junit.Assert.*;

import java.util.HashMap;
import java.util.Map;
import org.junit.Test;

public final class MoneyIntakeCoverageTest {
    private static final class FixtureStore implements MoneyIntakeCoverage.Store {
        final Map<String, MoneyIntakeCoverage.Marker> markers = new HashMap<>();
        boolean readFails;
        boolean commitFails;

        @Override public MoneyIntakeCoverage.Marker read(String owner) {
            if (readFails) throw new IllegalStateException("Synthetic read failure");
            return markers.get(owner);
        }

        @Override public boolean write(String owner, MoneyIntakeCoverage.Marker marker) {
            if (marker == null) markers.remove(owner);
            else markers.put(owner, marker);
            return !commitFails;
        }
    }

    @Test public void coverageSurvivesReturningToTheSameOwnerAndRequiresTheirReconciliation() {
        FixtureStore store = new FixtureStore();
        MoneyIntakeCoverage before = new MoneyIntakeCoverage();
        assertTrue(before.mark(store, "first-owner", MoneyIntakeQueue.OVERFLOW, true));
        assertTrue(before.mark(store, "first-owner", MoneyIntakeQueue.CONSENT_LOSS, true));
        String original = before.get(store, "first-owner").revision;
        assertNull(before.get(store, "other-owner").revision);
        assertTrue(before.mark(store, "other-owner", MoneyIntakeQueue.STORAGE_ERROR, true));

        MoneyIntakeCoverage restored = new MoneyIntakeCoverage();
        assertFalse(restored.reconcile(store, "other-owner", original));
        assertEquals(MoneyIntakeQueue.STORAGE_ERROR, restored.get(store, "other-owner").issues);
        assertEquals(MoneyIntakeQueue.OVERFLOW | MoneyIntakeQueue.CONSENT_LOSS, restored.get(store, "first-owner").issues);
        assertEquals(original, restored.get(store, "first-owner").revision);
        assertTrue(restored.reconcile(store, "first-owner", original));
        assertNull(restored.get(store, "first-owner").revision);
        assertEquals(MoneyIntakeQueue.STORAGE_ERROR, restored.get(store, "other-owner").issues);
    }

    @Test public void anotherGapInvalidatesTheMarkerThatTheOwnerReviewed() {
        FixtureStore store = new FixtureStore();
        MoneyIntakeCoverage coverage = new MoneyIntakeCoverage();
        coverage.mark(store, "owner", MoneyIntakeQueue.OVERFLOW, true);
        String reviewed = coverage.get(store, "owner").revision;
        assertFalse(coverage.mark(store, "owner", MoneyIntakeQueue.OVERFLOW, false));
        assertEquals(reviewed, coverage.get(store, "owner").revision);
        assertTrue(coverage.mark(store, "owner", MoneyIntakeQueue.OVERFLOW, true));
        assertFalse(coverage.reconcile(store, "owner", reviewed));
        assertTrue(coverage.get(store, "owner").has(MoneyIntakeQueue.OVERFLOW));
    }

    @Test public void unreadableMetadataAndFailedReconciliationKeepCoverageVisible() {
        FixtureStore store = new FixtureStore();
        MoneyIntakeCoverage coverage = new MoneyIntakeCoverage();
        store.readFails = true;
        MoneyIntakeCoverage.Marker first = coverage.get(store, "owner");
        assertEquals(MoneyIntakeQueue.STORAGE_ERROR, first.issues);
        assertNotNull(first.revision);
        store.readFails = false;
        store.commitFails = true;
        assertFalse(coverage.reconcile(store, "owner", first.revision));
        assertEquals(first, coverage.get(store, "owner"));
        assertNull(coverage.get(store, "other-owner").revision);
        store.commitFails = false;
        assertTrue(coverage.reconcile(store, "owner", first.revision));
        assertNull(coverage.get(store, "owner").revision);
    }

    @Test public void forgettingADeletedOwnerLeavesOtherCoverageMarkersIntact() {
        FixtureStore store = new FixtureStore();
        MoneyIntakeCoverage coverage = new MoneyIntakeCoverage();
        coverage.mark(store, "deleted", MoneyIntakeQueue.EXPIRED, true);
        coverage.mark(store, "kept", MoneyIntakeQueue.OVERFLOW, true);
        assertTrue(coverage.forget(store, "deleted"));
        assertNull(coverage.get(store, "deleted").revision);
        assertTrue(coverage.get(store, "kept").has(MoneyIntakeQueue.OVERFLOW));
    }
}
