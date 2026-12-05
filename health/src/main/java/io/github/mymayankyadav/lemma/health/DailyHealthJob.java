package io.github.mymayankyadav.lemma.health;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public final class DailyHealthJob extends JobService {
    private static final int ID = 0x4c484c;
    private static final int DAYS_PER_RUN = 7;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private JobParameters running;
    private Future<?> pending;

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
        if (scheduler != null) scheduler.cancel(ID);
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
        running = params;
        pending = worker.submit(() -> {
            boolean retry = syncPendingDays(owner, epoch, consent, sync);
            main.post(() -> {
                if (running != params) return;
                running = null;
                pending = null;
                jobFinished(params, retry);
            });
        });
        return true;
    }

    private boolean syncPendingDays(String owner, String epoch, HealthConsent consent, HealthSync sync) {
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = LocalDate.now(zone);
        LocalDate day = consent.pendingDay(epoch);
        for (int sent = 0; sent < DAYS_PER_RUN && day != null && day.isBefore(today); sent++) {
            HealthSync.Result result = sync.sync(owner, day, today, zone, true);
            if (result != HealthSync.Result.SYNCED && result != HealthSync.Result.SKIPPED_DATE) {
                return result == HealthSync.Result.RETRY;
            }
            if (!consent.acknowledge(epoch, day)) return epoch.equals(consent.backgroundEpoch());
            day = day.plusDays(1);
        }
        return day != null && day.isBefore(today) && epoch.equals(consent.backgroundEpoch());
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        running = null;
        if (pending != null) pending.cancel(true);
        pending = null;
        return true;
    }

    @Override
    public void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }
}
