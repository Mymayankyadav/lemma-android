package io.github.mymayankyadav.lemma.browser.session;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** The existing command may wait only for its own verified native prompt; new work still needs focus. */
public final class TrustedBrowserPrompt {
    private static final Map<Object, BooleanSupplier> owners = new IdentityHashMap<>();
    private TrustedBrowserPrompt() {}

    public static synchronized AutoCloseable register(Object activity, BooleanSupplier verified) {
        Objects.requireNonNull(activity);
        Objects.requireNonNull(verified);
        owners.put(activity, verified);
        return () -> {
            synchronized (TrustedBrowserPrompt.class) {
                if (owners.get(activity) == verified) owners.remove(activity);
            }
        };
    }

    public static boolean ownsFocus(Object activity) {
        BooleanSupplier verified;
        synchronized (TrustedBrowserPrompt.class) { verified = owners.get(activity); }
        try { return verified != null && verified.getAsBoolean(); }
        catch (RuntimeException unavailable) { return false; }
    }
}
