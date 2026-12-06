package io.github.mymayankyadav.lemma.health;

import android.app.DatePickerDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.health.connect.client.PermissionController;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class HealthSettingsActivity extends ComponentActivity {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private HealthHost host;
    private HealthConsent consent;
    private HealthConnectSource source;
    private String owner;
    private TextView status;
    private Button toggle;
    private Button basic;
    private Button background;
    private Button history;
    private Button sync;
    private Button date;
    private boolean syncing;
    private String permissionEpoch;

    private final ActivityResultLauncher<Set<String>> requestBasic = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract(), granted -> {
            if (!completePermissionRequest()) return;
            status.setText(granted.containsAll(HealthConnectSource.BASIC)
                ? "Health Connect access granted." : "Allow steps, sleep and exercise to sync Health.");
        });

    private final ActivityResultLauncher<Set<String>> requestBackground = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract(), granted -> {
            if (!completePermissionRequest()) return;
            boolean allowed = granted.contains(HealthConnectSource.BACKGROUND);
            boolean scheduled = allowed && DailyHealthJob.schedule(this);
            consent.setBackground(scheduled);
            if (scheduled) DailyHealthJob.onSessionChanged(this);
            refresh();
            status.setText(scheduled ? "Daily Health sync scheduled." : allowed
                ? "Daily Health sync could not be scheduled." : "Background access was not granted.");
        });

    private final ActivityResultLauncher<Set<String>> requestHistory = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract(), granted -> {
            if (!completePermissionRequest()) return;
            status.setText(granted.contains(HealthConnectSource.HISTORY) ? "Older Health history is available."
                : "History access was not granted.");
        });

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle("Health");
        if (getApplication() instanceof HealthHost application) {
            host = application;
            owner = state == null ? getIntent().getStringExtra(HealthSettings.EXTRA_OWNER) : state.getString("owner");
            if (owner != null) consent = new HealthConsent(this, owner);
        }
        if (state != null) permissionEpoch = state.getString("permissionEpoch");
        source = new HealthConnectSource(this);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (24 * getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding, padding, padding);
        status = new TextView(this);
        content.addView(status);
        toggle = add(content, "Turn Health on", this::toggle);
        basic = add(content, "Allow Health Connect access", () -> request(0, HealthConnectSource.BASIC, requestBasic));
        background = add(content, "Allow daily background sync", this::toggleBackground);
        history = add(content, "Allow older history", () -> request(HealthConnectSource.HISTORY_FEATURE,
            Collections.singleton(HealthConnectSource.HISTORY), requestHistory));
        sync = add(content, "Sync yesterday", () -> sync(LocalDate.now().minusDays(1)));
        date = add(content, "Sync a past date", this::pickDate);
        add(content, "Health Connect privacy", () -> startActivity(new Intent(this, HealthPrivacyActivity.class)));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        setContentView(scroll);
        refresh();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putString("owner", owner);
        state.putString("permissionEpoch", permissionEpoch);
        super.onSaveInstanceState(state);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private boolean current() {
        return owner != null && !owner.isEmpty() && owner.equals(host.healthOwnerId());
    }

    private void refresh() {
        boolean signedIn = current();
        boolean enabled = signedIn && consent.enabled();
        boolean available = signedIn && source.available();
        boolean usable = enabled && available;
        boolean canRequest = usable && permissionEpoch == null;
        if (signedIn) DailyHealthJob.restore(this);
        toggle.setEnabled(signedIn && (available || enabled));
        toggle.setText(enabled ? "Turn Health off" : "Turn Health on");
        basic.setEnabled(canRequest);
        background.setEnabled(canRequest && (consent.background() || source.supports(HealthConnectSource.BACKGROUND_FEATURE)));
        background.setText(enabled && consent.background() ? "Turn background sync off" : "Allow daily background sync");
        history.setEnabled(canRequest && source.supports(HealthConnectSource.HISTORY_FEATURE));
        sync.setEnabled(usable && !syncing);
        date.setEnabled(usable && !syncing);
        status.setText(!signedIn ? "Sign in to set up Health." : !available ? "Health Connect is unavailable."
            : enabled ? "Health is on." : "Health is off.");
    }

    private void toggle() {
        if (!current()) return;
        if (consent.enabled()) {
            consent.setEnabled(false);
        } else if (source.available()) {
            consent.setEnabled(true);
            request(0, HealthConnectSource.BASIC, requestBasic);
            return;
        }
        refresh();
    }

    private void toggleBackground() {
        if (!current() || !consent.enabled()) return;
        if (consent.background()) {
            consent.setBackground(false);
            refresh();
        } else {
            request(HealthConnectSource.BACKGROUND_FEATURE, Collections.singleton(HealthConnectSource.BACKGROUND),
                requestBackground);
        }
    }

    private void request(int feature, Set<String> permissions, ActivityResultLauncher<Set<String>> launcher) {
        if (permissionEpoch != null || !current() || !source.available()
                || (feature != 0 && !source.supports(feature))) return;
        permissionEpoch = consent.enabledEpoch();
        if (permissionEpoch == null) return;
        refresh();
        try {
            launcher.launch(permissions);
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            permissionEpoch = null;
            refresh();
            status.setText("Health Connect permissions are unavailable.");
        }
    }

    private boolean completePermissionRequest() {
        String epoch = permissionEpoch;
        permissionEpoch = null;
        refresh();
        return current() && epoch != null && epoch.equals(consent.enabledEpoch());
    }

    private void pickDate() {
        ZoneId zone = ZoneId.systemDefault();
        LocalDate yesterday = LocalDate.now(zone).minusDays(1);
        DatePickerDialog picker = new DatePickerDialog(this, (view, year, month, day) ->
            sync(LocalDate.of(year, month + 1, day)), yesterday.getYear(), yesterday.getMonthValue() - 1,
            yesterday.getDayOfMonth());
        LocalDate firstUploadDay = HealthHost.firstUploadDay(LocalDate.now(ZoneOffset.UTC));
        picker.getDatePicker().setMinDate(firstUploadDay.atStartOfDay(zone).toInstant().toEpochMilli());
        picker.getDatePicker().setMaxDate(yesterday.atStartOfDay(zone).toInstant().toEpochMilli());
        picker.show();
    }

    private void sync(LocalDate day) {
        if (syncing || !current()) return;
        String epoch = consent.enabledEpoch();
        if (epoch == null) return;
        if (day.isBefore(HealthHost.firstUploadDay(LocalDate.now(ZoneOffset.UTC)))) {
            status.setText("Choose a date within the last 30 days.");
            return;
        }
        syncing = true;
        refresh();
        status.setText("Syncing Health…");
        HealthSync task = new HealthSync(host, source, () -> epoch.equals(consent.enabledEpoch()));
        worker.execute(() -> {
            ZoneId zone = ZoneId.systemDefault();
            HealthSync.Result result = task.sync(owner, day, LocalDate.now(zone), zone, false);
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                syncing = false;
                refresh();
                if (!current() || !epoch.equals(consent.enabledEpoch())) return;
                status.setText(switch (result) {
                    case SYNCED -> "Health synced for " + day + ".";
                    case PERMISSION_REQUIRED -> "Review Health Connect permissions to sync this date.";
                    case UNAVAILABLE -> "Health Connect is unavailable.";
                    case UNFINISHED_DAY -> "Choose a completed date.";
                    case SKIPPED_DATE -> "This date did not occur in your time zone.";
                    case DISABLED -> "Health is off.";
                    case RETRY -> "Health could not sync. Try again.";
                });
            });
        });
    }

    private Button add(LinearLayout content, String label, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(view -> action.run());
        content.addView(button);
        return button;
    }

    @Override
    protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }
}
