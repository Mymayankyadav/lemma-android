package io.github.mymayankyadav.lemma.lookup;

import android.app.Activity;
import android.os.Bundle;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.time.Instant;
import java.util.UUID;

import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.AccessRequest;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode;

/** The notification is a pointer to a pending request. Only an unlocked owner's tap starts the window. */
public final class LookupApprovalActivity extends Activity {
    private TextView details;
    private Button allow;
    private boolean resumed;
    private long attempt;
    private boolean requested;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        var sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(24 * getResources().getDisplayMetrics().density);
        sheet.setPadding(padding, padding, padding, padding);
        var heading = new TextView(this);
        heading.setText("Allow Claude to read?");
        heading.setTextSize(22);
        sheet.addView(heading);
        details = new TextView(this);
        sheet.addView(details);
        allow = new Button(this);
        allow.setText("Allow");
        allow.setEnabled(false);
        sheet.addView(allow);
        var cancel = new Button(this);
        cancel.setText("Not now");
        cancel.setOnClickListener(ignored -> finish());
        sheet.addView(cancel);
        setContentView(sheet);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        requested = false;
        loadOnFocus();
    }

    @Override protected void onPause() {
        resumed = false;
        attempt++;
        requested = false;
        allow.setEnabled(false);
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) loadOnFocus();
        else {
            attempt++;
            requested = false;
            if (allow != null) allow.setEnabled(false);
        }
    }

    private void loadOnFocus() {
        if (!resumed || requested || !hasWindowFocus()) return;
        if (!LookupService.unlocked(this)) {
            details.setText("Unlock to let Claude read");
            return;
        }
        var data = getIntent().getData();
        UUID id = data == null || !"lemma-lookup".equals(data.getScheme()) || !"approval".equals(data.getHost())
                ? null : LookupService.readUuid(data.getLastPathSegment());
        var gateway = LookupService.runtime();
        if (id == null || gateway == null) {
            unavailable();
            return;
        }
        requested = true;
        long requestVersion = ++attempt;
        details.setText("Loading request…");
        try {
            gateway.pending(id).whenComplete((request, error) -> runOnUiThread(() -> {
                if (!current(requestVersion)) return;
                if (error != null || request == null || !id.equals(request.id()) || request.mode() != Mode.LOOKUP
                        || !Instant.now().isBefore(request.expires())) {
                    unavailable();
                    return;
                }
                details.setText(request.label() + "\n" + String.join(", ", request.sources()) + "\n"
                        + request.minutes() + " minutes");
                allow.setText("Allow " + request.minutes() + " min");
                allow.setEnabled(true);
                allow.setOnClickListener(ignored -> approve(gateway, request, requestVersion));
            }));
        } catch (RuntimeException unavailable) {
            unavailable();
        }
    }

    private void approve(LookupService.Runtime gateway, AccessRequest request, long requestVersion) {
        if (!current(requestVersion) || !Instant.now().isBefore(request.expires())) return;
        allow.setEnabled(false);
        if (!LookupService.notificationsAvailable(this)) {
            details.setText("Allow Lemma notifications before starting a lookup window.");
            return;
        }
        try {
            gateway.approve(request).whenComplete((approved, error) -> runOnUiThread(() -> {
                if (!current(requestVersion)) {
                    if (approved != null) approved.releaseUnused().run();
                    return;
                }
                if (error != null || approved == null || approved.approval().minutes() != request.minutes()
                        || !request.client().equals(approved.approval().permit().client())
                        || !LookupService.startFromReview(this, approved)) {
                    if (approved != null) approved.releaseUnused().run();
                    unavailable();
                    return;
                }
                finish();
            }));
        } catch (RuntimeException unavailable) {
            unavailable();
        }
    }

    private boolean current(long requestVersion) {
        return requestVersion == attempt && resumed && !isFinishing() && hasWindowFocus()
                && LookupService.unlocked(this);
    }

    private void unavailable() {
        allow.setEnabled(false);
        details.setText("This lookup request is unavailable.");
    }
}
