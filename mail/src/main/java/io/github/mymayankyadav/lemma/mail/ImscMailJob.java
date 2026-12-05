package io.github.mymayankyadav.lemma.mail;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public final class ImscMailJob extends JobService {
    private static final int PERIODIC = 0x4c4d49;
    private static final int ON_OPEN = 0x4c4d4f;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Map<Integer, Running> running = new HashMap<>();

    /** Called by a signed-in host on app open. The local connection must already be enabled. */
    public static void onAppOpened(Context context) {
        schedule(context, PERIODIC);
        schedule(context, ON_OPEN);
    }

    static void schedulePeriodic(Context context) {
        schedule(context, PERIODIC);
    }

    private static void schedule(Context context, int id) {
        Connection connection = connected(context);
        if (connection == null) return;
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler == null || scheduler.getPendingJob(id) != null) return;
        JobInfo.Builder config = new JobInfo.Builder(id, new ComponentName(context, ImscMailJob.class))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
        if (id == PERIODIC) {
            config.setPeriodic(TimeUnit.HOURS.toMillis(4)).setPersisted(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                config.setRequiredNetwork(new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build());
            }
        }
        scheduler.schedule(config.build());
    }

    static void cancel(Context context) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler == null) return;
        scheduler.cancel(PERIODIC);
        scheduler.cancel(ON_OPEN);
    }

    @Override public boolean onStartJob(JobParameters params) {
        int id = params.getJobId();
        if (id != PERIODIC && id != ON_OPEN) return false;
        Connection connection = connected(this);
        if (connection == null || (id == PERIODIC && !wifi())) return false;
        Future<?> future = worker.submit(() -> {
            boolean retry = sync(connection, id);
            main.post(() -> {
                Running work = running.get(id);
                if (work == null || work.params() != params) return;
                running.remove(id);
                jobFinished(params, retry);
            });
        });
        running.put(id, new Running(params, future));
        return true;
    }

    private boolean sync(Connection connection, int id) {
        try {
            MailIndexSync sync = new MailIndexSync(connection.vault(), new ImapReadClient(connection.server()));
            MailIndexSync.Result result = sync.run(
                () -> connection.current() && (id == ON_OPEN || wifi()),
                row -> LifeMailIndex.upsert(connection.host().mailIndexSession(), connection.owner(), row,
                    Instant.now()), Instant.now());
            return result.status() == MailIndexSync.Status.RETRY;
        } catch (IOException | GeneralSecurityException unavailable) {
            return false;
        }
    }

    private boolean wifi() {
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        if (manager == null) return false;
        NetworkCapabilities network = manager.getNetworkCapabilities(manager.getActiveNetwork());
        return network != null && network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
    }

    @Override public boolean onStopJob(JobParameters params) {
        Running work = running.remove(params.getJobId());
        if (work == null) return false;
        work.future().cancel(true);
        return true;
    }

    @Override public void onDestroy() {
        running.clear();
        worker.shutdownNow();
        super.onDestroy();
    }

    private static Connection connected(Context context) {
        if (!(context.getApplicationContext() instanceof MailHost host)) return null;
        String owner = host.mailOwnerId();
        MailHost.Server server = host.imscServer();
        if (owner == null || owner.isEmpty() || server == null) return null;
        MailVault vault = new MailVault(context.getNoBackupFilesDir().toPath().resolve("imsc-mail"),
            owner, server, AndroidMailKey::get);
        return vault.hasAccount() ? new Connection(host, owner, server, vault) : null;
    }

    private record Connection(MailHost host, String owner, MailHost.Server server, MailVault vault) {
        boolean current() {
            return owner.equals(host.mailOwnerId()) && server.equals(host.imscServer());
        }
    }
    private record Running(JobParameters params, Future<?> future) {}
}
