package io.github.mymayankyadav.lemma.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

import io.github.mymayankyadav.lemma.browser.features.BrowserFeaturesKt;
import java.util.ArrayList;
import java.util.List;
import kotlin.Unit;
import org.junit.Test;

public final class A26FeatureLifetimeTest {
    @Test public void closesInReverseOrderOnceEvenAfterAFailure() throws Exception {
        var events = new ArrayList<String>();
        var failure = new IllegalStateException("media close");
        var attachment = BrowserFeaturesKt.attachInOrder(
                () -> () -> events.add("companion"),
                () -> () -> events.add("menu"),
                () -> () -> { events.add("media"); throw failure; });
        assertSame(failure, assertThrows(IllegalStateException.class, attachment::close));
        attachment.close();
        assertEquals(List.of("media", "menu", "companion"), events);
    }

    @Test public void partialInstallReleasesEarlierFeaturesAndPreservesTheInstallError() {
        var events = new ArrayList<String>();
        var failure = new IllegalStateException("menu install");
        var cleanup = new IllegalStateException("companion close");
        assertSame(failure, assertThrows(IllegalStateException.class, () -> BrowserFeaturesKt.attachInOrder(
                () -> () -> { events.add("companion"); throw cleanup; },
                () -> { throw failure; },
                () -> { throw new AssertionError("Media installed after menu failed"); })));
        assertEquals(List.of("companion"), events);
        assertSame(cleanup, failure.getSuppressed()[0]);
    }

    @Test public void abandonedAndRestoredPickerResultsNeverReachANewerRequest() {
        var calls = new ArrayList<String>();
        var picks = new BrowserFileRequests(BrowserFileRequests.FIRST);
        int first = picks.begin(uri -> { calls.add("first"); return Unit.INSTANCE; });
        assertNull(picks.begin(uri -> { calls.add("duplicate"); return Unit.INSTANCE; }));
        picks.abandon();
        int second = picks.begin(uri -> { calls.add("second"); return Unit.INSTANCE; });
        picks.deliver(first, null, 0);
        picks.deliver(second, null, 0);
        picks.deliver(second, null, 0);
        var restored = new BrowserFileRequests(picks.getNextCode());
        int third = restored.begin(uri -> { calls.add("restored"); return Unit.INSTANCE; });
        restored.deliver(second, null, 0);
        restored.deliver(third, null, 0);
        assertEquals(List.of("second", "restored"), calls);
    }
}
