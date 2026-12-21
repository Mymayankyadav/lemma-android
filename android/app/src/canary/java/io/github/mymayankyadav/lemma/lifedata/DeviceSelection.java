package io.github.mymayankyadav.lemma.lifedata;

import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.activity.ComponentActivity;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;
import androidx.lifecycle.LifecycleOwner;
import io.github.mymayankyadav.lemma.usage.UsageSettings;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Choose a target locally before the separate device-source consent and OS permission checks. */
final class DeviceSelection implements AutoCloseable, LifecycleEventObserver {
    record Target(String app, CanaryDeviceMeasures.Area area) {
        @Override public String toString() { return "Local target"; }
    }
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ComponentActivity host;
    private final LocalMeasureRequest call;
    private final DeviceMeasures.Scope scope;
    private final BooleanSupplier current;
    private final long deadline = SystemClock.elapsedRealtime() + 60_000;
    private Consumer<Target> done;
    private AlertDialog dialog;
    private String selectedApp;
    private EditText latitude, longitude, radius;
    private Target selection;

    DeviceSelection(ComponentActivity host, LocalMeasureRequest call, DeviceMeasures.Scope scope,
            BooleanSupplier current, Consumer<Target> done) {
        this.host = host;
        this.call = call;
        this.scope = scope;
        this.current = current;
        this.done = done;
    }

    void show() {
        try {
            if (!live()) { close(); return; }
            var builder = new AlertDialog.Builder(host).setNegativeButton("Cancel", null)
                .setPositiveButton("Continue", null);
            if (DeviceMeasures.APP.equals(scope.measureId())) {
                UsageSettings settings = new UsageSettings(host, call.identity().owner());
                if (!UsageSettings.supported() || !settings.access() || settings.apps().isEmpty()) {
                    close();
                    return;
                }
                String[] choices = settings.apps().toArray(new String[0]);
                java.util.Arrays.sort(choices);
                builder.setTitle("Choose an app for " + scope.alias()).setSingleChoiceItems(choices, -1,
                        (view, index) -> selectedApp = choices[index]);
            } else {
                var body = new LinearLayout(host);
                body.setOrientation(LinearLayout.VERTICAL);
                body.setPadding(32, 24, 32, 24);
                body.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
                var help = new TextView(host);
                help.setText("Enter the centre of a coarse area. These coordinates stay on this phone. " +
                    "Only a one-time match can be shared after your confirmation.");
                body.addView(help);
                latitude = field(body, "Latitude from −90 to 90", true);
                longitude = field(body, "Longitude from −180 to 180", true);
                radius = field(body, "Radius in km from 2 to 100", false);
                var scroll = new ScrollView(host);
                scroll.addView(body);
                builder.setTitle("Choose an area for " + scope.alias()).setView(scroll);
            }
            dialog = builder.create();
            dialog.setOwnerActivity(host);
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            dialog.setOnDismissListener(view -> { if (selection == null) close(); });
            dialog.setOnShowListener(view -> {
                var button = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
                button.setFilterTouchesWhenObscured(true);
                button.setOnClickListener(control -> {
                    if (!control.hasWindowFocus() || !live()) { close(); return; }
                    if (radius == null) {
                        if (selectedApp == null) return;
                        selection = new Target(selectedApp, null);
                    } else {
                        try {
                            selection = new Target(null, new CanaryDeviceMeasures.Area("your chosen area",
                                    Double.parseDouble(latitude.getText().toString()),
                                    Double.parseDouble(longitude.getText().toString()),
                                    Math.multiplyExact(1_000, Integer.parseInt(radius.getText().toString()))));
                        } catch (IllegalArgumentException | ArithmeticException invalid) {
                            radius.setError("Check both coordinates and enter a whole number of kilometres from 2 to 100.");
                            return;
                        }
                    }
                    dialog.dismiss();
                    main.post(this::afterDismiss);
                });
            });
            host.getLifecycle().addObserver(this);
            dialog.show();
            main.postDelayed(this::close, 60_000);
        } catch (RuntimeException unavailable) { close(); }
    }

    private EditText field(LinearLayout body, String label, boolean signed) {
        var field = new EditText(host);
        field.setHint(label);
        field.setInputType(InputType.TYPE_CLASS_NUMBER | (signed ?
            InputType.TYPE_NUMBER_FLAG_SIGNED | InputType.TYPE_NUMBER_FLAG_DECIMAL : 0));
        field.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(18)});
        field.setSaveEnabled(false);
        field.setLongClickable(false);
        body.addView(field);
        return field;
    }

    private boolean live() {
        return done != null && current.getAsBoolean() && System.currentTimeMillis() < call.expiresAt() &&
                SystemClock.elapsedRealtime() < deadline && !host.isFinishing() && !host.isDestroyed() &&
                host.getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.RESUMED);
    }

    private void afterDismiss() {
        if (!live()) { close(); return; }
        if (!host.hasWindowFocus()) { main.postDelayed(this::afterDismiss, 50); return; }
        finish(selection);
    }

    @Override public void onStateChanged(LifecycleOwner owner, Lifecycle.Event event) {
        if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_DESTROY) close();
    }

    private void finish(Target target) {
        Consumer<Target> callback = done;
        if (callback == null) return;
        done = null;
        main.removeCallbacksAndMessages(null);
        host.getLifecycle().removeObserver(this);
        if (dialog != null) {
            dialog.setOnDismissListener(null);
            dialog.dismiss();
        }
        if (latitude != null) latitude.getText().clear();
        if (longitude != null) longitude.getText().clear();
        if (radius != null) radius.getText().clear();
        selection = null;
        selectedApp = null;
        callback.accept(target);
    }

    @Override public void close() { finish(null); }
}
