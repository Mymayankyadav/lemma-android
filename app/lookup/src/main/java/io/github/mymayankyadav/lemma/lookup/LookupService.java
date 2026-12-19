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
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.AccessRequest;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode;

/** Foreground owner-visible lifetime of the owner's approved lookup windows. */
public final class LookupService extends Service {
    private static final String START = "io.github.mymayankyadav.lemma.lookup.START";
    private static final String STOP = "io.github.mymayankyadav.lemma.lookup.STOP";
    private static final String WINDOW_CHANNEL = "lemma.lookup.window";
    private static final String REQUEST_CHANNEL = "lemma.lookup.requests";
    private static final int WINDOW_NOTIFICATION = 40901;
    private static final int REQUEST_NOTIFICATION = 40902;
    private static final String TICKET = "lookup-ticket";
    private static final long VALIDATE_WINDOW_MS = 2_000L;
    private static final LookupStartTicket<Authorized> start = new LookupStartTicket<>();
    private static volatile Runtime runtime;
    private static final Map<UUID, LookupWindow> approvedReads = new java.util.concurrent.ConcurrentHashMap<>();

    /** A hint for the scheduler only. Actual reads still require a signed A6 command on the live window. */
    public static boolean permitsWorkflowRead(String grant, String recipe) {
        UUID id = readUuid(grant);
        if (id == null || recipe == null) return false;
        var window = approvedReads.get(id);
        return window != null && stillCurrent(() -> window.permitsWorkflowRead(recipe));
    }

    public record Authorized(UUID requestId, LookupWindow.Approval approval, LookupWindow.Transport transport,
            LookupWindow.Recipes recipes, boolean pinnedLookupV2, BooleanSupplier current,
            Runnable stopAll, Runnable releaseUnused) {
        public Authorized {
            Objects.requireNonNull(requestId);
            Objects.requireNonNull(approval);
            Objects.requireNonNull(transport);
            if (pinnedLookupV2) Objects.requireNonNull(recipes);
            Objects.requireNonNull(current);
            Objects.requireNonNull(stopAll);
            Objects.requireNonNull(releaseUnused);
        }

        boolean isCurrent() {
            return stillCurrent(current);
        }

        void discard() {
            try {
                releaseUnused.run();
            } catch (RuntimeException unavailable) {
                // The approval no longer has a local start ticket.
            }
        }
    }

    public record Review(AccessRequest request, BooleanSupplier current,
            Supplier<CompletionStage<Authorized>> confirm) {
        public Review {
            Objects.requireNonNull(request);
            Objects.requireNonNull(current);
            Objects.requireNonNull(confirm);
        }

        boolean isCurrent() { return stillCurrent(current); }
    }

    /** The signed-in phone host checks all approval receipts and binds them to its Core session. */
    public interface Runtime {
        CompletionStage<Review> pending(UUID requestId);
    }

    public static void install(Runtime phone) { runtime = phone; }

    static Runtime runtime() { return runtime; }

    private static boolean stillCurrent(BooleanSupplier authority) {
        try {
            return authority.getAsBoolean();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Shows no site or client data on the lock screen. The tap opens the owner's confirmation UI. */
    public static void notifyRequest(Context context, AccessRequest request) {
        if (request.mode() != Mode.LOOKUP) return;
        long remaining = Duration.between(Instant.now(), request.expires()).toMillis();
        if (remaining <= 0) return;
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
                .setTimeoutAfter(remaining)
                .setAutoCancel(true)
                .build();
        try {
            manager.notify(request.id().toString(), REQUEST_NOTIFICATION, note);
        } catch (SecurityException denied) {
            // An unavailable notification cannot grant access.
        }
    }

    /** Only the pending lookup notices belong to A6's request cleanup. */
    public static void clearRequests(Context context) {
        var manager = context.getSystemService(NotificationManager.class);
        if (manager == null) return;
        for (var notice : manager.getActiveNotifications()) {
            if (notice.getId() == REQUEST_NOTIFICATION && REQUEST_CHANNEL.equals(notice.getNotification().getChannelId())) {
                manager.cancel(notice.getTag(), notice.getId());
            }
        }
    }

    static boolean notificationsAvailable(Context context) {
        var manager = context.getSystemService(NotificationManager.class);
        if (manager == null || !manager.areNotificationsEnabled()) return false;
        createWindowChannel(manager);
        return canShowStop(context);
    }

    private static void createWindowChannel(NotificationManager manager) {
        manager.createNotificationChannel(new NotificationChannel(WINDOW_CHANNEL, "Active lookup",
                NotificationManager.IMPORTANCE_LOW));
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
                || !grant.isCurrent()) return false;
        UUID ticket = start.issue(grant, SystemClock.elapsedRealtime());
        if (ticket == null) return false;
        var intent = new Intent(activity, LookupService.class).setAction(START).putExtra(TICKET, ticket.toString());
        try {
            activity.startForegroundService(intent);
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                Authorized unused = start.remove(ticket);
                if (unused != null) unused.discard();
            }, LookupStartTicket.VALID_MS);
            return true;
        } catch (RuntimeException unavailable) {
            start.remove(ticket);
            return false;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable timer = this::expire;
    private record Active(Authorized grant, LookupWindow window) {}
    private final Map<UUID, Active> windows = new LinkedHashMap<>();
    private UUID windowId;
    private boolean foreground;
    private boolean registered;
    private final BroadcastReceiver display = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (windows.isEmpty()) return;
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                for (var active : windows.values()) active.window().locked();
            }
            expire();
            updateNotification();
        }
    };

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            if (windows.isEmpty()) stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (STOP.equals(intent.getAction())) {
            if (!windows.isEmpty() && windowId.equals(readUuid(intent.getStringExtra(TICKET)))) {
                stopAll();
            } else if (windows.isEmpty()) {
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        if (!START.equals(intent.getAction())) {
            if (windows.isEmpty()) stopSelf(startId);
            return START_NOT_STICKY;
        }
        Authorized approved = start.take(readUuid(intent.getStringExtra(TICKET)), SystemClock.elapsedRealtime());
        try {
            // Promote the first start even if its approval expired while Android was launching us.
            if (!foreground) {
                var manager = getSystemService(NotificationManager.class);
                if (manager != null) createWindowChannel(manager);
                promote(windowNotificationBuilder().setContentTitle("Preparing lookup").build());
            }
            if (approved != null && approved.isCurrent() && canShowStop(this)
                    && !windows.containsKey(approved.approval().permit().grant())) {
                openWindow(approved);
                return START_NOT_STICKY;
            }
        } catch (RuntimeException unavailable) {
            // Opening one grant cannot extend or discard another approved window.
        }
        if (approved != null) approved.discard();
        if (windows.isEmpty()) {
            releaseWindows();
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    private void openWindow(Authorized approved) {
        UUID id = approved.approval().permit().grant();
        var window = new LookupWindow(approved.approval(), approved.transport(), approved.recipes(),
                approved.pinnedLookupV2(), Clock.systemUTC(), SystemClock::elapsedRealtime,
                () -> approved.isCurrent() && canShowStop(this) && unlocked(this), () -> main.post(timer));
        if (windows.isEmpty()) windowId = UUID.randomUUID();
        windows.put(id, new Active(approved, window));
        try {
            promote(notification());
            if (!registered) registerDisplay();
            window.start();
            if (approved.pinnedLookupV2()) approvedReads.put(id, window);
        } catch (RuntimeException unavailable) {
            windows.remove(id);
            window.close();
            updateNotification();
            throw unavailable;
        }
        expire();
    }

    private void promote(Notification note) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(WINDOW_NOTIFICATION, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(WINDOW_NOTIFICATION, note);
        }
        foreground = true;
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
        return windowNotificationBuilder()
                .setContentTitle(windows.size() == 1 ? "Claude lookup window" : "Claude lookup windows (" + windows.size() + ")")
                .setContentText(unlocked(this) ? "Time left to read approved sources" : "Unlock to let Claude read")
                .setWhen(System.currentTimeMillis() + windows.values().stream()
                        .mapToLong(active -> active.window().remainingMillis()).max().orElse(0L))
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
                .setDeleteIntent(action)
                .addAction(new Notification.Action.Builder(null, "Stop", action).build())
                .build();
    }

    private Notification.Builder windowNotificationBuilder() {
        var note = new Notification.Builder(this, WINDOW_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_search)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC);
        if (Build.VERSION.SDK_INT >= 31) note.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return note;
    }

    private void updateNotification() {
        if (!foreground || windows.isEmpty()) return;
        var manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            try {
                manager.notify(WINDOW_NOTIFICATION, notification());
            } catch (SecurityException unavailable) {
                finishWindows();
            }
        }
    }

    private void expire() {
        main.removeCallbacks(timer);
        if (windows.isEmpty()) return;
        if (!canShowStop(this)) {
            finishWindows();
            return;
        }
        long next = VALIDATE_WINDOW_MS;
        boolean locked = !unlocked(this);
        boolean removed = false;
        var iterator = windows.values().iterator();
        while (iterator.hasNext()) {
            var active = iterator.next();
            long remaining = active.window().remainingMillis();
            if (!active.grant().isCurrent() || remaining == 0) {
                iterator.remove();
                approvedReads.remove(active.grant().approval().permit().grant(), active.window());
                active.window().close();
                removed = true;
            } else {
                if (locked) active.window().locked();
                next = Math.min(next, remaining);
            }
        }
        if (windows.isEmpty()) {
            finishWindows();
        } else {
            main.postDelayed(timer, next);
            if (removed) updateNotification();
        }
    }

    private void stopAll() {
        try {
            // Stop is owner-wide. Keep the leases registered until the gateway revokes the epoch.
            for (var active : windows.values()) {
                if (active.grant().isCurrent()) {
                    active.grant().stopAll().run();
                    break;
                }
            }
        } catch (RuntimeException unavailable) {
            // A failed Core notification must still close every local lease.
        } finally {
            finishWindows();
        }
    }

    private void finishWindows() {
        releaseWindows();
        stopSelf();
    }

    private void releaseWindows() {
        for (var active : windows.values()) {
            approvedReads.remove(active.grant().approval().permit().grant(), active.window());
            active.window().close();
        }
        windows.clear();
        windowId = null;
        main.removeCallbacks(timer);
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
        releaseWindows();
        super.onDestroy();
    }
}
