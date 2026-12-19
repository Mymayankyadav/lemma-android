package io.github.mymayankyadav.lemma.usage;

import android.content.Context;
import android.content.SharedPreferences;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** The signed-in owner's screen-time settings, shared by the native activity and app host. */
public final class UsageSettings {
    // Leave room for the ten possible category totals alongside individually listed apps.
    public static final int MAX_APPS = UsageHost.MAX_ROWS_PER_DAY - 10;
    private static final Pattern PACKAGE_NAME = Pattern.compile("android|[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+");

    private final UsageConsent consent;
    private final BooleanSupplier permission;

    public UsageSettings(Context context, String owner) {
        this(new UsageConsent(context, owner), new UsageStatsSource(context)::hasUsageAccess);
    }

    UsageSettings(UsageConsent consent, BooleanSupplier permission) {
        this.consent = consent;
        this.permission = permission;
    }

    public static boolean supported() {
        return UsageStatsSource.supported();
    }

    public static synchronized boolean restore(Context context) {
        if (!supported() || !(context.getApplicationContext() instanceof UsageHost host)) return false;
        String owner = host.usageCollectionOwnerId();
        SharedPreferences prefs = UsageConsent.preferences(context);
        boolean enabled = owner != null && new UsageConsent(prefs, owner).enabled();
        boolean changed = UsageConsent.setCollectionOwner(prefs, enabled ? owner : null, LocalDate.now());
        if (changed || !enabled) DailyUsageJob.cancel(context);
        return enabled && DailyUsageJob.schedule(context);
    }

    public boolean enabled() {
        return consent.enabled();
    }

    void setEnabled(boolean enabled, LocalDate today) {
        consent.setEnabled(enabled, today);
    }

    public boolean access() {
        return enabled() && permission.getAsBoolean();
    }

    public void schedulePendingSync(Context context) {
        String epoch = consent.epoch();
        if (epoch == null) return;
        LocalDate today = LocalDate.now();
        UsageSync.PendingDays pending = consent.pendingDays(epoch, apps());
        LocalDate day = pending.firstDay();
        if (day == null) return;
        if (!access()) pending.discard(today);
        else if (day.isBefore(today)) DailyUsageJob.scheduleCatchUp(context);
    }

    /** Close over this opt-in epoch. Re-enabling collection cannot revive an earlier scope. */
    public BooleanSupplier appAccess(String app) {
        String epoch = consent.epoch();
        if (epoch == null || !apps().contains(app) || !access()) return () -> false;
        return () -> epoch.equals(consent.epoch()) && apps().contains(app) && access();
    }

    /** No UsageEvents query or second collection. Current opt-in and OS permission are both required. */
    public AppTotals appTotals(String app, LocalDate start, LocalDate end, ZoneId zone) {
        if (!access()) return null;
        AppTotals total = consent.totals(app, start, end, zone);
        return access() ? total : null;
    }

    public Set<String> apps() {
        return consent.apps();
    }

    public boolean setApps(Set<String> apps) {
        if (apps.size() > MAX_APPS || !apps.stream().allMatch(UsageSettings::validPackageName)) return false;
        consent.setApps(apps);
        return true;
    }

    private static boolean validPackageName(String name) {
        return name != null && name.length() <= UsageHost.MAX_KEY_LENGTH && PACKAGE_NAME.matcher(name).matches();
    }
}
