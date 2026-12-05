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
        if (!consent.background()) return false;
        HealthSync sync = new HealthSync(host, new HealthConnectSource(this), consent::background);
        running = params;
        pending = worker.submit(() -> {
            ZoneId zone = ZoneId.systemDefault();
            LocalDate today = LocalDate.now(zone);
            HealthSync.Result result = sync.sync(owner, today.minusDays(1), today, zone, true);
            main.post(() -> {
                if (running != params) return;
                running = null;
                pending = null;
                jobFinished(params, result == HealthSync.Result.RETRY);
            });
        });
        return true;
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
