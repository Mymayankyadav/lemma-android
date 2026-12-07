package io.github.mymayankyadav.lemma;

import static org.junit.Assert.*;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway;
import io.github.mymayankyadav.lemma.gateway.LifePush;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/** Exercises the shipping receiver's dispatch boundary with valid, same-owner payloads. */
public final class LifeMessagingIsolationTest {
    private static final UUID OWNER = UUID.fromString("c450bb9f-85a9-4357-a5c4-34e65db7aee8");
    private static final Map<String, String> TIMER = Map.of("type", "timer", "op", "clear", "entryId", "fixture",
            "version", "1", "revision", "1", "ownerId", OWNER.toString());
    private static final Map<String, String> NOTICE = Map.of("type", "notice", "id", "1", "title", "Fixture review",
            "body", "Review fixture", "url", "#/review", "ownerId", OWNER.toString());

    @Test public void canaryReceivesLifeWithoutDispatchingTimersOrReminders() {
        var life = new ArrayList<String>();
        var legacy = new ArrayList<Map<String, String>>();
        assertEquals(PushMessage.Kind.CLEAR, PushMessage.parse(TIMER).kind);
        assertEquals(PushMessage.Kind.NOTICE, PushMessage.parse(NOTICE).kind);
        assertTrue(PushMessage.isForOwner(TIMER, OWNER.toString()));
        assertTrue(PushMessage.isForOwner(NOTICE, OWNER.toString()));
        for (String kind : List.of("access_request", "drive_request", "command_pending", "stop")) {
            var data = Map.of("kind", kind, "request_id", UUID.randomUUID().toString(),
                    "owner_id", OWNER.toString(), "epoch", "7");
            assertNotNull(LifePush.parse(data, OWNER));
            LemmaMessagingService.dispatch(data, false, payload -> {
                boolean consumed = AndroidLifeGateway.onMessage(payload);
                if (consumed) life.add(payload.get("kind"));
                return consumed;
            }, legacy::add);
        }
        LemmaMessagingService.dispatch(TIMER, false, AndroidLifeGateway::onMessage, legacy::add);
        LemmaMessagingService.dispatch(NOTICE, false, AndroidLifeGateway::onMessage, legacy::add);
        assertEquals(List.of("access_request", "drive_request", "command_pending", "stop"), life);
        assertTrue("Canary reached timer/reminder handling through its Life token", legacy.isEmpty());
    }

    @Test public void communityKeepsItsLegacyTimerAndReminderDelivery() {
        var delivered = new ArrayList<PushMessage.Kind>();
        for (var data : List.of(TIMER, NOTICE)) {
            LemmaMessagingService.dispatch(data, true, ignored -> false,
                    payload -> delivered.add(PushMessage.parse(payload).kind));
        }
        assertEquals(List.of(PushMessage.Kind.CLEAR, PushMessage.Kind.NOTICE), delivered);
    }

    @Test public void disabledTimerDistributionNeverStoresItsLifeTokenAsATimerToken() {
        var saved = new ArrayList<String>();
        var refreshes = new AtomicInteger();
        LemmaMessagingService.dispatchToken("life-token", false, saved::add, refreshes::incrementAndGet);
        assertTrue(saved.isEmpty());
        assertEquals(1, refreshes.get());
        LemmaMessagingService.dispatchToken("community-token", true, saved::add, refreshes::incrementAndGet);
        assertEquals(List.of("community-token"), saved);
        assertEquals(2, refreshes.get());
    }
}
