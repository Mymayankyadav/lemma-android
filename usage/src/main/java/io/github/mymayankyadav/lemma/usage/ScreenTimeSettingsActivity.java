package io.github.mymayankyadav.lemma.usage;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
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
    private static final String DISCLOSURE = "When you turn on Screen time, Lemma syncs daily minutes by app category "
        + "and separate totals for any apps you choose. Pending daily totals stay on this phone until they sync.";
    private record App(String id, String label) {}

    private UsageHost host;
    private UsageSettings settings;
    private String owner;
    private TextView status;
    private Button toggle;
    private Button permission;
    private Button choose;
    /** VP09: the v12 page (lemma-control assets-v12 frames native-screen-time*); null with the v12 look off. */
    private V12NativePage page;
    private V12NativePage.Notice notice;
    private V12NativePage.Row accessRow;
    private V12NativePage.Row turnOff;
    private TextView chosen;
    private View off;
    private View[] on;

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
        if (V12NativePage.enabled(this)) showV12();
        else show();
    }

    private void show() {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (24 * getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding, padding, padding);
        TextView disclosure = new TextView(this);
        disclosure.setText(DISCLOSURE);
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

    /** The same controls on the v12 page: Screen time off (native-screen-time) and on (native-screen-time-enabled). */
    private void showV12() {
        page = new V12NativePage(this);
        page.kicker("Phone data");
        notice = page.notice(page.body, V12NativePage.Glyph.CLOCK, V12NativePage.Tone.NEUTRAL, "", "");
        permission = notice.action(page.secondary("Open Android Usage Access", null, this::askForAccess));
        status = page.status(page.body);

        LinearLayout setUp = page.card(page.section("Set up Usage Access"));
        page.paragraph(setUp, DISCLOSURE);
        toggle = page.start(setUp, page.primary("Turn Screen time on", V12NativePage.Glyph.SHIELD, this::toggle));
        off = section(setUp);

        LinearLayout apps = page.card(page.section("Show individual apps"));
        page.paragraph(apps, "Choose apps whose daily minutes sync separately from their category.");
        choose = page.full(apps, page.primary("Choose apps", null, this::chooseApps));

        LinearLayout totals = page.card(page.section("Daily totals"));
        page.fact(totals, "Category totals", "All apps grouped by category");
        chosen = page.fact(totals, "Shown separately", "");

        LinearLayout connection = page.rows(page.section("Connection"));
        accessRow = page.row(connection, V12NativePage.Glyph.CLOCK, false, "Android Usage Access",
            "Allow or remove Lemma's access in Android settings", this::askForAccess);
        turnOff = page.row(connection, V12NativePage.Glyph.CLOCK, false, "Turn Screen time off",
            "Stop syncing daily minutes", this::toggle);
        on = new View[] {section(apps), section(totals), section(connection)};
        setContentView(page.scroll);
    }

    private static View section(View content) {
        return (View) content.getParent().getParent();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString(OWNER, owner);
        super.onSaveInstanceState(state);
    }

    @Override protected void onResume() {
        super.onResume();
        if ((page != null) != V12NativePage.enabled(this)) {
            recreate();
            return;
        }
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
        permission.setEnabled(enabled);
        choose.setEnabled(enabled);
        String state;
        if (!signedIn) state = "Sign in to set up Screen time.";
        else if (!supported) state = "Screen time requires Android 9 or later.";
        else if (!enabled) state = "Screen time is off.";
        else if (!access) state = "Allow Usage Access in Android settings.";
        else if (scheduled) state = "Daily Screen time sync is scheduled.";
        else state = "Daily Screen time sync could not be scheduled.";
        if (page != null) {
            showState(signedIn && supported, enabled, access, scheduled, state);
            return access;
        }
        toggle.setText(enabled ? "Turn Screen time off" : "Turn Screen time on");
        status.setText(state);
        return access;
    }

    /** The v12 page for the same state: the notice says it; the controls follow the old buttons' rules. */
    private void showState(boolean usable, boolean enabled, boolean access, boolean scheduled, String state) {
        String title = state.substring(0, state.length() - 1);
        if (!enabled) {
            notice.set(V12NativePage.Tone.NEUTRAL, title, usable
                ? "Daily category totals can sync once Android Usage Access is granted." : "");
        } else if (!access) {
            notice.set(V12NativePage.Tone.NEUTRAL, title, "Screen time is on. Lemma needs Usage Access to read daily minutes.");
        } else {
            notice.set(scheduled ? V12NativePage.Tone.SUCCESS : V12NativePage.Tone.NEUTRAL, "Screen time is on",
                state);
        }
        permission.setVisibility(enabled && !access ? View.VISIBLE : View.GONE);
        V12NativePage.say(status, "");
        accessRow.setEnabled(enabled);
        turnOff.setEnabled(usable);
        int apps = enabled ? settings.apps().size() : 0;
        chosen.setText(apps == 0 ? "None" : apps == 1 ? "1 app" : apps + " apps");
        off.setVisibility(enabled ? View.GONE : View.VISIBLE);
        for (View view : on) view.setVisibility(enabled ? View.VISIBLE : View.GONE);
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
