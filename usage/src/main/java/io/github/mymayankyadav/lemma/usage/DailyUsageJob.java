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
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public final class DailyUsageJob extends JobService {
    private static final int DAILY_ID = 0x4c5553;
    private static final int CATCH_UP_ID = 0x4c5543;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Map<Integer, Pending> pending = new HashMap<>();

    private record Pending(JobParameters params, Future<?> work) {}

    static boolean schedule(Context context) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler == null) return false;
        if (scheduler.getPendingJob(DAILY_ID) != null) return true;
        return scheduler.schedule(job(context, DAILY_ID).setPersisted(true)
            .setPeriodic(TimeUnit.DAYS.toMillis(1))
            .build()) == JobScheduler.RESULT_SUCCESS;
    }

    static void scheduleCatchUp(Context context) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler != null && scheduler.getPendingJob(CATCH_UP_ID) == null) {
            scheduler.schedule(job(context, CATCH_UP_ID).build());
        }
    }

    private static JobInfo.Builder job(Context context, int id) {
        return new JobInfo.Builder(id, new ComponentName(context, DailyUsageJob.class))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
    }

    static void cancel(Context context) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler != null) {
            scheduler.cancel(DAILY_ID);
            scheduler.cancel(CATCH_UP_ID);
        }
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
        int id = params.getJobId();
        Future<?> work = worker.submit(() -> {
            ZoneId zone = ZoneId.systemDefault();
            UsageSync.Result result = sync.syncPendingDays(owner, LocalDate.now(zone), zone, included,
                consent.cursor(epoch));
            main.post(() -> {
                Pending running = pending.get(id);
                if (running == null || running.params() != params) return;
                pending.remove(id);
                jobFinished(params, result == UsageSync.Result.RETRY);
            });
        });
        pending.put(id, new Pending(params, work));
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        Pending stopped = pending.remove(params.getJobId());
        if (stopped != null) stopped.work().cancel(true);
        return true;
    }

    @Override public void onDestroy() {
        pending.clear();
        worker.shutdownNow();
        super.onDestroy();
    }
}
