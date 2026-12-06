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
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import kotlin.ResultKt;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.CoroutineContext;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlin.coroutines.intrinsics.IntrinsicsKt;

/** Health Connect deduplicates sources and returns only the three requested aggregate metrics. */
final class HealthConnectSource implements HealthSync.Source {
    static final String STEPS = "android.permission.health.READ_STEPS";
    static final String SLEEP = "android.permission.health.READ_SLEEP";
    static final String EXERCISE = "android.permission.health.READ_EXERCISE";
    static final Set<String> BASIC = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        STEPS, SLEEP, EXERCISE)));
    static final String BACKGROUND = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND;
    static final String HISTORY = HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY;
    static final int BACKGROUND_FEATURE = HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND;
    static final int HISTORY_FEATURE = HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY;

    record Permissions(boolean available, Set<String> granted, boolean background, boolean history) {}

    private final BooleanSupplier available;
    private final Supplier<HealthConnectClient> client;

    HealthConnectSource(Context context) {
        Context app = context.getApplicationContext();
        available = () -> HealthConnectClient.getSdkStatus(app) == HealthConnectClient.SDK_AVAILABLE;
        client = () -> HealthConnectClient.getOrCreate(app);
    }

    HealthConnectSource(BooleanSupplier available, Supplier<HealthConnectClient> client) {
        this.available = available;
        this.client = client;
    }

    boolean available() {
        return available.getAsBoolean();
    }

    boolean supports(int feature) {
        try {
            return available() && supports(client.get(), feature);
        } catch (IllegalStateException serviceChanged) {
            return false;
        }
    }

    @Override
    public HealthSync.Access access() throws IOException, InterruptedException {
        Permissions permissions = permissions();
        return new HealthSync.Access(permissions.available(), permissions.granted().containsAll(BASIC),
            permissions.background());
    }

    Permissions permissions() throws IOException, InterruptedException {
        if (!available()) return new Permissions(false, Collections.emptySet(), false, false);
        try {
            HealthConnectClient connect = client.get();
            Set<String> granted = await(connect.getPermissionController()::getGrantedPermissions);
            return new Permissions(true, granted,
                granted.contains(BACKGROUND) && supports(connect, BACKGROUND_FEATURE),
                granted.contains(HISTORY) && supports(connect, HISTORY_FEATURE));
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
            HealthConnectClient connect = client.get();
            AggregationResult values = await(continuation -> connect.aggregate(request, continuation));
            return decode(values);
        } catch (IllegalStateException serviceChanged) {
            throw new IOException(serviceChanged);
        }
    }

    private static HealthSync.Totals decode(AggregationResult values) {
        return new HealthSync.Totals(values.get(StepsRecord.COUNT_TOTAL),
            values.get(SleepSessionRecord.SLEEP_DURATION_TOTAL),
            values.get(ExerciseSessionRecord.EXERCISE_DURATION_TOTAL));
    }

    private static boolean supports(HealthConnectClient client, int feature) {
        return client.getFeatures().getFeatureStatus(feature) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE;
    }

    @FunctionalInterface
    private interface SuspendCall<T> {
        Object invoke(Continuation<T> continuation) throws Exception;
    }

    // The AndroidX API is a Kotlin suspend API. Only the sync worker waits for the result.
    @SuppressWarnings("unchecked")
    private static <T> T await(SuspendCall<T> call) throws IOException, InterruptedException {
        CompletableFuture<T> result = new CompletableFuture<>();
        Continuation<T> continuation = new Continuation<>() {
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
        };
        try {
            Object immediate = call.invoke(continuation);
            if (immediate != IntrinsicsKt.getCOROUTINE_SUSPENDED()) return (T) immediate;
            return result.get(30, TimeUnit.SECONDS);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof SecurityException denied) throw denied;
            if (failure.getCause() instanceof Error error) throw error;
            throw new IOException(failure.getCause());
        } catch (IOException | InterruptedException | RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            // A Kotlin suspend call can throw a checked transport failure before it suspends.
            throw new IOException(failure);
        }
    }
}
