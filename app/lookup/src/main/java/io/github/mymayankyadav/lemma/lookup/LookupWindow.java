package io.github.mymayankyadav.lemma.lookup;

import io.github.mymayankyadav.lemma.gateway.CommandGateway;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Mode;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Outcome;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Permit;
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Work;
import io.github.mymayankyadav.lemma.gateway.WireValues;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import org.json.JSONException;
import org.json.JSONObject;

/** Holds one explicit, expiring, read-only lookup approval. */
public final class LookupWindow implements CommandGateway.Recipient, AutoCloseable {
    public record Approval(Permit permit, int minutes, Set<String> recipes) {
        public Approval {
            recipes = Collections.unmodifiableSet(new HashSet<>(recipes));
            if (permit.mode() != Mode.LOOKUP || !(minutes == 15 || minutes == 30 || minutes == 60)
                    || recipes.stream().anyMatch(id -> !WireValues.opaque(id))) {
                throw new IllegalArgumentException("Invalid lookup approval");
            }
        }
    }

    @FunctionalInterface
    public interface Transport {
        AutoCloseable open(Permit permit, CommandGateway.Recipient recipient);
    }

    @FunctionalInterface
    public interface Recipes {
        CompletableFuture<String> read(String recipeId, Map<String, String> arguments);
    }

    private final Approval approval;
    private final Transport transport;
    private final Recipes recipes;
    private final boolean lookupV2;
    private final Clock clock;
    private final LongSupplier elapsed;
    private final long deadline;
    private final BooleanSupplier displayAvailable;
    private final Runnable ended;
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicReference<CompletableFuture<Void>> reading = new AtomicReference<>();
    private final AtomicReference<AutoCloseable> subscription = new AtomicReference<>();

    public LookupWindow(Approval approval, Transport transport, Recipes recipes, boolean lookupV2, Clock clock,
            LongSupplier elapsed, BooleanSupplier displayAvailable, Runnable ended) {
        this.approval = Objects.requireNonNull(approval);
        this.transport = Objects.requireNonNull(transport);
        if (lookupV2 && approval.recipes().isEmpty()) throw new IllegalArgumentException("Lookup recipe approval is missing");
        this.recipes = lookupV2 ? Objects.requireNonNull(recipes) : recipes;
        this.lookupV2 = lookupV2;
        this.clock = Objects.requireNonNull(clock);
        this.elapsed = Objects.requireNonNull(elapsed);
        this.displayAvailable = Objects.requireNonNull(displayAvailable);
        this.ended = Objects.requireNonNull(ended);
        Duration remaining = Duration.between(clock.instant(), approval.permit().ends());
        if (remaining.toMillis() <= 0 || remaining.compareTo(Duration.ofMinutes(approval.minutes())) > 0) {
            throw new IllegalArgumentException("Lookup grant exceeded the approved window");
        }
        deadline = elapsed.getAsLong() + remaining.toMillis();
    }

    public void start() {
        if (!started.compareAndSet(false, true) || stopped.get() || remainingMillis() <= 0) {
            throw new IllegalStateException("Lookup window is unavailable");
        }
        AutoCloseable opened = Objects.requireNonNull(transport.open(approval.permit(), this));
        subscription.set(opened);
        if (stopped.get()) closeSubscription();
    }

    public long remainingMillis() {
        if (stopped.get()) return 0;
        return Math.max(0L, Math.min(deadline - elapsed.getAsLong(),
                Duration.between(clock.instant(), approval.permit().ends()).toMillis()));
    }

    public void expire() {
        if (remainingMillis() == 0) close();
    }

    /** A43 may ask whether an existing approved public reader is usable. This grants no command. */
    boolean permitsWorkflowRead(String recipe) {
        return lookupV2 && started.get() && !stopped.get() && remainingMillis() > 0
                && approval.recipes().contains(recipe) && reading.get() == null && displayAvailable.getAsBoolean();
    }

    @Override public CompletableFuture<Outcome> run(Work work) {
        if (!live(work)) return refused("expired");
        if (!lookupV2 || work.command().protocol() != 2) return refused("unsupported");
        if (!displayAvailable.getAsBoolean()) return refused("owner_required");
        try {
            var body = work.claim().args();
            String recipe = WireValues.text(body, "recipe_id");
            if (!WireValues.opaque(recipe) || body.length() != (body.has("task_ref") ? 3 : 2)
                    || body.has("task_ref") && !WireValues.opaque(WireValues.text(body, "task_ref"))) {
                return refused("invalid_request");
            }
            if (!approval.recipes().contains(recipe)) return refused("denied");
            var inputs = body.getJSONArray("inputs");
            if (inputs.length() > 10) return refused("invalid_request");
            var values = new LinkedHashMap<String, String>();
            for (int i = 0; i < inputs.length(); i++) {
                JSONObject argument = inputs.getJSONObject(i);
                var name = WireValues.text(argument, "name");
                if (argument.length() != 2 || !WireValues.opaque(name) || values.containsKey(name)) {
                    return refused("invalid_request");
                }
                values.put(name, value(argument.getJSONObject("value")));
            }
            return read(work, recipe, Collections.unmodifiableMap(values));
        } catch (JSONException | IllegalArgumentException invalid) {
            return refused("invalid_request");
        } catch (RuntimeException unavailable) {
            return refused("offline");
        }
    }

    private CompletableFuture<Outcome> read(Work work, String recipe, Map<String, String> values) {
        // Reserve the slot before entering the Kit. Lock and Stop also reach a read that's preparing its future.
        var cancellation = new CompletableFuture<Void>();
        if (!reading.compareAndSet(null, cancellation)) return refused("offline");
        boolean observing = false;
        try {
            if (!live(work)) return refused("expired");
            if (!displayAvailable.getAsBoolean() || cancellation.isCancelled()) return refused("owner_required");
            var rendering = recipes.read(recipe, values);
            cancellation.whenComplete((ignored, failure) -> rendering.cancel(false));
            if (!live(work) || !displayAvailable.getAsBoolean()) cancellation.cancel(false);
            var result = rendering.handle((text, error) -> {
                try {
                    if (!live(work)) return Outcome.refused("expired");
                    if (cancellation.isCancelled() || !displayAvailable.getAsBoolean()) {
                        return Outcome.refused("owner_required");
                    }
                    if (error != null || text == null) return Outcome.refused("offline");
                    String summary = summary(text);
                    if (summary.isEmpty()) return Outcome.refused("unsupported");
                    return Outcome.done(WireValues.put(new JSONObject(), "summary", summary));
                } finally {
                    reading.compareAndSet(cancellation, null);
                }
            });
            result.whenComplete((ignored, failure) -> {
                if (result.isCancelled()) cancellation.cancel(false);
            });
            observing = true;
            return result;
        } finally {
            if (!observing) {
                cancellation.cancel(false);
                reading.compareAndSet(cancellation, null);
            }
        }
    }

    private boolean live(Work work) {
        return started.get() && !stopped.get() && remainingMillis() > 0 && approval.permit().equals(work.permit())
                && work.command().kind() == Kind.LOOKUP && work.active().getAsBoolean();
    }

    private static String value(JSONObject input) throws JSONException {
        if (input.length() != 2) throw new IllegalArgumentException("Invalid lookup argument");
        return switch (WireValues.text(input, "type")) {
            case "text" -> {
                String text = WireValues.text(input, "value");
                if (text.isEmpty() || text.codePointCount(0, text.length()) > 160) {
                    throw new IllegalArgumentException("Invalid lookup text");
                }
                yield text;
            }
            case "integer" -> {
                long number = WireValues.integer(input, "value");
                if (number < -1_000_000 || number > 1_000_000) throw new IllegalArgumentException("Invalid number");
                yield Long.toString(number);
            }
            case "boolean" -> Boolean.toString(WireValues.bool(input, "value"));
            default -> throw new IllegalArgumentException("Unknown lookup argument");
        };
    }

    private static String summary(String text) {
        String cleaned = text.replaceAll("[<>\\p{Cc}\\p{Cf}\\p{Cs}]", " ").trim();
        return cleaned.substring(0, cleaned.offsetByCodePoints(0, Math.min(600, cleaned.codePointCount(0, cleaned.length()))));
    }

    private static CompletableFuture<Outcome> refused(String code) {
        return CompletableFuture.completedFuture(Outcome.refused(code));
    }

    /** The B1 locked-screen run did not establish that the renderer keeps progressing on the phone. */
    public void locked() {
        var current = reading.get();
        if (current != null) current.cancel(false);
    }

    @Override public void stopped() { close(); }

    @Override public void close() {
        if (!stopped.compareAndSet(false, true)) return;
        locked();
        closeSubscription();
        ended.run();
    }

    private void closeSubscription() {
        var opened = subscription.getAndSet(null);
        if (opened == null) return;
        try {
            opened.close();
        } catch (Exception ignored) {
            // The local window was revoked before closing the transport.
        }
    }
}
