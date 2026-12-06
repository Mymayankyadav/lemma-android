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
import java.util.List;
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
    public List<UsageHost.Row> rows(long lookback, long start, long end, Set<String> listed) throws IOException {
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
            switch (raw.getEventType()) {
                case UsageEvents.Event.ACTIVITY_RESUMED ->
                    lifecycle(totals, raw, ForegroundUsage.Event.RESUMED);
                case UsageEvents.Event.ACTIVITY_PAUSED ->
                    lifecycle(totals, raw, ForegroundUsage.Event.PAUSED);
                case UsageEvents.Event.ACTIVITY_STOPPED ->
                    lifecycle(totals, raw, ForegroundUsage.Event.STOPPED);
                case UsageEvents.Event.SCREEN_INTERACTIVE ->
                    totals.accept(raw.getTimeStamp(), ForegroundUsage.Event.SCREEN_ON, null, null);
                case UsageEvents.Event.SCREEN_NON_INTERACTIVE ->
                    totals.accept(raw.getTimeStamp(), ForegroundUsage.Event.SCREEN_OFF, null, null);
                case UsageEvents.Event.KEYGUARD_HIDDEN ->
                    totals.accept(raw.getTimeStamp(), ForegroundUsage.Event.UNLOCKED, null, null);
                case UsageEvents.Event.KEYGUARD_SHOWN ->
                    totals.accept(raw.getTimeStamp(), ForegroundUsage.Event.LOCKED, null, null);
                case UsageEvents.Event.DEVICE_SHUTDOWN, UsageEvents.Event.DEVICE_STARTUP ->
                    totals.accept(raw.getTimeStamp(), ForegroundUsage.Event.RESET, null, null);
                default -> { }
            }
        }
    }

    private static void lifecycle(ForegroundUsage totals, UsageEvents.Event raw, ForegroundUsage.Event state) {
        // The class only pairs lifecycle events in memory. Output keys come from app or category totals.
        totals.accept(raw.getTimeStamp(), state, raw.getPackageName(), raw.getClassName());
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
