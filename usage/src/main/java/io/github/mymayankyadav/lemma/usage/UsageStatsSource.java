package io.github.mymayankyadav.lemma.usage;

import android.app.AppOpsManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Process;
import java.io.IOException;
import java.util.Set;

final class UsageStatsSource implements UsageSync.Source {
    private final Context context;

    UsageStatsSource(Context context) {
        this.context = context.getApplicationContext();
    }

    static boolean supported() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P;
    }

    @Override
    public boolean hasUsageAccess() {
        if (!supported()) return false;
        AppOpsManager ops = context.getSystemService(AppOpsManager.class);
        return ops != null && ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(),
            context.getPackageName()) == AppOpsManager.MODE_ALLOWED;
    }

    @Override
    public UsageSync.Capture capture(long lookback, long start, long end, Set<String> listed) throws IOException {
        return UsageEventWindow.collect(lookback, start, end, listed, this::categoryOf,
            System.currentTimeMillis(), this::readEvents);
    }

    private void readEvents(long lookback, long contextEnd, ForegroundUsage totals) throws IOException {
        UsageStatsManager manager = context.getSystemService(UsageStatsManager.class);
        if (manager == null) throw new IOException("Usage Stats service unavailable");
        UsageEvents events = manager.queryEvents(lookback, contextEnd);
        if (events == null) throw new IOException("Usage events unavailable");
        UsageEvents.Event raw = new UsageEvents.Event();
        while (events.getNextEvent(raw)) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Usage job stopped");
            ForegroundUsage.Event state = eventType(raw.getEventType());
            if (state == null) continue;
            boolean lifecycle = state == ForegroundUsage.Event.RESUMED || state == ForegroundUsage.Event.PAUSED
                || state == ForegroundUsage.Event.STOPPED;
            totals.accept(raw.getTimeStamp(), state, lifecycle ? raw.getPackageName() : null,
                lifecycle ? raw.getClassName() : null);
        }
    }

    static ForegroundUsage.Event eventType(int type) {
        return switch (type) {
            case UsageEvents.Event.ACTIVITY_RESUMED -> ForegroundUsage.Event.RESUMED;
            case UsageEvents.Event.ACTIVITY_PAUSED -> ForegroundUsage.Event.PAUSED;
            case UsageEvents.Event.ACTIVITY_STOPPED -> ForegroundUsage.Event.STOPPED;
            case UsageEvents.Event.SCREEN_INTERACTIVE -> ForegroundUsage.Event.SCREEN_ON;
            case UsageEvents.Event.SCREEN_NON_INTERACTIVE -> ForegroundUsage.Event.SCREEN_OFF;
            case UsageEvents.Event.KEYGUARD_HIDDEN -> ForegroundUsage.Event.UNLOCKED;
            case UsageEvents.Event.KEYGUARD_SHOWN -> ForegroundUsage.Event.LOCKED;
            case UsageEvents.Event.DEVICE_SHUTDOWN -> ForegroundUsage.Event.RESET;
            case UsageEvents.Event.DEVICE_STARTUP -> ForegroundUsage.Event.STARTUP;
            default -> null;
        };
    }

    private String categoryOf(String app) {
        try {
            return switch (context.getPackageManager().getApplicationInfo(app, 0).category) {
                case ApplicationInfo.CATEGORY_GAME -> "game";
                case ApplicationInfo.CATEGORY_AUDIO -> "audio";
                case ApplicationInfo.CATEGORY_VIDEO -> "video";
                case ApplicationInfo.CATEGORY_IMAGE -> "image";
                case ApplicationInfo.CATEGORY_SOCIAL -> "social";
                case ApplicationInfo.CATEGORY_NEWS -> "news";
                case ApplicationInfo.CATEGORY_MAPS -> "maps";
                case ApplicationInfo.CATEGORY_PRODUCTIVITY -> "productivity";
                case ApplicationInfo.CATEGORY_ACCESSIBILITY -> "accessibility";
                default -> "other";
            };
        } catch (PackageManager.NameNotFoundException unavailable) {
            return "other";
        }
    }
}
