package io.github.mymayankyadav.lemma.lifedata;

import static io.github.mymayankyadav.lemma.lifedata.DeviceMeasures.*;

import android.app.Activity;
import android.location.LocationManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import androidx.activity.ComponentActivity;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;
import io.github.mymayankyadav.lemma.SessionStore;
import io.github.mymayankyadav.lemma.browser.activity.SiteMeasures;
import io.github.mymayankyadav.lemma.browser.journey.JourneyAccess;
import io.github.mymayankyadav.lemma.usage.UsageSettings;
import io.github.mymayankyadav.lemma.browser.journey.JourneyAccess.WorkflowReads;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONObject;

/** UI-thread owner of native grants. The workspace never chooses a package or a reference area. */
final class CanaryLocalMeasures {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SiteGrantBindings siteGrants = new SiteGrantBindings();
    private final MeasureSources sources = new MeasureSources();
    private final CanaryLemmaApplication app;
    private final LifeDataSessionClient sessions;
    private DeviceSelection selection;
    private DeviceMeasures approving;
    private Runnable pendingStop;
    private long generation;

    CanaryLocalMeasures(CanaryLemmaApplication app, LifeDataSessionClient sessions) {
        this.app = app;
        this.sessions = sessions;
        JourneyAccess.observe(() -> main.post(this::retire));
    }

    /** The store also announces a renewed token. It ends reads, but the same session can still remove. */
    void sessionChanged() {
        LifeDataSessionClient.SiteIdentity user = stored();
        main.post(() -> {
            siteGrants.clear();
            siteGrants.follow(user);
            retire();
        });
    }

    private LifeDataSessionClient.SiteIdentity stored() {
        try { return sessions.siteIdentity(); }
        catch (RuntimeException unavailable) { return null; }
    }

    private void retire() {
        generation++;
        if (selection != null) selection.close();
        selection = null;
        if (approving != null) approving.close();
        approving = null;
        stopListening();
        sources.clear();
    }

    private static boolean enabled(LocalMeasureRequest call) {
        if ("remove".equals(call.action())) return true;
        Identity user = call.identity();
        long now = SystemClock.elapsedRealtime();
        return call.allowed(JourneyAccess.habits(user.owner(), user.sessionId(), now),
                JourneyAccess.workflows(user.owner(), user.sessionId(), now),
                call.sharing() && JourneyAccess.sharing(user.owner(), user.sessionId(), now,
                        (String) call.scope().opt("placement")));
    }

    void call(Activity activity, JSONObject data, BooleanSupplier workspace, Consumer<JSONObject> send) {
        LocalMeasureRequest call = LocalMeasureRequest.parse(data, System.currentTimeMillis());
        if (call == null) {
            try { send.accept(new JSONObject().put("ok", false).put("reason", "unavailable")); }
            catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
            return;
        }
        if (!(activity instanceof ComponentActivity host) || activity.getApplication() != app ||
                Looper.myLooper() != Looper.getMainLooper()) { send.accept(call.failure(false)); return; }
        long stamp = SessionStore.version(), window = generation;
        Predicate<Identity> authenticated = candidate -> (stamp & 1L) == 0 && workspace.getAsBoolean() &&
                sessions.currentIdentity(candidate.owner(), candidate.sessionId()) && stamp == SessionStore.version();
        if (call.stopping()) {
            send.accept(call.stopWorkflow(authenticated));
            return;
        }
        Identity user = call.identity();
        WorkflowReads reads = call.reads(SystemClock.elapsedRealtime());
        BooleanSupplier current = () -> call.current(reads) && authenticated.test(user) &&
                ("remove".equals(call.action()) || window == generation && enabled(call));
        if (!current.getAsBoolean()) { send.accept(call.failure(false)); return; }
        final Scope scope;
        try { scope = call.scope() == null ? null : Scope.parse(call.scope()); }
        catch (Exception invalid) { send.accept(call.failure(false)); return; }
        Consumer<Object> done = result -> host.runOnUiThread(() -> {
            if (!current.getAsBoolean()) {
                if (!call.site() && "approve".equals(call.action()) && result instanceof String token) release(token);
                send.accept(call.failure(false));
            } else {
                send.accept(call.result(result, System.currentTimeMillis()));
            }
        });
        if ("availability".equals(call.action())) {
            done.accept(available(host, user));
        } else if (call.site()) {
            if ("approve".equals(call.action())) {
                SiteMeasures.choose(host, user.owner(), user.sessionId(), call.scope()).whenComplete((local, error) ->
                    host.runOnUiThread(() -> {
                        if (error != null || local == null || !current.getAsBoolean()) { done.accept(null); return; }
                        var consent = call.sharing()
                            ? SiteMeasures.approveShare(host, user.owner(), user.sessionId(), local, call.expiresAt())
                            : SiteMeasures.approve(host, user.owner(), user.sessionId(), local, call.expiresAt());
                        consent.whenComplete((token, failure) -> host.runOnUiThread(() -> {
                            if (failure != null || token == null) { done.accept(null); return; }
                            if (!current.getAsBoolean() || !siteGrants.put(call, scope, (String) local.opt("alias"),
                                    token, window, System.currentTimeMillis(), reads)) {
                                SiteMeasures.remove(user.owner(), user.sessionId(), local, token, false);
                                done.accept(null);
                            } else done.accept(token);
                        }));
                    }));
                return;
            }
            JSONObject local = siteGrants.resolve(call, scope, window, System.currentTimeMillis());
            if (local == null) { done.accept(null); return; }
            if ("read".equals(call.action())) {
                var reading = call.sharing()
                    ? SiteMeasures.readShare(host, user.owner(), user.sessionId(), local, call.grant())
                    : SiteMeasures.read(host, user.owner(), user.sessionId(), local, call.grant());
                MeasureSources.site(reading, reads, done);
            } else {
                SiteMeasures.remove(user.owner(), user.sessionId(), local, call.grant(), call.erase())
                    .whenComplete((removed, error) -> done.accept(error == null && Boolean.TRUE.equals(removed)));
            }
        } else {
            if ("approve".equals(call.action())) {
                choose(host, call, scope, reads, current, done);
                return;
            }
            DeviceMeasures source = sources.get(call.grant());
            if (source == null) { done.accept(null); return; }
            if ("remove".equals(call.action())) {
                boolean removed = source.remove(user, scope, call.grant(), call.erase());
                if (removed) release(call.grant());
                done.accept(removed);
            } else source.read(user, scope, call.grant(), done::accept);
        }
    }

    private static JSONArray available(ComponentActivity host, Identity user) {
        JSONArray result = new JSONArray();
        for (String id : new String[]{LocalMeasureRequest.VISITS, LocalMeasureRequest.ACTIVE}) {
            if (SiteMeasures.available(id)) result.put(id);
        }
        if (UsageSettings.supported()) {
            UsageSettings settings = new UsageSettings(host, user.owner());
            if (settings.access() && !settings.apps().isEmpty()) result.put(APP);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            LocationManager manager = host.getSystemService(LocationManager.class);
            if (manager != null && manager.isLocationEnabled() &&
                    manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) result.put(LOCATION);
        }
        return result;
    }

    private void release(String token) {
        sources.release(token);
    }

    private void stopListening() {
        if (pendingStop != null) pendingStop.run();
        pendingStop = null;
    }

    private void choose(ComponentActivity host, LocalMeasureRequest call, Scope scope, WorkflowReads reads,
            BooleanSupplier current, Consumer<Object> done) {
        if (selection != null || approving != null || sources.size() >= 32 ||
                !scope.valid(System.currentTimeMillis()) || !host.hasWindowFocus()) {
            done.accept(null);
            return;
        }
        selection = new DeviceSelection(host, call, scope, current, picked -> {
            selection = null;
            stopListening();
            if (picked == null || !current.getAsBoolean()) { done.accept(null); return; }
            try {
                DeviceMeasures source = app.deviceMeasures(host, call.identity(), scope, picked.app(), picked.area(),
                        () -> enabled(call), current);
                approving = source;
                if (reads != null) pendingStop = reads.onStop(() -> host.runOnUiThread(source::close));
                source.approve(call.identity(), scope, call.expiresAt(), token -> {
                    if (approving == source) {
                        approving = null;
                        stopListening();
                    }
                    if (token == null || !current.getAsBoolean()) {
                        source.close();
                        done.accept(null);
                        return;
                    }
                    sources.put(token, source, reads, host::runOnUiThread);
                    var lifecycle = host.getLifecycle();
                    var observer = new LifecycleEventObserver() {
                        @Override public void onStateChanged(androidx.lifecycle.LifecycleOwner owner, Lifecycle.Event event) {
                            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_DESTROY) {
                                lifecycle.removeObserver(this);
                                release(token);
                            }
                        }
                    };
                    lifecycle.addObserver(observer);
                    long lifetime = Math.min(call.expiresAt() - System.currentTimeMillis(),
                            LOCATION.equals(scope.measureId()) ? FRESH_MS : 31L * 86_400_000);
                    main.postDelayed(() -> release(token), Math.max(0, lifetime));
                    done.accept(token);
                });
            } catch (RuntimeException unavailable) {
                stopListening();
                if (approving != null) approving.close();
                approving = null;
                done.accept(null);
            }
        });
        if (reads != null) {
            DeviceSelection dialog = selection;
            pendingStop = reads.onStop(() -> host.runOnUiThread(dialog::close));
        }
        if (selection != null) selection.show();
    }
}
