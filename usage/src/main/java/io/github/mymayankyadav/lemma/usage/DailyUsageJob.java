package io.github.mymayankyadav.lemma.usage;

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
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public final class DailyUsageJob extends JobService {
    private static final int ID = 0x4c5553;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private JobParameters running;
    private Future<?> pending;

    static boolean schedule(Context context) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler == null) return false;
        if (scheduler.getPendingJob(ID) != null) return true;
        return scheduler.schedule(new JobInfo.Builder(ID, new ComponentName(context, DailyUsageJob.class))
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
        if (!UsageStatsSource.supported() || !(getApplication() instanceof UsageHost host)) return false;
        String owner = host.usageOwnerId();
        if (owner == null || owner.isEmpty()) return false;
        UsageConsent consent = new UsageConsent(this, owner);
        String epoch = consent.epoch();
        if (epoch == null) return false;
        Set<String> included = consent.apps();
        UsageSync sync = new UsageSync(host, new UsageStatsSource(this),
            () -> epoch.equals(consent.epoch()) && consent.apps().equals(included));
        running = params;
        pending = worker.submit(() -> {
            ZoneId zone = ZoneId.systemDefault();
            UsageSync.Result result = sync.syncPendingDays(owner, LocalDate.now(zone), zone, included,
                consent.cursor(epoch));
            main.post(() -> {
                if (running != params) return;
                running = null;
                pending = null;
                jobFinished(params, result == UsageSync.Result.RETRY);
            });
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        running = null;
        if (pending != null) pending.cancel(true);
        pending = null;
        return true;
    }

    @Override public void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }
}
