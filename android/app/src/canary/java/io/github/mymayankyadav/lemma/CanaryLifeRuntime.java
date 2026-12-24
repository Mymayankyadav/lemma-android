package io.github.mymayankyadav.lemma;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.FirebaseMessaging;
import io.github.mymayankyadav.lemma.bridge.SearchRunAdapter;
import io.github.mymayankyadav.lemma.browser.BrowserEntry;
import io.github.mymayankyadav.lemma.browser.features.SearchRunHandoff;
import io.github.mymayankyadav.lemma.browser.drive.WorkflowAlarms;
import io.github.mymayankyadav.lemma.browser.drive.WorkflowPhone;
import io.github.mymayankyadav.lemma.browser.features.CompanionCore;
import io.github.mymayankyadav.lemma.browser.features.DriveTaskStop;
import io.github.mymayankyadav.lemma.browser.journey.WorkflowRoute;
import io.github.mymayankyadav.lemma.browser.mini.MiniBrowserKitAdapter;
import io.github.mymayankyadav.lemma.browser.mini.MiniWatchNotice;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway;
import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.AccessRequest;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode;
import io.github.mymayankyadav.lemma.gateway.CoreAccess;
import io.github.mymayankyadav.lemma.lookup.LookupPhoneRuntime;
import io.github.mymayankyadav.lemma.lookup.LookupService;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;

/** Initializes Life in the Canary UI and in the process Android starts for FCM delivery. */
public final class CanaryLifeRuntime {
    private static final String LIFE_FIREBASE = "lemma-life";
    private static final String REQUESTS = "lemma.life.browser-requests";
    private static final int BROWSER_REQUEST = 40881;
    private static final int COMMAND_WAKE = 40882;
    private final Context app;
    private final AndroidLifeGateway gateway;
    private final ScheduledExecutorService io = Executors.newScheduledThreadPool(2, task -> {
        Thread thread = new Thread(task, "lemma-life-io");
        thread.setDaemon(true);
        return thread;
    });

    private final LifeTokenRefresh tokens = new LifeTokenRefresh(io, this::readNotificationTokens);

    public CanaryLifeRuntime(Context context) {
        app = context.getApplicationContext();
        if (Build.VERSION.SDK_INT < 30) {
            gateway = null;
            return;
        }
        AndroidLifeGateway.install(app, this::session, () -> BuildConfig.LIFE_DEFAULTS_REVISION,
                new Notices(), lifeConfigured(), this::refreshNotificationToken, SessionStore::version);
        gateway = AndroidLifeGateway.instance();
        CompanionCore.install(this::session);
        LemmaMessagingService.installLifeReceiver(AndroidLifeGateway::onMessage, this::refreshNotificationToken);
        LookupPhoneRuntime.install(gateway, io);
        if (app instanceof android.app.Application application) {
            SearchRunAdapter.install(new SearchRunAdapter.Host() {
                @Override public boolean available() { return SearchRunHandoff.available(); }
                @Override public boolean open(String owner, String task, String run) {
                    return SearchRunHandoff.open(app, owner, task, run);
                }
            });
            WorkflowAlarms.install(application, new WorkflowPhone() {
                @Override public String owner() {
                    var session = SessionStore.load(app);
                    return session == null ? null : session.ownerId;
                }
                @Override public long version() { return SessionStore.version(); }
                @Override public PendingIntent open(String route) {
                    if (!WorkflowRoute.accepted(route)) {
                        throw new IllegalArgumentException("Unknown workflow destination");
                    }
                    return Links.pending(app, route, 40917);
                }
                @Override public boolean publicRead(String grant, String recipe) {
                    return LookupService.permitsWorkflowRead(grant, recipe);
                }
                @Override public boolean stopRun(String owner, String task, String run) {
                    return CompanionCore.stopWorkflow(owner, task, run);
                }
                @Override public boolean stopTask(String owner, String task) {
                    return DriveTaskStop.send(app, gateway, owner, task);
                }
            });
        }
        if (gateway.notificationsConfigured()) tokens.start(Duration.ofMinutes(15));
    }

    private CoreAccess.AppSession session() {
        var owner = SessionStore.load(app);
        return owner == null ? null : new CoreAccess.AppSession(owner.url, owner.key, owner.accessToken,
                owner.ownerId, owner.expiresAt);
    }

    public void sessionChanged() {
        if (gateway == null) return;
        WorkflowAlarms.sessionChanged();
        io.execute(() -> {
            gateway.sessionChanged();
            refreshNotificationToken();
        });
    }

    private void refreshNotificationToken() {
        if (gateway == null || !gateway.notificationsConfigured()) return;
        tokens.request();
    }

    private void readNotificationTokens(Runnable finished) {
        try {
            if (gateway.hasNotificationEnrollment()) {
                var life = lifeMessaging().getToken();
                life.addOnCompleteListener(io, ignored -> {
                    try {
                        if (life.isSuccessful()) {
                            gateway.registerNotificationToken(life.getResult(), PushToken.saved(app), BuildConfig.VERSION_NAME);
                        }
                    } catch (IOException | RuntimeException unavailable) {
                        // A later session update or Firebase token change can retry the first-party registration.
                    } finally {
                        finished.run();
                    }
                });
                return;
            }
        } catch (RuntimeException unavailable) {
            // Firebase or Play Services may be unavailable on this installation.
        }
        finished.run();
    }

    static boolean lifeConfigured() {
        return PushToken.configured(BuildConfig.LIFE_FCM_APPLICATION_ID, BuildConfig.LIFE_FCM_API_KEY,
                BuildConfig.LIFE_FCM_PROJECT_ID, BuildConfig.LIFE_FCM_SENDER_ID);
    }

    private FirebaseMessaging lifeMessaging() {
        FirebaseApp life = FirebaseApp.getApps(app).stream().filter(candidate -> LIFE_FIREBASE.equals(candidate.getName()))
                .findFirst().orElseGet(() -> FirebaseApp.initializeApp(app, new FirebaseOptions.Builder()
                        .setApplicationId(BuildConfig.LIFE_FCM_APPLICATION_ID).setApiKey(BuildConfig.LIFE_FCM_API_KEY)
                        .setProjectId(BuildConfig.LIFE_FCM_PROJECT_ID).setGcmSenderId(BuildConfig.LIFE_FCM_SENDER_ID).build(), LIFE_FIREBASE));
        // The SDK stores the named application's FCM token in its own installation slot.
        return life.get(FirebaseMessaging.class);
    }

    private final class Notices implements AndroidLifeGateway.NoticeSink {
        @Override public void show(AccessRequest request) {
            if (request.mode() == Mode.LOOKUP) {
                LookupService.notifyRequest(app, request);
                return;
            }
            var manager = manager();
            long remaining = Duration.between(Instant.now(), request.expires()).toMillis();
            if (manager == null || remaining <= 0 || !BrowserEntry.isAvailable(app)) return;
            boolean mini = request.mode() == Mode.WATCH && "attach".equals(request.flow())
                    && MiniBrowserKitAdapter.ownsWatchSession(request.session());
            var target = mini ? MiniWatchNotice.intent(app, LemmaEntrance.class, request.id())
                    : BrowserEntry.accessIntent(app, request.id());
            var review = PendingIntent.getActivity(app, 0, target, PendingIntent.FLAG_IMMUTABLE);
            try {
                manager.notify(request.id().toString(), BROWSER_REQUEST, notice("Claude requests browser access")
                        .setContentText("Review the request in Lemma")
                        .setContentIntent(review).setTimeoutAfter(remaining).build());
            } catch (SecurityException unavailable) {
                // Notification permission may have been revoked after the request was checked.
            }
        }

        @Override public void openLemma() {
            var manager = manager();
            if (manager == null) return;
            var open = PendingIntent.getActivity(app, 0, new Intent(app, LemmaEntrance.class).setAction(Intent.ACTION_MAIN),
                    PendingIntent.FLAG_IMMUTABLE);
            try {
                manager.notify(COMMAND_WAKE, notice("Open Lemma to continue").setContentIntent(open).build());
            } catch (SecurityException unavailable) {
                // A wake never grants access.
            }
        }

        @Override public void clear() {
            LookupService.clearRequests(app);
            var manager = app.getSystemService(NotificationManager.class);
            if (manager == null) return;
            for (var notification : manager.getActiveNotifications()) {
                if (notification.getId() == BROWSER_REQUEST && REQUESTS.equals(notification.getNotification().getChannelId())) {
                    manager.cancel(notification.getTag(), BROWSER_REQUEST);
                }
            }
            manager.cancel(COMMAND_WAKE);
        }

        private NotificationManager manager() {
            var manager = app.getSystemService(NotificationManager.class);
            if (manager == null || !manager.areNotificationsEnabled()) return null;
            manager.createNotificationChannel(new NotificationChannel(REQUESTS, "Life browser requests",
                    NotificationManager.IMPORTANCE_HIGH));
            return manager;
        }

        private Notification.Builder notice(String title) {
            return new Notification.Builder(app, REQUESTS).setContentTitle(title)
                    .setSmallIcon(android.R.drawable.ic_menu_view).setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setAutoCancel(true);
        }
    }
}
