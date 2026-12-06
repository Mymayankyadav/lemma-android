package io.github.mymayankyadav.lemma.usage;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.text.Collator;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;

public final class ScreenTimeSettingsActivity extends Activity {
    private record App(String id, String label) {}

    private UsageHost host;
    private UsageConsent consent;
    private UsageStatsSource source;
    private String owner;
    private TextView status;
    private Button toggle;
    private Button permission;
    private Button choose;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle("Screen time");
        if (getApplication() instanceof UsageHost application) {
            host = application;
            owner = state == null ? host.usageOwnerId() : state.getString("owner");
            if (owner != null) consent = new UsageConsent(this, owner);
        }
        source = new UsageStatsSource(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (24 * getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding, padding, padding);
        TextView disclosure = new TextView(this);
        disclosure.setText("When you turn on Screen time, Lemma syncs daily minutes by app category "
            + "and separate totals for any apps you choose.");
        content.addView(disclosure);
        status = new TextView(this);
        content.addView(status);
        toggle = add(content, "Turn Screen time on", this::toggle);
        permission = add(content, "Open Android Usage Access", this::askForAccess);
        choose = add(content, "Choose apps", this::chooseApps);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        setContentView(scroll);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("owner", owner);
        super.onSaveInstanceState(state);
    }

    @Override protected void onResume() {
        super.onResume();
        refresh();
    }

    private boolean current() {
        return owner != null && !owner.isEmpty() && owner.equals(host.usageOwnerId());
    }

    private void refresh() {
        boolean signedIn = current();
        boolean supported = UsageStatsSource.supported();
        boolean enabled = signedIn && supported && consent.enabled();
        boolean scheduled = false;
        if (signedIn && supported) {
            if (consent.hasAnyOptIn()) {
                scheduled = DailyUsageJob.schedule(this);
            } else {
                DailyUsageJob.cancel(this);
            }
        }
        boolean access = enabled && source.hasUsageAccess();
        toggle.setEnabled(signedIn && supported);
        toggle.setText(enabled ? "Turn Screen time off" : "Turn Screen time on");
        permission.setEnabled(enabled);
        choose.setEnabled(enabled);
        if (!signedIn) status.setText("Sign in to set up Screen time.");
        else if (!supported) status.setText("Screen time requires Android 9 or later.");
        else if (!enabled) status.setText("Screen time is off.");
        else if (!access) status.setText("Allow Usage Access in Android settings.");
        else if (scheduled) status.setText("Daily Screen time sync is scheduled.");
        else status.setText("Daily Screen time sync could not be scheduled.");
    }

    private void toggle() {
        if (!current() || !UsageStatsSource.supported()) return;
        boolean enable = !consent.enabled();
        consent.setEnabled(enable, LocalDate.now());
        refresh();
        if (enable && !source.hasUsageAccess()) askForAccess();
    }

    private void askForAccess() {
        if (!current() || !consent.enabled()) return;
        try {
            startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS));
        } catch (ActivityNotFoundException unavailable) {
            status.setText("Android Usage Access settings are unavailable.");
        }
    }

    private void chooseApps() {
        if (!current() || !consent.enabled()) return;
        Set<String> selected = consent.apps();
        PackageManager packages = getPackageManager();
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        TreeMap<String, String> labels = new TreeMap<>();
        for (ResolveInfo entry : packages.queryIntentActivities(launcher, 0)) {
            labels.put(entry.activityInfo.packageName, entry.loadLabel(packages).toString());
        }
        selected.forEach(id -> labels.putIfAbsent(id, id));
        List<App> apps = new ArrayList<>();
        labels.forEach((id, label) -> apps.add(new App(id, label)));
        Collator collation = Collator.getInstance();
        apps.sort((a, b) -> collation.compare(a.label(), b.label()));
        CharSequence[] names = new CharSequence[apps.size()];
        boolean[] checked = new boolean[apps.size()];
        for (int i = 0; i < apps.size(); i++) {
            names[i] = apps.get(i).label();
            checked[i] = selected.contains(apps.get(i).id());
        }
        new AlertDialog.Builder(this).setTitle("Apps with separate daily totals")
            .setMultiChoiceItems(names, checked, (dialog, i, visible) -> {
                if (visible) selected.add(apps.get(i).id());
                else selected.remove(apps.get(i).id());
            })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save", (dialog, which) -> {
                if (current() && consent.enabled()) consent.setApps(selected);
            }).show();
    }

    private Button add(LinearLayout content, String label, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(view -> action.run());
        content.addView(button);
        return button;
    }
}
