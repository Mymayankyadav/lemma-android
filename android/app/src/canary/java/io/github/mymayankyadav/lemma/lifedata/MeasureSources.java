package io.github.mymayankyadav.lemma.lifedata;

import io.github.mymayankyadav.lemma.browser.journey.JourneyAccess.WorkflowReads;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import org.json.JSONObject;

/** UI-thread ownership of the native sources behind localMeasure. No grant crosses a workflow Stop. */
final class MeasureSources {
    private final Map<String, DeviceMeasures> devices = new HashMap<>();
    private final Map<String, Runnable> subscriptions = new HashMap<>();

    int size() { return devices.size(); }
    DeviceMeasures get(String token) { return devices.get(token); }

    void put(String token, DeviceMeasures source, WorkflowReads reads, Executor ui) {
        devices.put(token, source);
        if (reads == null) return;
        Runnable unsubscribe = reads.onStop(() -> ui.execute(() -> {
            if (devices.get(token) == source) release(token);
        }));
        if (devices.get(token) == source) subscriptions.put(token, unsubscribe);
        else unsubscribe.run();
    }

    void release(String token) {
        Runnable unsubscribe = subscriptions.remove(token);
        if (unsubscribe != null) unsubscribe.run();
        DeviceMeasures source = devices.remove(token);
        if (source != null) source.close();
    }

    void clear() {
        for (String token : devices.keySet().toArray(new String[0])) release(token);
    }

    static void site(CompletableFuture<JSONObject> reading, WorkflowReads reads, Consumer<Object> done) {
        Runnable unsubscribe = reads == null ? null : reads.onStop(() -> reading.cancel(false));
        reading.whenComplete((value, error) -> {
            if (unsubscribe != null) unsubscribe.run();
            done.accept(error == null && (reads == null || reads.current()) ? value : null);
        });
    }
}
