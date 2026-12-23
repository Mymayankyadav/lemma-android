package io.github.mymayankyadav.lemma.lifedata;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import io.github.mymayankyadav.lemma.LemmaEntrance;
import io.github.mymayankyadav.lemma.R;
import io.github.mymayankyadav.lemma.browser.activity.LocalSites;
import io.github.mymayankyadav.lemma.browser.journey.JourneyAccess;
import io.github.mymayankyadav.lemma.V12NativePage;
import io.github.mymayankyadav.lemma.health.HealthSettings;
import io.github.mymayankyadav.lemma.mail.ImscMailJob;
import io.github.mymayankyadav.lemma.usage.ScreenTimeSettingsActivity;
import io.github.mymayankyadav.lemma.usage.UsageSettings;
import java.util.function.Function;

/** Opens native phone data settings for the active Lemma owner. */
public final class CanaryPhoneDataActivity extends Activity {
    private LifeDataSessionClient sessions;
    private boolean showSites;
    private AutoCloseable journeySubscription;
    private View sources;
    private View signIn;
    private String displayedOwner;
    /** VP09: the v12 page (lemma-control assets-v12 frame native-phone-data); null with the v12 look off. */
    private V12NativePage page;
    private View permissions;
    private V12NativePage.Row health;
    private V12NativePage.Row usage;
    private V12NativePage.Row mail;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        sessions = new LifeDataSessionClient(this);
        showSites = LocalSites.settingsAvailable();
        if (V12NativePage.enabled(this)) showV12();
        else show();
    }

    private void show() {
        LinearLayout content = column();
        int padding = Math.round(24 * getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding, padding, padding);
        TextView title = new TextView(this);
        title.setText(R.string.phone_data_title);
        title.setTextSize(24);
        content.addView(title);

        LinearLayout sources = column();
        addButton(sources, R.string.phone_data_health, this::openHealth);
        addButton(sources, R.string.phone_data_usage, this::openUsage);
        if (showSites) addButton(sources, R.string.phone_data_websites, this::openSites);
        addButton(sources, R.string.phone_data_mail, this::openMail);
        content.addView(sources);
        this.sources = sources;

        LinearLayout signIn = column();
        TextView message = new TextView(this);
        message.setText(R.string.phone_data_sign_in);
        signIn.addView(message);
        addButton(signIn, R.string.phone_data_open_lemma, this::openLemma);
        content.addView(signIn);
        this.signIn = signIn;

        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        setContentView(scroll);
    }

    /** The sources as rows with their state, the permissions notice, and a notice to sign in. */
    private void showV12() {
        page = new V12NativePage(this);
        page.kicker(getString(R.string.phone_data_kicker));
        LinearLayout rows = page.rows(page.section(getString(R.string.phone_data_sources)));
        health = page.row(rows, V12NativePage.Glyph.PULSE, true, getString(R.string.phone_data_health), "", this::openHealth);
        usage = page.row(rows, V12NativePage.Glyph.CLOCK, false, getString(R.string.phone_data_usage), "", this::openUsage);
        if (showSites) {
            page.row(rows, V12NativePage.Glyph.LINK, false, getString(R.string.phone_data_websites),
                getString(R.string.phone_data_websites_meta), this::openSites);
        }
        mail = page.row(rows, V12NativePage.Glyph.MAIL, false, getString(R.string.phone_data_mail), "", this::openMail);
        sources = (View) rows.getParent().getParent();
        permissions = page.notice(page.body, V12NativePage.Glyph.SHIELD, V12NativePage.Tone.NEUTRAL,
            getString(R.string.phone_data_permissions_title), getString(R.string.phone_data_permissions)).view;
        V12NativePage.Notice signedOut = page.notice(page.body, V12NativePage.Glyph.SHIELD, V12NativePage.Tone.NEUTRAL,
            getString(R.string.phone_data_signed_out), getString(R.string.phone_data_sign_in));
        signedOut.action(page.primary(getString(R.string.phone_data_open_lemma), null, this::openLemma));
        signIn = signedOut.view;
        setContentView(page.scroll);
    }

    @Override protected void onStart() {
        super.onStart();
        journeySubscription = JourneyAccess.observe(() -> runOnUiThread(() -> {
            if (journeySubscription != null && !isFinishing() && !isDestroyed() &&
                    showSites != LocalSites.settingsAvailable()) recreate();
        }));
    }

    @Override protected void onStop() {
        try { if (journeySubscription != null) journeySubscription.close(); }
        catch (Exception ignored) { /* No credentials or content are retained by the listener. */ }
        journeySubscription = null;
        super.onStop();
    }

    @Override protected void onResume() {
        super.onResume();
        if ((page != null) != V12NativePage.enabled(this) || showSites != LocalSites.settingsAvailable()) {
            recreate();
            return;
        }
        showForOwner(sessions.ownerId());
    }

    private void showForOwner(String owner) {
        displayedOwner = owner;
        sources.setVisibility(owner == null ? View.GONE : View.VISIBLE);
        signIn.setVisibility(owner == null ? View.VISIBLE : View.GONE);
        if (page == null) return;
        permissions.setVisibility(owner == null ? View.GONE : View.VISIBLE);
        if (owner == null) return;
        health.meta.setText(getString(R.string.phone_data_health_meta, getString(HealthSettings.enabled(this, owner)
            ? R.string.phone_data_on : R.string.phone_data_off)));
        usage.meta.setText(getString(R.string.phone_data_usage_meta, getString(!UsageSettings.supported()
            ? R.string.phone_data_needs_android_9
            : new UsageSettings(this, owner).enabled() ? R.string.phone_data_on : R.string.phone_data_off)));
        mail.meta.setText(getString(R.string.phone_data_mail_meta, getString(ImscMailJob.isConnected(this)
            ? R.string.phone_data_connected : R.string.phone_data_disconnected)));
    }

    private void openHealth() {
        openSettings(owner -> HealthSettings.intent(this, owner));
    }

    @Override protected void onPause() {
        LocalSites.dismiss(this);
        super.onPause();
    }

    private void openSites() {
        String owner = sessions.ownerId();
        if (canOpenSettings(displayedOwner, owner)) LocalSites.settings(this, owner);
        else showForOwner(owner);
    }

    private void openUsage() {
        openSettings(owner -> ScreenTimeSettingsActivity.forOwner(this, owner));
    }

    private void openMail() {
        openSettings(owner -> CanaryMailModule.settingsIntent(this, owner));
    }

    private void openLemma() {
        startActivity(new Intent(this, LemmaEntrance.class).setAction(Intent.ACTION_MAIN));
        finish();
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
