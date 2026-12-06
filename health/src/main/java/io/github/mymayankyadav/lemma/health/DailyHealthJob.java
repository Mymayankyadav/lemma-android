package io.github.mymayankyadav.lemma.health;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public final class DailyHealthJob extends JobService {
    private static final int ID = 0x4c484c;
    private static final int CATCH_UP_ID = 0x4c484d;
    private static final int DAYS_PER_RUN = 7;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Map<Integer, Run> pending = new HashMap<>();

    private static final class Run {
        Future<?> future;
    }

    static boolean schedule(Context context) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler == null) return false;
        if (scheduler.getPendingJob(ID) != null) return true;
        return scheduler.schedule(new JobInfo.Builder(ID, new ComponentName(context, DailyHealthJob.class))
            .setPersisted(true)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(TimeUnit.DAYS.toMillis(1))
            .build()) == JobScheduler.RESULT_SUCCESS;
    }

    static void cancel(Context context) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler == null) return;
        scheduler.cancel(ID);
        scheduler.cancel(CATCH_UP_ID);
    }

    public static void restore(Context context) {
        if (HealthConsent.hasAnyBackgroundOptIn(context)) schedule(context);
        else cancel(context);
        onSessionChanged(context);
    }

    /** A refreshed owner session can complete pending work that the periodic job skipped. */
    public static void onSessionChanged(Context context) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler == null || !(context.getApplicationContext() instanceof HealthHost host)) return;
        String owner = host.healthOwnerId();
        if (owner == null || owner.isEmpty()) {
            scheduler.cancel(CATCH_UP_ID);
            return;
        }
        HealthConsent consent = new HealthConsent(context, owner);
        String epoch = consent.backgroundEpoch();
        if (!hasWork(consent, epoch, Clock.systemDefaultZone())) {
            scheduler.cancel(CATCH_UP_ID);
            return;
        }
        schedule(context);
        if (scheduler.getPendingJob(CATCH_UP_ID) == null) {
            scheduler.schedule(new JobInfo.Builder(CATCH_UP_ID, new ComponentName(context, DailyHealthJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .build());
        }
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        if (!(getApplication() instanceof HealthHost host)) return false;
        String owner = host.healthOwnerId();
        if (owner == null || owner.isEmpty()) return false;
        HealthConsent consent = new HealthConsent(this, owner);
        String epoch = consent.backgroundEpoch();
        if (epoch == null) return false;
        HealthSync sync = new HealthSync(host, new HealthConnectSource(this),
            () -> epoch.equals(consent.backgroundEpoch()));
        int id = params.getJobId();
        Run run = new Run();
        Run previous = pending.put(id, run);
        if (previous != null) previous.future.cancel(true);
        run.future = worker.submit(() -> {
            boolean retry = syncPendingDays(owner, epoch, consent, sync, Clock.systemDefaultZone());
            main.post(() -> {
                if (pending.remove(id, run)) jobFinished(params, retry);
            });
        });
        return true;
    }

    static boolean syncPendingDays(String owner, String epoch, HealthConsent consent, HealthSync sync, Clock clock) {
        LocalDate day = consent.pendingDay(epoch);
        LocalDate utcToday = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        LocalDate firstUploadDay = HealthHost.firstUploadDay(utcToday);
        // Snapshot first: a newly acknowledged date does not need a duplicate read in this run.
        Map<LocalDate, ZoneId> acknowledged = consent.acknowledgedDays(epoch, utcToday);
        Set<LocalDate> processed = new HashSet<>();
        if (day != null && day.isBefore(firstUploadDay)) {
            if (!consent.advance(epoch, day, firstUploadDay)) return epoch.equals(consent.backgroundEpoch());
            day = firstUploadDay;
        }
        for (int sent = 0; sent < DAYS_PER_RUN && consent.backgroundDayComplete(epoch, day, clock); sent++) {
            if (!sync.isCurrent(owner)) return false;
            ZoneId zone = consent.backgroundDayZone(epoch, day, clock);
            if (zone == null) return sync.isCurrent(owner);
            HealthSync.Result result = sync.sync(owner, day, LocalDate.now(clock.withZone(zone)), zone, true);
            if (result != HealthSync.Result.SYNCED && result != HealthSync.Result.SKIPPED_DATE) {
                return result == HealthSync.Result.RETRY;
            }
            LocalDate nextDay = day.plusDays(1);
            ZoneId acknowledgedZone = result == HealthSync.Result.SYNCED ? zone : null;
            if (!consent.advance(epoch, day, nextDay, acknowledgedZone)) return epoch.equals(consent.backgroundEpoch());
            processed.add(day);
            day = nextDay;
        }
        // Providers can add sleep and other records after the first aggregate for a completed day.
        // Replacing the same owner/day row also safely retries a write whose receipt was lost.
        for (Map.Entry<LocalDate, ZoneId> entry : acknowledged.entrySet()) {
            if (processed.contains(entry.getKey())) continue;
            LocalDate savedToday = LocalDate.now(clock.withZone(entry.getValue()));
            if (!entry.getKey().isBefore(savedToday)) continue;
            HealthSync.Result result = sync.sync(owner, entry.getKey(), savedToday, entry.getValue(), true);
            if (result != HealthSync.Result.SYNCED && result != HealthSync.Result.SKIPPED_DATE) {
                return result == HealthSync.Result.RETRY;
            }
        }
        return consent.backgroundDayComplete(epoch, day, clock);
    }

    static boolean hasWork(HealthConsent consent, String epoch, Clock clock) {
        if (epoch == null) return false;
        LocalDate pendingDay = consent.pendingDay(epoch);
        if (consent.backgroundDayComplete(epoch, pendingDay, clock)) return true;
        LocalDate utcToday = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        return consent.acknowledgedDays(epoch, utcToday).entrySet().stream().anyMatch(entry ->
            entry.getKey().isBefore(LocalDate.now(clock.withZone(entry.getValue()))));
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        Run run = pending.remove(params.getJobId());
        if (run != null) run.future.cancel(true);
        return true;
    }

    @Override
    public void onDestroy() {
        pending.clear();
        worker.shutdownNow();
        super.onDestroy();
    }
}
