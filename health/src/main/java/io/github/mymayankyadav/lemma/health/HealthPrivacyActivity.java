package io.github.mymayankyadav.lemma.health;

import android.app.Activity;
import android.os.Bundle;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

public final class HealthPrivacyActivity extends Activity {
    private boolean v12;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle("Health Connect privacy");
        v12 = V12NativePage.enabled(this);
        if (v12) {
            showV12();
            return;
        }
        TextView disclosure = new TextView(this);
        int padding = (int) (24 * getResources().getDisplayMetrics().density);
        disclosure.setPadding(padding, padding, padding, padding);
        disclosure.setTextSize(16);
        disclosure.setText("Health starts off. When you turn it on and give Health Connect access, "
            + "Lemma reads daily totals for steps, sleep and exercise. Synced totals are stored in your Lemma account.\n\n"
            + "Background sync and older history each require separate permission. Turning Health off stops new "
            + "reads and uploads. You can also review or revoke access in Health Connect settings.");
        ScrollView scroll = new ScrollView(this);
        scroll.addView(disclosure);
        setContentView(scroll);
    }

    /** VP09 (frame native-health-privacy): the same disclosure, with its three separate choices as facts. */
    private void showV12() {
        V12NativePage page = new V12NativePage(this);
        LinearLayout reads = page.card(page.section("What Lemma reads"));
        page.paragraph(reads, "When you turn Health on and give Health Connect access, Lemma reads daily totals for "
            + "steps, sleep and exercise. Synced totals are stored in your Lemma account.");
        page.fact(reads, "Initial state", "Off");
        page.fact(reads, "Background sync", "Separate permission");
        page.fact(reads, "Older history", "Separate permission");
        LinearLayout control = page.card(page.section("Control access"));
        page.paragraph(control, "Turning Health off stops new reads and uploads. You can also review or revoke access in "
            + "Health Connect settings.");
        page.start(control, page.primary("Back to Health Connect", null, this::finish));
        setContentView(page.scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (v12 != V12NativePage.enabled(this)) recreate();
    }
}
