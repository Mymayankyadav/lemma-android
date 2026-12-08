package io.github.mymayankyadav.lemma.browser.session;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** The existing command may wait only for its own verified native prompt; new work still needs focus. */
public final class TrustedBrowserPrompt {
    private static final Map<Object, BooleanSupplier> owners = new IdentityHashMap<>();
    private static final Map<Object, BooleanSupplier> foreground = new IdentityHashMap<>();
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

    /** AF1 supplies lifecycle evidence independently of any prompt's focus claim. */
    public static synchronized Runnable registerForeground(Object activity, BooleanSupplier visible) {
        Objects.requireNonNull(activity);
        Objects.requireNonNull(visible);
        foreground.put(activity, visible);
        return () -> {
            synchronized (TrustedBrowserPrompt.class) {
                if (foreground.get(activity) == visible) foreground.remove(activity);
            }
        };
    }

    public static boolean hostForeground(Object activity) {
        BooleanSupplier visible;
        synchronized (TrustedBrowserPrompt.class) { visible = foreground.get(activity); }
        try { return visible != null && visible.getAsBoolean(); }
        catch (RuntimeException unavailable) { return false; }
    }

    public static boolean ownsFocus(Object activity) {
        BooleanSupplier verified;
        synchronized (TrustedBrowserPrompt.class) { verified = owners.get(activity); }
        try { return verified != null && verified.getAsBoolean(); }
        catch (RuntimeException unavailable) { return false; }
    }
}
