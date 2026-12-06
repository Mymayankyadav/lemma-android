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
import java.util.Map;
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
        LocalDate day = epoch == null ? null : consent.pendingDay(epoch);
        if (day == null || !day.isBefore(LocalDate.now())) {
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
        ZoneId zone = clock.getZone();
        LocalDate today = LocalDate.now(clock);
        LocalDate day = consent.pendingDay(epoch);
        LocalDate firstUploadDay = HealthHost.firstUploadDay(LocalDate.now(clock.withZone(ZoneOffset.UTC)));
        if (day != null && day.isBefore(firstUploadDay)) {
            if (!consent.advance(epoch, day, firstUploadDay)) return epoch.equals(consent.backgroundEpoch());
            day = firstUploadDay;
        }
        for (int sent = 0; sent < DAYS_PER_RUN && day != null && day.isBefore(today); sent++) {
            HealthSync.Result result = sync.sync(owner, day, today, zone, true);
            if (result != HealthSync.Result.SYNCED && result != HealthSync.Result.SKIPPED_DATE) {
                return result == HealthSync.Result.RETRY;
            }
            LocalDate nextDay = day.plusDays(1);
            if (!consent.advance(epoch, day, nextDay)) return epoch.equals(consent.backgroundEpoch());
            day = nextDay;
        }
        return day != null && day.isBefore(today) && epoch.equals(consent.backgroundEpoch());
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
