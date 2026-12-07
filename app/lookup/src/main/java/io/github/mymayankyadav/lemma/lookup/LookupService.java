package io.github.mymayankyadav.lemma.lookup;

import android.app.Activity;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.function.BooleanSupplier;

import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.AccessRequest;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode;

/** Foreground owner-visible lifetime of one lookup window. */
public final class LookupService extends Service {
    private static final String START = "io.github.mymayankyadav.lemma.lookup.START";
    private static final String STOP = "io.github.mymayankyadav.lemma.lookup.STOP";
    private static final String WINDOW_CHANNEL = "lemma.lookup.window";
    private static final String REQUEST_CHANNEL = "lemma.lookup.requests";
    private static final int WINDOW_NOTIFICATION = 40901;
    private static final int REQUEST_NOTIFICATION = 40902;
    private static final String TICKET = "lookup-ticket";
    private static final LookupStartTicket<Authorized> start = new LookupStartTicket<>();
    private static volatile Runtime runtime;

    public record Authorized(LookupWindow.Approval approval, LookupWindow.Transport transport,
            LookupWindow.Recipes recipes, boolean pinnedLookupV2, BooleanSupplier current,
            Runnable stopAll, Runnable releaseUnused) {}

    /** The signed-in phone host checks all approval receipts and binds them to its Core session. */
    public interface Runtime {
        CompletionStage<AccessRequest> pending(UUID requestId);
        CompletionStage<Authorized> approve(AccessRequest request);
    }

    public static void install(Runtime phone) { runtime = phone; }

    static Runtime runtime() { return runtime; }

    /** Shows no site or client data on the lock screen. The tap opens the owner's confirmation UI. */
    public static void notifyRequest(Context context, AccessRequest request) {
        if (request.mode() != Mode.LOOKUP) return;
        var manager = context.getSystemService(NotificationManager.class);
        if (manager == null || !manager.areNotificationsEnabled()) return;
        manager.createNotificationChannel(new NotificationChannel(REQUEST_CHANNEL, "Lookup requests",
                NotificationManager.IMPORTANCE_HIGH));
        var intent = new Intent(context, LookupApprovalActivity.class)
                .setData(Uri.parse("lemma-lookup://approval/" + request.id()));
        var open = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE);
        var note = new Notification.Builder(context, REQUEST_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_search)
                .setContentTitle("Claude requests a lookup")
                .setContentText("Review the sources and duration")
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "Review", open).build())
                .setTimeoutAfter(Math.max(1, java.time.Duration.between(java.time.Instant.now(), request.expires()).toMillis()))
                .setAutoCancel(true)
                .build();
        try {
            manager.notify(request.id().toString(), REQUEST_NOTIFICATION, note);
        } catch (SecurityException denied) {
            // An unavailable notification cannot grant access.
        }
    }

    static boolean notificationsAvailable(Context context) {
        var manager = context.getSystemService(NotificationManager.class);
        if (manager == null || !manager.areNotificationsEnabled()) return false;
        manager.createNotificationChannel(new NotificationChannel(WINDOW_CHANNEL, "Active lookup",
                NotificationManager.IMPORTANCE_LOW));
        return canShowStop(context);
    }

    private static boolean canShowStop(Context context) {
        var manager = context.getSystemService(NotificationManager.class);
        if (manager == null || !manager.areNotificationsEnabled()) return false;
        var channel = manager.getNotificationChannel(WINDOW_CHANNEL);
        return channel != null && channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
    }

    static boolean unlocked(Context context) {
        var keyguard = context.getSystemService(KeyguardManager.class);
        var power = context.getSystemService(PowerManager.class);
        return keyguard != null && !keyguard.isDeviceLocked() && !keyguard.isKeyguardLocked()
                && power != null && power.isInteractive();
    }

    static synchronized boolean startFromReview(Activity activity, Authorized grant) {
        if (!activity.hasWindowFocus() || !unlocked(activity) || !notificationsAvailable(activity)
                || !grant.current().getAsBoolean()) return false;
        UUID ticket = start.issue(grant, SystemClock.elapsedRealtime());
        if (ticket == null) return false;
        var intent = new Intent(activity, LookupService.class).setAction(START).putExtra(TICKET, ticket.toString());
        try {
            activity.startForegroundService(intent);
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                Authorized unused = start.remove(ticket);
                if (unused != null) unused.releaseUnused().run();
            }, 10_000L);
            return true;
        } catch (RuntimeException unavailable) {
            start.remove(ticket);
            return false;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable timer = this::expire;
    private LookupWindow window;
    private Authorized grant;
    private UUID windowId;
    private boolean foreground;
    private boolean registered;
    private final BroadcastReceiver display = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (window == null) return;
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) window.locked();
            expire();
            updateNotification();
        }
    };

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            if (window == null) stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (STOP.equals(intent.getAction())) {
            if (window != null && windowId.equals(readUuid(intent.getStringExtra(TICKET)))) {
                Authorized prior = grant;
                finishWindow();
                if (prior != null && prior.current().getAsBoolean()) prior.stopAll().run();
            } else if (window == null) {
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        Authorized approved = START.equals(intent.getAction())
                ? start.take(readUuid(intent.getStringExtra(TICKET)), SystemClock.elapsedRealtime()) : null;
        if (window != null) {
            if (approved != null) approved.releaseUnused().run();
            return START_NOT_STICKY;
        }
        if (approved == null || !approved.current().getAsBoolean() || !notificationsAvailable(this)) {
            if (approved != null) approved.releaseUnused().run();
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        try {
            windowId = UUID.randomUUID();
            UUID running = windowId;
            grant = approved;
            window = new LookupWindow(approved.approval(), approved.transport(), approved.recipes(),
                    approved.pinnedLookupV2(), Clock.systemUTC(), SystemClock::elapsedRealtime,
                    () -> approved.current().getAsBoolean() && canShowStop(this) && unlocked(this), () -> main.post(() -> {
                        if (running.equals(windowId)) finishWindow();
                    }));
            Notification notification = notification();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(WINDOW_NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(WINDOW_NOTIFICATION, notification);
            }
            foreground = true;
            registerDisplay();
            window.start();
            expire();
        } catch (RuntimeException unavailable) {
            finishWindow();
            approved.releaseUnused().run();
        }
        return START_NOT_STICKY;
    }

    private void registerDisplay() {
        var events = new IntentFilter();
        events.addAction(Intent.ACTION_SCREEN_OFF);
        events.addAction(Intent.ACTION_USER_PRESENT);
        events.addAction(Intent.ACTION_TIME_CHANGED);
        if (Build.VERSION.SDK_INT >= 28) {
            events.addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED);
            events.addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED);
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(display, events, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(display, events);
        registered = true;
    }

    private Notification notification() {
        var stop = new Intent(this, LookupService.class).setAction(STOP)
                .setData(Uri.parse("lemma-lookup://stop/" + windowId)).putExtra(TICKET, windowId.toString());
        var action = PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE);
        var publicNote = new Notification.Builder(this, WINDOW_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_search).setContentTitle("Lemma lookup")
                .addAction(new Notification.Action.Builder(null, "Stop", action).build()).build();
        return new Notification.Builder(this, WINDOW_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_search)
                .setContentTitle("Claude lookup window")
                .setContentText(unlocked(this) ? "Time left to read approved sources" : "Unlock to let Claude read")
                .setWhen(System.currentTimeMillis() + window.remainingMillis())
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setPublicVersion(publicNote)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setDeleteIntent(action)
                .addAction(new Notification.Action.Builder(null, "Stop", action).build())
                .build();
    }

    private void updateNotification() {
        if (!foreground || window == null) return;
        var manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            try {
                manager.notify(WINDOW_NOTIFICATION, notification());
            } catch (SecurityException unavailable) {
                finishWindow();
            }
        }
    }

    private void expire() {
        main.removeCallbacks(timer);
        if (window == null) return;
        if (grant == null || !grant.current().getAsBoolean() || !canShowStop(this) || window.remainingMillis() == 0) {
            finishWindow();
        } else {
            main.postDelayed(timer, window.remainingMillis());
        }
    }

    private void finishWindow() {
        releaseWindow();
        stopSelf();
    }

    private void releaseWindow() {
        main.removeCallbacks(timer);
        var prior = window;
        window = null;
        windowId = null;
        grant = null;
        if (prior != null) prior.close();
        if (registered) {
            registered = false;
            unregisterReceiver(display);
        }
        if (foreground) {
            foreground = false;
            stopForeground(STOP_FOREGROUND_REMOVE);
        }
    }

    static UUID readUuid(String value) {
        if (value == null) return null;
        try {
            UUID id = UUID.fromString(value);
            return id.toString().equals(value) ? id : null;
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        releaseWindow();
        super.onDestroy();
    }
}
