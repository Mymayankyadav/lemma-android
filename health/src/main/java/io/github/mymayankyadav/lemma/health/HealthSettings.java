package io.github.mymayankyadav.lemma.health;

import android.content.Context;
import android.content.Intent;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/** Owner-scoped settings entry point and permission status for the native host. */
public final class HealthSettings {
    static final String EXTRA_OWNER = "io.github.mymayankyadav.lemma.health.owner";

    public record Status(boolean available, boolean enabled, List<String> types, boolean background, boolean history) {}

    private HealthSettings() {}

    public static Intent intent(Context context, String owner) {
        return new Intent(context, HealthSettingsActivity.class).putExtra(EXTRA_OWNER, owner);
    }

    /** Whether the owner has turned Health on: this phone's setting, read without Health Connect (VP09 Phone data). */
    public static boolean enabled(Context context, String owner) {
        return owner != null && new HealthConsent(context, owner).enabled();
    }

    /** Reads permission metadata from a worker. The owner must come from the native session. */
    public static Status status(Context context, String owner) throws IOException, InterruptedException {
        return status(new HealthConsent(context, owner), new HealthConnectSource(context));
    }

    static Status status(HealthConsent consent, HealthConnectSource source) throws IOException, InterruptedException {
        String epoch = consent.enabledEpoch();
        if (epoch == null) return new Status(source.available(), false, Collections.emptyList(), false, false);
        try {
            HealthConnectSource.Permissions permissions = source.permissions();
            if (!epoch.equals(consent.enabledEpoch())) {
                return new Status(permissions.available(), false, Collections.emptyList(), false, false);
            }
            Set<String> grants = permissions.granted();
            List<String> types = new ArrayList<>(3);
            if (grants.contains(HealthConnectSource.SLEEP)) types.add("sleep");
            if (grants.contains(HealthConnectSource.STEPS)) types.add("steps");
            if (grants.contains(HealthConnectSource.EXERCISE)) types.add("exercise");
            return new Status(permissions.available(), true, Collections.unmodifiableList(types),
                consent.background() && permissions.background(), permissions.history());
        } catch (SecurityException denied) {
            return new Status(source.available(), epoch.equals(consent.enabledEpoch()),
                Collections.emptyList(), false, false);
        }
    }
}
