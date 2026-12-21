package io.github.mymayankyadav.lemma.lifedata;

import static io.github.mymayankyadav.lemma.lifedata.DeviceMeasures.*;

import android.Manifest;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationManager;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.MainThread;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;
import androidx.lifecycle.LifecycleOwner;
import io.github.mymayankyadav.lemma.R;
import io.github.mymayankyadav.lemma.usage.AppTotals;
import io.github.mymayankyadav.lemma.usage.UsageSettings;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Native only. A host binds an already selected alias to its local target and live goal or step. */
public final class CanaryDeviceMeasures implements DeviceMeasures.Port, LifecycleEventObserver {
    /** Host-provided reference area, never a reading from Android or a web-supplied target. */
    public static final class Area {
        private final double north, east;
        private final int radius;
        private final String name;
        public Area(String name, double north, double east, int radius) {
            if (name == null || name.isEmpty() || name.length() > 64 || name.chars().anyMatch(Character::isISOControl)
                    || !Double.isFinite(north) || Math.abs(north) > 90 || !Double.isFinite(east)
                    || Math.abs(east) > 180 || radius < 2000 || radius > 100_000)
                throw new IllegalArgumentException("Invalid area");
            this.name = name;
            this.north = north;
            this.east = east;
            this.radius = radius;
        }
    }

    private final ComponentActivity activity;
    private final Identity owner;
    private final Scope scope;
    private final String selectedApp;
    private final Area area;
    private final LifeDataSessionClient sessions;
    private final BooleanSupplier current, feature;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final DeviceMeasures source = new DeviceMeasures(this);
    private AlertDialog dialog;
    private CancellationSignal pending;
    private ActivityResultLauncher<String[]> permission;
    private boolean waitingForPermission;
    private BooleanSupplier appAccess;
    private Consumer<Boolean> choice;

    @MainThread
    CanaryDeviceMeasures(ComponentActivity activity, Identity owner, Scope scope, String selectedApp, Area area,
            BooleanSupplier feature, BooleanSupplier current) {
        this.activity = activity;
        this.owner = owner;
        this.scope = scope;
        this.selectedApp = selectedApp;
        this.area = area;
        this.feature = feature;
        this.current = current;
        sessions = new LifeDataSessionClient(activity);
        activity.getLifecycle().addObserver(this);
    }

    DeviceMeasures source() { return source; }
    @Override public long wall() { return System.currentTimeMillis(); }
    @Override public long elapsed() { return SystemClock.elapsedRealtime(); }

    @Override public boolean available(String id) {
        if (!scope.measureId().equals(id) || !feature.getAsBoolean() || !current.getAsBoolean()) return false;
        if (APP.equals(id)) return selectedApp != null && area == null && UsageSettings.supported();
        if (!LOCATION.equals(id) || area == null || selectedApp != null || Build.VERSION.SDK_INT < 30) return false;
        LocationManager manager = activity.getSystemService(LocationManager.class);
        return manager != null && manager.isLocationEnabled() &&
            manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
    }

    @Override public boolean current(Identity user, Scope requested) {
        return owner.equals(user) && scope.equals(requested) && current.getAsBoolean() && feature.getAsBoolean()
            && sessions.currentIdentity(owner.owner(), owner.sessionId());
    }

    @Override public boolean foreground() {
        PowerManager power = activity.getSystemService(PowerManager.class);
        KeyguardManager keyguard = activity.getSystemService(KeyguardManager.class);
        return !activity.isDestroyed() && !activity.isFinishing() && !activity.isInPictureInPictureMode()
            && activity.getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.RESUMED)
            && activity.hasWindowFocus() && power != null && power.isInteractive()
            && keyguard != null && !keyguard.isKeyguardLocked();
    }

    @Override public boolean permission(Scope request) {
        if (!scope.equals(request)) return false;
        if (LOCATION.equals(scope.measureId())) return granted() != null;
        return appAccess != null && appAccess.getAsBoolean();
    }

    /** What the owner chose in the system sheet, read afresh each time. */
    private Accuracy granted() {
        return Accuracy.granted(
            activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED,
            activity.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED);
    }

    @Override public void confirm(Scope request, long timeout, Consumer<Boolean> callback) {
        boolean place = LOCATION.equals(request.measureId());
        if (!place) appAccess = new UsageSettings(activity, owner.owner()).appAccess(selectedApp);
        if (timeout <= 0 || (!place && !permission(request))) { callback.accept(false); return; }
        choice = callback;
        String title = activity.getString("goal".equals(request.purpose()) ?
            R.string.device_goal : R.string.device_run, request.alias());
        String text = place ? activity.getString(R.string.device_location_prompt, area.radius, area.name)
            : activity.getString(R.string.device_app_prompt, selectedApp, request.start(), request.end(), request.zone());
        dialog = new AlertDialog.Builder(activity).setTitle(title).setMessage(text)
            .setNegativeButton(R.string.device_deny, (d, which) -> choose(false))
            .setOnCancelListener(d -> choose(false))
            .setPositiveButton(place ? R.string.device_allow_once : R.string.device_allow_total,
                (d, which) -> main.post(this::afterConsent)).create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setFilterTouchesWhenObscured(true);
        main.postDelayed(() -> choose(false), timeout);
    }

    private void afterConsent() {
        if (choice == null) return;
        try {
            if (!current(owner, scope) || !available(scope.measureId())) { choose(false); return; }
            // The dialog window relinquishes focus asynchronously. Never read while another window owns it.
            if (!foreground()) { main.postDelayed(this::afterConsent, 100); return; }
            if (permission(scope)) { choose(true); return; }
            if (!LOCATION.equals(scope.measureId()) || permission != null) { choose(false); return; }
            waitingForPermission = true;
            // One system sheet offers precise or approximate. Either grant is accepted as it is; an approximate
            // grant already passes permission() above, so it is never asked up to precise.
            permission = activity.getActivityResultRegistry().register("device-check-" + UUID.randomUUID(),
                new ActivityResultContracts.RequestMultiplePermissions(), results -> {
                    waitingForPermission = false;
                    if (!permission(scope)) choose(false);
                    else main.post(this::afterConsent);
                });
            permission.launch(new String[] {
                Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION});
        } catch (RuntimeException unavailable) { choose(false); }
    }

    private void choose(boolean allowed) {
        var done = choice;
        choice = null;
        if (done == null) return;
        main.removeCallbacksAndMessages(null);
        if (permission != null) permission.unregister();
        permission = null;
        if (dialog != null) dialog.dismiss();
        dialog = null;
        done.accept(allowed);
    }

    @Override public AppTotals app(Scope request) {
        return new UsageSettings(activity, owner.owner()).appTotals(
            selectedApp, request.start(), request.end(), request.zone());
    }

    @Override public void observe(long timeout, Consumer<Match> callback) {
        LocationManager manager = activity.getSystemService(LocationManager.class);
        Accuracy accuracy = granted();
        if (timeout <= 0 || Build.VERSION.SDK_INT < 30 || manager == null || !foreground() || !current(owner, scope)
                || accuracy == null) { callback.accept(null); return; }
        // A precise grant may use the platform's fused provider (API 31+). Otherwise the network provider, as before.
        String provider = accuracy == Accuracy.PRECISE && Build.VERSION.SDK_INT >= 31
            && manager.isProviderEnabled(LocationManager.FUSED_PROVIDER)
            ? LocationManager.FUSED_PROVIDER : LocationManager.NETWORK_PROVIDER;
        CancellationSignal signal = new CancellationSignal();
        pending = signal;
        main.postDelayed(() -> { if (pending == signal) callback.accept(null); }, timeout);
        Consumer<Location> once = fix -> {
            if (pending != signal || signal.isCanceled()) {
                if (fix != null) fix.reset();
                return;
            }
            Match match = null;
            try {
                // The accuracy granted now: a precise grant reduced to approximate meanwhile keeps the 1 km floor.
                Accuracy now = granted();
                if (fix != null && fix.hasAccuracy() && fix.getElapsedRealtimeNanos() > 0 && foreground() &&
                        current(owner, scope) && now != null) {
                    float[] distance = new float[1];
                    Location.distanceBetween(fix.getLatitude(), fix.getLongitude(), area.north, area.east, distance);
                    match = Match.derive(distance[0], area.radius, fix.getElapsedRealtimeNanos() / 1_000_000,
                        fix.getAccuracy(), accuracy == Accuracy.PRECISE ? now : Accuracy.APPROXIMATE);
                }
            } catch (RuntimeException unavailable) {
                // A lost permission, removed provider or invalid fix cannot become a false match.
            } finally {
                if (fix != null) fix.reset();
            }
            callback.accept(match);
        };
        try {
            manager.getCurrentLocation(provider, signal, activity.getMainExecutor(), once);
        } catch (SecurityException revoked) {
            // The owner can end the grant after the check above. That is no reading, never a match.
            callback.accept(null);
        }
    }

    @Override public void cancel() {
        main.removeCallbacksAndMessages(null);
        if (pending != null) pending.cancel();
        pending = null;
        appAccess = null;
        choice = null;
        if (dialog != null) dialog.dismiss();
        dialog = null;
        if (permission != null) permission.unregister();
        permission = null;
        waitingForPermission = false;
    }

    @Override public void release() { activity.getLifecycle().removeObserver(this); }

    @Override public void onStateChanged(LifecycleOwner host, Lifecycle.Event event) {
        if (event == Lifecycle.Event.ON_DESTROY || event == Lifecycle.Event.ON_STOP ||
                (event == Lifecycle.Event.ON_PAUSE && !waitingForPermission)) {
            source.close();
        }
    }
}
