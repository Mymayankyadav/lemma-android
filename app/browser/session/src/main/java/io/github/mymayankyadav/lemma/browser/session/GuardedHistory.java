package io.github.mymayankyadav.lemma.browser.session;

import io.github.mymayankyadav.lemma.gateway.CommandGateway.Outcome;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work;
import io.github.mymayankyadav.lemma.gateway.WireValues;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntFunction;
import org.json.JSONArray;
import org.json.JSONObject;

/** Projects local history only after per-origin policy and audit. */
final class GuardedHistory {
    record Entry(String id, String address, String untrustedTitle) {}

    @FunctionalInterface interface Rules { boolean allows(Work work, String origin); }
    @FunctionalInterface interface Audit { void record(String origin, boolean allowed); }

    private final IntFunction<CompletableFuture<List<Entry>>> source;
    private final Rules rules;
    private final Audit audit;

    GuardedHistory(IntFunction<CompletableFuture<List<Entry>>> source, Rules rules, Audit audit) {
        this.source = Objects.requireNonNull(source);
        this.rules = Objects.requireNonNull(rules);
        this.audit = Objects.requireNonNull(audit);
    }

    CompletableFuture<Outcome> read(Work work, int limit) {
        if (!work.active().getAsBoolean()) return CompletableFuture.completedFuture(Outcome.refused("owner_required"));
        return source.apply(limit).thenApply(entries -> project(work, limit, entries));
    }

    private Outcome project(Work work, int limit, List<Entry> entries) {
        var items = new JSONArray();
        for (int i = 0; i < Math.min(limit, entries.size()); i++) {
            if (!work.active().getAsBoolean()) return Outcome.refused("owner_required");
            var entry = entries.get(i);
            String origin = origin(entry.address());
            boolean allowed = origin != null && WireValues.opaque(entry.id()) && rules.allows(work, origin);
            audit.record(origin, allowed);
            if (allowed) {
                var item = WireValues.put(new JSONObject(), "tab_ref", entry.id());
                items.put(WireValues.put(item, "title", origin));
            }
        }
        if (!work.active().getAsBoolean()) return Outcome.refused("owner_required");
        var payload = WireValues.put(new JSONObject(), "kind", "history");
        return Outcome.done(WireValues.put(payload, "items", items));
    }

    private static String origin(String address) {
        try {
            var uri = URI.create(address);
            String host = uri.getHost();
            int port = uri.getPort();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo() != null || host == null
                    || port > 65535 || port == 0) return null;
            String origin = "https://" + host.toLowerCase(Locale.ROOT) + (port == -1 || port == 443 ? "" : ":" + port);
            return origin.length() <= 120 ? origin : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }
}
