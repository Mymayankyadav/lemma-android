package io.github.mymayankyadav.lemma.health;

import android.app.Activity;
import android.os.Bundle;
import android.widget.ScrollView;
import android.widget.TextView;

public final class HealthPrivacyActivity extends Activity {
    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle("Health Connect privacy");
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
}
