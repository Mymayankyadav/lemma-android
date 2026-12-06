package io.github.mymayankyadav.lemma.usage;

import android.content.Context;
import java.time.LocalDate;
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

    public static boolean restore(Context context) {
        if (!supported()) return false;
        if (UsageConsent.hasAnyOptIn(UsageConsent.preferences(context))) return DailyUsageJob.schedule(context);
        DailyUsageJob.cancel(context);
        return false;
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
        LocalDate day = consent.cursor(epoch).nextDay();
        if (day != null && day.isBefore(LocalDate.now()) && access()) DailyUsageJob.scheduleCatchUp(context);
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
