package io.github.mymayankyadav.lemma.lifedata;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import io.github.mymayankyadav.lemma.MainActivity;
import io.github.mymayankyadav.lemma.R;
import io.github.mymayankyadav.lemma.health.HealthSettings;
import io.github.mymayankyadav.lemma.usage.ScreenTimeSettingsActivity;
import java.util.function.Function;

/** Opens native phone data settings for the active Lemma owner. */
public final class CanaryPhoneDataActivity extends Activity {
    private LifeDataSessionClient sessions;
    private LinearLayout sources;
    private LinearLayout signIn;
    private String displayedOwner;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        sessions = new LifeDataSessionClient(this);

        LinearLayout content = column();
        int padding = Math.round(24 * getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding, padding, padding);
        TextView title = new TextView(this);
        title.setText(R.string.phone_data_title);
        title.setTextSize(24);
        content.addView(title);

        sources = column();
        addButton(sources, R.string.phone_data_health,
            () -> openSettings(owner -> HealthSettings.intent(this, owner)));
        addButton(sources, R.string.phone_data_usage,
            () -> openSettings(owner -> ScreenTimeSettingsActivity.forOwner(this, owner)));
        addButton(sources, R.string.phone_data_mail,
            () -> openSettings(owner -> CanaryMailModule.settingsIntent(this, owner)));
        content.addView(sources);

        signIn = column();
        TextView message = new TextView(this);
        message.setText(R.string.phone_data_sign_in);
        signIn.addView(message);
        addButton(signIn, R.string.phone_data_open_lemma, () -> {
            startActivity(new Intent(this, MainActivity.class));
            finish();
        });
        content.addView(signIn);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        setContentView(scroll);
    }

    @Override protected void onResume() {
        super.onResume();
        showForOwner(sessions.ownerId());
    }

    private void showForOwner(String owner) {
        displayedOwner = owner;
        sources.setVisibility(owner == null ? View.GONE : View.VISIBLE);
        signIn.setVisibility(owner == null ? View.VISIBLE : View.GONE);
    }

    private void openSettings(Function<String, Intent> settings) {
        String owner = sessions.ownerId();
        if (!canOpenSettings(displayedOwner, owner)) {
            showForOwner(owner);
            return;
        }
        startActivity(settings.apply(owner));
    }

    static boolean canOpenSettings(String displayedOwner, String currentOwner) {
        return currentOwner != null && currentOwner.equals(displayedOwner);
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private void addButton(LinearLayout content, int label, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setOnClickListener(view -> action.run());
        content.addView(button);
    }
}
