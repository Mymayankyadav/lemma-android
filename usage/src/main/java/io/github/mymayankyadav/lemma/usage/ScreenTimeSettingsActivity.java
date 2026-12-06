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
    private static final String OWNER = "owner";
    private record App(String id, String label) {}

    private UsageHost host;
    private UsageSettings settings;
    private String owner;
    private TextView status;
    private Button toggle;
    private Button permission;
    private Button choose;

    public static Intent forOwner(Activity activity, String owner) {
        return new Intent(activity, ScreenTimeSettingsActivity.class).putExtra(OWNER, owner);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle("Screen time");
        if (getApplication() instanceof UsageHost application) {
            host = application;
            owner = state == null ? getIntent().getStringExtra(OWNER) : state.getString(OWNER);
            if (owner != null && !owner.isEmpty()) settings = new UsageSettings(this, owner);
        }
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (24 * getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding, padding, padding);
        TextView disclosure = new TextView(this);
        disclosure.setText("When you turn on Screen time, Lemma syncs daily minutes by app category "
            + "and separate totals for any apps you choose. Pending daily totals stay on this phone until they sync.");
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
        state.putString(OWNER, owner);
        super.onSaveInstanceState(state);
    }

    @Override protected void onResume() {
        super.onResume();
        refresh();
    }

    private boolean current() {
        return owner != null && !owner.isEmpty() && owner.equals(host.usageOwnerId());
    }

    private boolean refresh() {
        boolean signedIn = settings != null && current();
        boolean supported = UsageSettings.supported();
        boolean enabled = signedIn && supported && settings.enabled();
        boolean scheduled = signedIn && supported && UsageSettings.restore(this);
        boolean access = enabled && settings.access();
        if (enabled) settings.schedulePendingSync(this);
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
        return access;
    }

    private void toggle() {
        if (settings == null || !current() || !UsageSettings.supported()) return;
        boolean enable = !settings.enabled();
        settings.setEnabled(enable, LocalDate.now());
        boolean access = refresh();
        if (enable && !access) askForAccess();
    }

    private void askForAccess() {
        if (settings == null || !current() || !settings.enabled()) return;
        try {
            startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS));
        } catch (ActivityNotFoundException unavailable) {
            status.setText("Android Usage Access settings are unavailable.");
        }
    }

    private void chooseApps() {
        if (settings == null || !current() || !settings.enabled()) return;
        Set<String> selected = settings.apps();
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
                if (current() && settings.enabled() && !settings.setApps(selected)) {
                    status.setText("Choose up to " + UsageSettings.MAX_APPS + " apps with valid package names.");
                }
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
