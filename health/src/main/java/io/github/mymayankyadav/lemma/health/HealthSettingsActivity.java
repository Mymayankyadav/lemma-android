package io.github.mymayankyadav.lemma.health;

import android.app.DatePickerDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.health.connect.client.PermissionController;
import java.time.Clock;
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
    /** VP09: the v12 page (lemma-control assets-v12 frames native-health-*); null with the v12 look off. */
    private V12NativePage page;
    private V12NativePage.Notice notice;
    private V12NativePage.Row setUp;
    private V12NativePage.Row turnOff;
    private Switch backgroundSwitch;
    private Button allow;
    private View[] reviewViews;
    private View[] mainViews;
    private View[] offViews;
    private View[] onViews;
    private boolean reviewing;
    private boolean binding;
    private final OnBackPressedCallback closeReview = new OnBackPressedCallback(false) {
        @Override public void handleOnBackPressed() {
            review(false);
        }
    };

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
        if (V12NativePage.enabled(this)) showV12();
        else show();
        refresh();
    }

    private void show() {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (24 * getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding, padding, padding);
        status = new TextView(this);
        content.addView(status);
        toggle = add(content, "Turn Health on", this::toggle);
        basic = add(content, "Allow Health Connect access", () -> request(0, HealthConnectSource.BASIC, requestBasic));
        background = add(content, "Allow daily background sync", this::toggleBackground);
        history = add(content, "Allow older history", this::requestHistory);
        sync = add(content, "Sync yesterday", this::syncYesterday);
        date = add(content, "Sync a past date", this::pickDate);
        add(content, "Health Connect privacy", this::openPrivacy);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        setContentView(scroll);
    }

    /**
     * The same controls on one v12 page: Health off (native-health-connect), Health on (native-health-enabled) and the
     * access review (native-health-access), shown by state. The review lists what Lemma asks Health Connect for, which
     * is all three totals (sync needs each of them); the choice itself stays on Health Connect's own screen.
     */
    private void showV12() {
        page = new V12NativePage(this);
        page.kicker("Phone data");
        View title = page.title("Review Health access");
        View lead = page.lead("Lemma reads these daily totals through Health Connect. Android controls the permissions.");
        LinearLayout access = page.card(page.body);
        page.legend(access, "Daily totals");
        page.check(access, "Steps", "Daily step totals", true).setEnabled(false);
        page.check(access, "Sleep", "Daily sleep duration", true).setEnabled(false);
        page.check(access, "Exercise", "Daily exercise minutes", true).setEnabled(false);
        allow = page.primary("Allow access", null, this::allowAccess);
        page.pair(access, page.secondary("Cancel", null, () -> review(false)), allow);
        LinearLayout before = page.rows(page.section("Before you connect"));
        page.row(before, V12NativePage.Glyph.SHIELD, false, "Health Connect privacy",
            "What Lemma reads and how to turn it off", this::openPrivacy);

        notice = page.notice(page.body, V12NativePage.Glyph.PULSE, V12NativePage.Tone.NEUTRAL, "", "");
        status = page.status(page.body);

        LinearLayout setUpRows = page.rows(page.section("Set up Health Connect"));
        setUp = page.row(setUpRows, V12NativePage.Glyph.SHIELD, true, "Review data access",
            "Choose steps, sleep and exercise totals", () -> review(true));
        LinearLayout privacyRows = page.rows(page.section("Privacy"));
        page.row(privacyRows, V12NativePage.Glyph.SHIELD, false, "Health Connect privacy",
            "What is read, stored and controlled", this::openPrivacy);

        LinearLayout choices = page.card(page.section("Sync choices"));
        backgroundSwitch = page.toggle(choices, "Daily background sync", "Allow scheduled reads of yesterday's totals.");
        backgroundSwitch.setOnCheckedChangeListener((view, on) -> {
            if (binding) return;
            toggleBackground();
            refresh();
        });
        history = page.full(choices, page.secondary("Allow older history", null, this::requestHistory));

        LinearLayout totals = page.card(page.section("Sync totals"));
        page.paragraph(totals, "Sync yesterday's totals now, or choose a date in the last 30 days.");
        sync = page.primary("Sync yesterday", V12NativePage.Glyph.REFRESH, this::syncYesterday);
        date = page.secondary("Sync a past date", null, this::pickDate);
        page.pair(totals, sync, date);

        LinearLayout permissions = page.rows(page.section("Permissions and privacy"));
        page.row(permissions, V12NativePage.Glyph.PULSE, true, "Review data access",
            "See the daily totals Lemma reads", () -> review(true));
        page.row(permissions, V12NativePage.Glyph.SHIELD, false, "Health Connect privacy",
            "Read how syncing and device permissions work", this::openPrivacy);
        turnOff = page.row(permissions, V12NativePage.Glyph.PULSE, false, "Turn Health off",
            "Stop new reads and uploads", this::toggle);

        reviewViews = new View[] {title, lead, access, section(before)};
        mainViews = new View[] {notice.view};
        offViews = new View[] {section(setUpRows), section(privacyRows)};
        onViews = new View[] {section(choices), section(totals), section(permissions)};
        getOnBackPressedDispatcher().addCallback(this, closeReview);
        setContentView(page.scroll);
    }

    private static View section(View content) {
        return (View) content.getParent().getParent();
    }

    /** Shows or leaves the access review; Back leaves it. */
    private void review(boolean show) {
        reviewing = show;
        closeReview.setEnabled(show);
        refresh();
        page.scroll.scrollTo(0, 0);
    }

    /** Health off: turn it on and ask for access, as Turn Health on does. Health on: ask for access again. */
    private void allowAccess() {
        review(false);
        if (!current()) return;
        if (consent.enabled()) request(0, HealthConnectSource.BASIC, requestBasic);
        else toggle();
    }

    private void requestHistory() {
        request(HealthConnectSource.HISTORY_FEATURE, Collections.singleton(HealthConnectSource.HISTORY), requestHistory);
    }

    private void syncYesterday() {
        sync(LocalDate.now().minusDays(1));
    }

    private void openPrivacy() {
        startActivity(new Intent(this, HealthPrivacyActivity.class));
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
        if ((page != null) != V12NativePage.enabled(this)) {
            recreate();
            return;
        }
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
        boolean canToggle = signedIn && (available || enabled);
        boolean canBackground = canRequest
            && (consent.background() || source.supports(HealthConnectSource.BACKGROUND_FEATURE));
        boolean backgroundOn = enabled && consent.background();
        history.setEnabled(canRequest && source.supports(HealthConnectSource.HISTORY_FEATURE));
        sync.setEnabled(usable && !syncing);
        date.setEnabled(usable && !syncing);
        String state = !signedIn ? "Sign in to set up Health." : !available ? "Health Connect is unavailable."
            : enabled ? "Health is on." : "Health is off.";
        if (page != null) {
            showState(signedIn, enabled, available, canToggle, canRequest, canBackground, backgroundOn, state);
            return;
        }
        toggle.setEnabled(canToggle);
        toggle.setText(enabled ? "Turn Health off" : "Turn Health on");
        basic.setEnabled(canRequest);
        background.setEnabled(canBackground);
        background.setText(backgroundOn ? "Turn background sync off" : "Allow daily background sync");
        status.setText(state);
    }

    /** The v12 page for the same state: the notice says it; the controls follow the old buttons' rules. */
    private void showState(boolean signedIn, boolean enabled, boolean available, boolean canToggle, boolean canRequest,
            boolean canBackground, boolean backgroundOn, String state) {
        boolean on = enabled && available;
        notice.set(on ? V12NativePage.Tone.SUCCESS : V12NativePage.Tone.NEUTRAL, state.substring(0, state.length() - 1),
            !signedIn || (enabled && !available) ? "" : enabled
                ? "Lemma reads daily totals for steps, sleep and exercise."
                : available ? "Lemma can read daily totals for steps, sleep and exercise through Health Connect once you allow it."
                : "Health Connect is not available on this phone.");
        V12NativePage.say(status, "");
        setUp.setEnabled(canToggle);
        turnOff.setEnabled(canToggle);
        allow.setEnabled(enabled ? canRequest : canToggle);
        binding = true;
        backgroundSwitch.setChecked(backgroundOn);
        backgroundSwitch.setEnabled(canBackground);
        binding = false;
        for (View view : reviewViews) view.setVisibility(reviewing ? View.VISIBLE : View.GONE);
        for (View view : mainViews) view.setVisibility(reviewing ? View.GONE : View.VISIBLE);
        for (View view : offViews) view.setVisibility(!reviewing && !enabled ? View.VISIBLE : View.GONE);
        for (View view : onViews) view.setVisibility(!reviewing && enabled ? View.VISIBLE : View.GONE);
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
            HealthSync.Result result = task.syncManual(owner, day, consent, epoch, Clock.systemDefaultZone());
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
