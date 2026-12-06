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
import java.nio.file.Files;
import java.nio.file.Path;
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
    private static final int CACHE_EXPIRY = 0x4c4d45;
    private static final long PERIOD = TimeUnit.HOURS.toMillis(4);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Map<Integer, Running> running = new HashMap<>();

    /** Restores persisted work when Android starts the process, including while signed out. */
    public static void restore(Context context) {
        scheduleCacheExpiry(context);
        schedulePeriodic(context);
    }

    /** Status for the active Lemma owner, without reading any saved login fields. */
    public static boolean isConnected(Context context) {
        return connected(context) != null;
    }

    /** Refreshes the enabled inbox and checks its cache when the host opens. */
    public static void onAppOpened(Context context) {
        restore(context);
        schedule(context, ON_OPEN);
    }

    static void schedulePeriodic(Context context) {
        schedule(context, PERIODIC);
    }

    static void scheduleCacheExpiry(Context context) {
        schedule(context, CACHE_EXPIRY);
    }

    private static synchronized void schedule(Context context, int id) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler == null || scheduler.getPendingJob(id) != null) return;
        Path cache = cachePath(context);
        try {
            if (id == PERIODIC ? !MailVault.hasAccounts(cache) : !Files.isDirectory(cache)) return;
        } catch (IOException unavailable) {
            return;
        }
        JobInfo.Builder config = new JobInfo.Builder(id, new ComponentName(context, ImscMailJob.class));
        if (id == ON_OPEN) config.setMinimumLatency(0);
        else config.setPeriodic(PERIOD).setPersisted(true);
        if (id == PERIODIC) {
            config.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                config.setRequiredNetwork(new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build());
            }
        }
        scheduler.schedule(config.build());
    }

    static synchronized void cancelIfUnused(Context context) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler == null) return;
        try {
            MailVault.runWhenNoAccounts(cachePath(context), () -> {
                scheduler.cancel(PERIODIC);
                scheduler.cancel(ON_OPEN);
            });
        } catch (IOException unavailable) {
            // Leave the jobs registered when a storage error prevents checking all logins.
        }
    }

    @Override public boolean onStartJob(JobParameters params) {
        int id = params.getJobId();
        if (id != PERIODIC && id != ON_OPEN && id != CACHE_EXPIRY) return false;
        Future<?> future = worker.submit(() -> {
            boolean retry = runJob(id);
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

    private boolean runJob(int id) {
        try {
            MailVault.purgeExpired(cachePath(this), Instant.now());
        } catch (IOException unavailable) {
            if (id == CACHE_EXPIRY) return true;
        }
        if (id == CACHE_EXPIRY) return false;
        NetworkCapabilities network = activeNetwork();
        if (network == null || (id == PERIODIC && !network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))) {
            return false;
        }
        Connection connection = connected(this);
        return connection != null && sync(connection, id);
    }

    private boolean sync(Connection connection, int id) {
        try {
            MailIndexSync sync = new MailIndexSync(connection.vault(), new ImapReadClient(connection.server()));
            MailIndexSync.Result result = sync.run(
                () -> connection.current() && (id == ON_OPEN || wifi()),
                row -> LifeMailIndex.upsert(connection.host(), connection.owner(), row), Instant.now());
            return result.status() == MailIndexSync.Status.RETRY;
        } catch (IOException | GeneralSecurityException unavailable) {
            return false;
        }
    }

    private boolean wifi() {
        NetworkCapabilities network = activeNetwork();
        return network != null && network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
    }

    private NetworkCapabilities activeNetwork() {
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        return manager == null ? null : manager.getNetworkCapabilities(manager.getActiveNetwork());
    }

    private static Path cachePath(Context context) {
        return context.getNoBackupFilesDir().toPath().resolve("imsc-mail");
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
        MailVault vault = new MailVault(cachePath(context), owner, server, AndroidMailKey::get);
        return vault.hasAccount() ? new Connection(host, owner, server, vault) : null;
    }

    private record Connection(MailHost host, String owner, MailHost.Server server, MailVault vault) {
        boolean current() {
            return owner.equals(host.mailOwnerId()) && server.equals(host.imscServer());
        }
    }
    private record Running(JobParameters params, Future<?> future) {}
}
