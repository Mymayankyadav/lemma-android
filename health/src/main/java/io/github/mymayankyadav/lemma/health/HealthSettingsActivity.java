package io.github.mymayankyadav.lemma.health;

import android.app.DatePickerDialog;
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

    private final ActivityResultLauncher<Set<String>> requestBasic = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract(), granted -> {
            refresh();
            status.setText(granted.containsAll(HealthConnectSource.BASIC)
                ? "Health Connect access granted." : "Allow steps, sleep and exercise to sync Health.");
        });

    private final ActivityResultLauncher<Set<String>> requestBackground = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract(), granted -> {
            if (!current() || !consent.enabled()) return;
            boolean allowed = granted.contains(HealthConnectSource.BACKGROUND);
            boolean scheduled = allowed && DailyHealthJob.schedule(this);
            consent.setBackground(scheduled);
            refresh();
            status.setText(scheduled ? "Daily Health sync scheduled." : allowed
                ? "Daily Health sync could not be scheduled." : "Background access was not granted.");
        });

    private final ActivityResultLauncher<Set<String>> requestHistory = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract(), granted -> status.setText(
            granted.contains(HealthConnectSource.HISTORY) ? "Older Health history is available."
                : "History access was not granted."));

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle("Health");
        if (getApplication() instanceof HealthHost application) {
            host = application;
            owner = state == null ? host.healthOwnerId() : state.getString("owner");
            if (owner != null) consent = new HealthConsent(this, owner);
        }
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
        if (signedIn) {
            if (consent.hasAnyBackgroundOptIn()) {
                DailyHealthJob.schedule(this);
            } else {
                DailyHealthJob.cancel(this);
            }
        }
        toggle.setEnabled(signedIn && (available || enabled));
        toggle.setText(enabled ? "Turn Health off" : "Turn Health on");
        basic.setEnabled(usable);
        background.setEnabled(usable && (consent.background() || source.supports(HealthConnectSource.BACKGROUND_FEATURE)));
        background.setText(enabled && consent.background() ? "Turn background sync off" : "Allow daily background sync");
        history.setEnabled(usable && source.supports(HealthConnectSource.HISTORY_FEATURE));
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
            requestBasic.launch(HealthConnectSource.BASIC);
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
        if (current() && consent.enabled() && source.available() && (feature == 0 || source.supports(feature))) {
            launcher.launch(permissions);
        }
    }

    private void pickDate() {
        LocalDate yesterday = LocalDate.now().minusDays(1);
        DatePickerDialog picker = new DatePickerDialog(this, (view, year, month, day) ->
            sync(LocalDate.of(year, month + 1, day)), yesterday.getYear(), yesterday.getMonthValue() - 1,
            yesterday.getDayOfMonth());
        picker.getDatePicker().setMaxDate(yesterday.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli());
        picker.show();
    }

    private void sync(LocalDate day) {
        if (syncing || !current() || !consent.enabled()) return;
        syncing = true;
        refresh();
        status.setText("Syncing Health…");
        HealthSync task = new HealthSync(host, source, consent::enabled);
        worker.execute(() -> {
            ZoneId zone = ZoneId.systemDefault();
            HealthSync.Result result = task.sync(owner, day, LocalDate.now(zone), zone, false);
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                syncing = false;
                refresh();
                if (!current() || !consent.enabled()) return;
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
