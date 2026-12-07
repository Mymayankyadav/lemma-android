package io.github.mymayankyadav.lemma.lookup;

import android.app.Activity;
import android.os.Bundle;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletionException;

import io.github.mymayankyadav.lemma.gateway.AndroidLifeGateway.UpdateRequired;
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
        var scroll = new ScrollView(this);
        scroll.addView(details);
        sheet.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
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
        UUID id = data == null || !"lemma-lookup".equals(data.getScheme()) || !"approval".equals(data.getAuthority())
                || data.getPathSegments().size() != 1 || data.getQuery() != null || data.getFragment() != null
                ? null : LookupService.readUuid(data.getLastPathSegment());
        var gateway = LookupService.runtime();
        if (id == null || gateway == null) {
            unavailable(null);
            return;
        }
        requested = true;
        long requestVersion = ++attempt;
        details.setText("Loading request…");
        try {
            gateway.pending(id).whenComplete((review, error) -> runOnUiThread(() -> {
                if (!current(gateway, requestVersion)) return;
                if (error != null || review == null || !review.isCurrent()) {
                    unavailable(error);
                    return;
                }
                var request = review.request();
                if (!id.equals(request.id()) || request.mode() != Mode.LOOKUP || !Instant.now().isBefore(request.expires())) {
                    unavailable(null);
                    return;
                }
                String label = request.label().replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", " ").trim();
                if (label.isEmpty()) {
                    unavailable(null);
                    return;
                }
                details.setText(label + "\n\n" + String.join("\n", request.sources()));
                allow.setText("Allow " + request.minutes() + " min");
                allow.setEnabled(true);
                allow.setOnClickListener(ignored -> approve(gateway, review, requestVersion));
            }));
        } catch (RuntimeException unavailable) {
            unavailable(unavailable);
        }
    }

    private void approve(LookupService.Runtime gateway, LookupService.Review review, long requestVersion) {
        if (!allow.isEnabled() || !current(gateway, requestVersion)) return;
        var request = review.request();
        if (!review.isCurrent() || !Instant.now().isBefore(request.expires())) {
            unavailable(null);
            return;
        }
        allow.setEnabled(false);
        if (!LookupService.notificationsAvailable(this)) {
            details.setText("Allow Lemma notifications before starting a lookup window.");
            return;
        }
        details.setText("Approving lookup…");
        try {
            review.confirm().get().whenComplete((approved, error) -> runOnUiThread(() -> {
                if (!current(gateway, requestVersion)) {
                    if (approved != null) approved.discard();
                    return;
                }
                if (error != null || approved == null || !request.id().equals(approved.requestId())
                        || approved.approval().minutes() != request.minutes()
                        || !request.client().equals(approved.approval().permit().client())
                        || !LookupService.startFromReview(this, approved)) {
                    if (approved != null) approved.discard();
                    unavailable(error);
                    return;
                }
                finish();
            }));
        } catch (RuntimeException unavailable) {
            unavailable(unavailable);
        }
    }

    private boolean current(LookupService.Runtime gateway, long requestVersion) {
        return gateway == LookupService.runtime() && requestVersion == attempt && resumed && !isFinishing() && hasWindowFocus()
                && LookupService.unlocked(this);
    }

    private void unavailable(Throwable error) {
        while (error instanceof CompletionException && error.getCause() != null) error = error.getCause();
        allow.setEnabled(false);
        details.setText(error instanceof UpdateRequired ? "This feature needs a Lemma update."
                : "This lookup request is unavailable.");
    }
}
