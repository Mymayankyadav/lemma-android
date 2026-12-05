package io.github.mymayankyadav.lemma.health;

import android.content.Context;
import androidx.health.connect.client.HealthConnectClient;
import androidx.health.connect.client.HealthConnectFeatures;
import androidx.health.connect.client.aggregate.AggregateMetric;
import androidx.health.connect.client.aggregate.AggregationResult;
import androidx.health.connect.client.permission.HealthPermission;
import androidx.health.connect.client.records.ExerciseSessionRecord;
import androidx.health.connect.client.records.SleepSessionRecord;
import androidx.health.connect.client.records.StepsRecord;
import androidx.health.connect.client.request.AggregateRequest;
import androidx.health.connect.client.time.TimeRangeFilter;
import java.io.IOException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import kotlin.ResultKt;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.CoroutineContext;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlin.coroutines.intrinsics.IntrinsicsKt;

/** Health Connect deduplicates sources and returns only the three requested aggregate metrics. */
final class HealthConnectSource implements HealthSync.Source {
    static final Set<String> BASIC = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "android.permission.health.READ_STEPS", "android.permission.health.READ_SLEEP",
        "android.permission.health.READ_EXERCISE")));
    static final String BACKGROUND = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND;
    static final String HISTORY = HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY;
    static final int BACKGROUND_FEATURE = HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND;
    static final int HISTORY_FEATURE = HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY;

    private final Context context;

    HealthConnectSource(Context context) {
        this.context = context.getApplicationContext();
    }

    boolean available() {
        return HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE;
    }

    boolean supports(int feature) {
        try {
            return available() && supports(HealthConnectClient.getOrCreate(context), feature);
        } catch (IllegalStateException serviceChanged) {
            return false;
        }
    }

    @Override
    public HealthSync.Access access() throws IOException, InterruptedException {
        if (!available()) return new HealthSync.Access(false, false, false, false);
        try {
            HealthConnectClient client = HealthConnectClient.getOrCreate(context);
            Set<String> granted = await(client.getPermissionController()::getGrantedPermissions);
            return new HealthSync.Access(true, granted.containsAll(BASIC),
                supports(client, BACKGROUND_FEATURE) && granted.contains(BACKGROUND),
                supports(client, HISTORY_FEATURE) && granted.contains(HISTORY));
        } catch (IllegalStateException serviceChanged) {
            throw new IOException(serviceChanged);
        }
    }

    @Override
    public HealthSync.Totals aggregate(Instant start, Instant end)
        throws IOException, InterruptedException {
        Set<AggregateMetric<?>> metrics = new HashSet<>(Arrays.asList(StepsRecord.COUNT_TOTAL,
            SleepSessionRecord.SLEEP_DURATION_TOTAL, ExerciseSessionRecord.EXERCISE_DURATION_TOTAL));
        AggregateRequest request = new AggregateRequest(metrics, TimeRangeFilter.between(start, end),
            Collections.emptySet());
        try {
            HealthConnectClient client = HealthConnectClient.getOrCreate(context);
            AggregationResult values = await(continuation -> client.aggregate(request, continuation));
            return new HealthSync.Totals(values.get(StepsRecord.COUNT_TOTAL),
                values.get(SleepSessionRecord.SLEEP_DURATION_TOTAL),
                values.get(ExerciseSessionRecord.EXERCISE_DURATION_TOTAL));
        } catch (IllegalStateException serviceChanged) {
            throw new IOException(serviceChanged);
        }
    }

    private static boolean supports(HealthConnectClient client, int feature) {
        return client.getFeatures().getFeatureStatus(feature) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE;
    }

    @FunctionalInterface
    private interface SuspendCall<T> {
        Object invoke(Continuation<T> continuation);
    }

    // The AndroidX API is a Kotlin suspend API. Only the sync worker waits for the result.
    @SuppressWarnings("unchecked")
    private static <T> T await(SuspendCall<T> call) throws IOException, InterruptedException {
        CompletableFuture<T> result = new CompletableFuture<>();
        Object immediate = call.invoke(new Continuation<T>() {
            @Override public CoroutineContext getContext() {
                return EmptyCoroutineContext.INSTANCE;
            }

            @Override public void resumeWith(Object value) {
                try {
                    ResultKt.throwOnFailure(value);
                    result.complete((T) value);
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                }
            }
        });
        if (immediate != IntrinsicsKt.getCOROUTINE_SUSPENDED()) return (T) immediate;
        try {
            return result.get(30, TimeUnit.SECONDS);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof SecurityException denied) throw denied;
            if (failure.getCause() instanceof Error error) throw error;
            throw new IOException(failure.getCause());
        } catch (TimeoutException timeout) {
            throw new IOException(timeout);
        }
    }
}
