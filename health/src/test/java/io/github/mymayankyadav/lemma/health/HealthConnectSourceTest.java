package io.github.mymayankyadav.lemma.health;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import androidx.health.connect.client.HealthConnectClient;
import androidx.health.connect.client.PermissionController;
import androidx.health.connect.client.aggregate.AggregationResult;
import androidx.health.connect.client.records.ExerciseSessionRecord;
import androidx.health.connect.client.records.SleepSessionRecord;
import androidx.health.connect.client.records.StepsRecord;
import androidx.health.connect.client.request.AggregateRequest;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import kotlin.ResultKt;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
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

    @Test public void checkedProviderFailureBeforeSuspendingRetriesWithoutUploading() {
        PermissionController permissions = new PermissionController() {
            @Override public Object getGrantedPermissions(Continuation<? super Set<String>> continuation) {
                // A Kotlin suspend call can throw a checked provider error without a Java throws clause.
                ResultKt.throwOnFailure(ResultKt.createFailure(new Exception("Provider disconnected")));
                throw new AssertionError("Expected a checked provider failure");
            }

            @Override public Object revokeAllPermissions(Continuation<? super Unit> continuation) {
                throw new AssertionError("Unexpected permission revoke");
            }
        };
        HealthConnectClient client = (HealthConnectClient) Proxy.newProxyInstance(
            HealthConnectClient.class.getClassLoader(), new Class<?>[]{HealthConnectClient.class},
            (proxy, method, args) -> {
                assertEquals("getPermissionController", method.getName());
                return permissions;
            });
        HealthHost host = new HealthHost() {
            @Override public String healthOwnerId() { return "owner-a"; }

            @Override public void upsertHealthDay(String ownerId, Day row) {
                fail("A failed permission check cannot upload a row");
            }
        };
        HealthConnectSource source = new HealthConnectSource(() -> true, () -> client);
        HealthSync sync = new HealthSync(host, source, () -> true);
        LocalDate day = LocalDate.of(2026, 3, 8);
        assertEquals(HealthSync.Result.RETRY,
            sync.sync("owner-a", day, day.plusDays(1), ZoneOffset.UTC, false));
    }
}
