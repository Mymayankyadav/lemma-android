package io.github.mymayankyadav.lemma.health;

import static org.junit.Assert.assertEquals;

import androidx.health.connect.client.HealthConnectClient;
import androidx.health.connect.client.aggregate.AggregationResult;
import androidx.health.connect.client.records.ExerciseSessionRecord;
import androidx.health.connect.client.records.SleepSessionRecord;
import androidx.health.connect.client.records.StepsRecord;
import androidx.health.connect.client.request.AggregateRequest;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.junit.Test;

public final class HealthConnectSourceTest {
    @Test public void requestsTheThreeAndroidxMetricsForTheDayAndPreservesUnits() throws Exception {
        Instant start = Instant.parse("2026-03-08T05:00:00Z");
        Instant end = Instant.parse("2026-03-09T04:00:00Z");
        AggregationResult fixture = new AggregationResult(Map.of(
            StepsRecord.COUNT_TOTAL.getMetricKey(), 8432L,
            SleepSessionRecord.SLEEP_DURATION_TOTAL.getMetricKey(), Duration.ofMinutes(411).toMillis(),
            ExerciseSessionRecord.EXERCISE_DURATION_TOTAL.getMetricKey(), Duration.ofMinutes(36).toMillis()
        ), Map.of(), Set.of());
        HealthConnectClient client = (HealthConnectClient) Proxy.newProxyInstance(
            HealthConnectClient.class.getClassLoader(), new Class<?>[]{HealthConnectClient.class},
            (proxy, method, args) -> {
                assertEquals("aggregate", method.getName());
                AggregateRequest request = (AggregateRequest) args[0];
                assertEquals(Set.of(StepsRecord.COUNT_TOTAL, SleepSessionRecord.SLEEP_DURATION_TOTAL,
                    ExerciseSessionRecord.EXERCISE_DURATION_TOTAL), request.getMetrics$connect_client_release());
                assertEquals(start, request.getTimeRangeFilter$connect_client_release().getStartTime());
                assertEquals(end, request.getTimeRangeFilter$connect_client_release().getEndTime());
                return fixture;
            });
        HealthConnectSource source = new HealthConnectSource(() -> true, () -> client);
        assertEquals(new HealthSync.Totals(8432L, Duration.ofMinutes(411), Duration.ofMinutes(36)),
            source.aggregate(start, end));
    }
}
