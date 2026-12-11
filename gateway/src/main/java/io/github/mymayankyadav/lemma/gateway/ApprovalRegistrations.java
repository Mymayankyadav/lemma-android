package io.github.mymayankyadav.lemma.gateway;

import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/** The A18 registration for one connection, shared by Drive and its attached Site access window. */
public final class ApprovalRegistrations<R> {
    private final Function<R, ?> identity;
    private volatile R current;
    private volatile Object enrollmentVersion;
    private Consumer<R> observer;

    ApprovalRegistrations(Function<R, ?> identity) { this.identity = identity; }

    R current() { return current; }

    Object enrollmentVersion() { return enrollmentVersion; }

    synchronized void publish(R registration) {
        var previous = current;
        if (previous != null && identity.apply(previous).equals(identity.apply(registration))) return;
        enrollmentVersion = null;
        if (observer != null) observer.accept(registration);
        current = registration;
        enrollmentVersion = new Object();
    }

    public synchronized AutoCloseable observe(Consumer<R> changed) {
        if (observer != null) throw new IllegalStateException("Site access already attached");
        observer = changed;
        return () -> {
            synchronized (this) {
                if (observer == changed) observer = null;
            }
        };
    }

    /** A retained window resolves the signing registration when its next approval begins. */
    public <S, T> Function<S, T> bindSigner(BiFunction<R, S, T> sign) {
        return statement -> sign.apply(Objects.requireNonNull(current), statement);
    }
}
