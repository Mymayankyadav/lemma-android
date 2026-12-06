package io.github.mymayankyadav.lemma.lifedata;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class CanaryPhoneDataActivityTest {
    @Test public void settingsOpenOnlyForTheStillCurrentDisplayedOwner() {
        assertTrue(CanaryPhoneDataActivity.canOpenSettings("owner-a", "owner-a"));
        assertFalse(CanaryPhoneDataActivity.canOpenSettings("owner-a", "owner-b"));
        assertFalse(CanaryPhoneDataActivity.canOpenSettings("owner-a", null));
        assertFalse(CanaryPhoneDataActivity.canOpenSettings(null, "owner-a"));
        assertFalse(CanaryPhoneDataActivity.canOpenSettings(null, null));
    }
}
