package io.github.mymayankyadav.lemma.lookup;

import java.util.UUID;

/** Single-use handoff from the app's unlocked confirmation screen to its private service. */
final class LookupStartTicket<T> {
    static final long VALID_MS = 10_000L;

    private UUID id;
    private long expiresAt;
    private T approval;

    synchronized UUID issue(T next, long now) {
        if (id != null) return null;
        id = UUID.randomUUID();
        expiresAt = now + VALID_MS;
        approval = next;
        return id;
    }

    synchronized T take(UUID token, long now) {
        return now < expiresAt ? remove(token) : null;
    }

    synchronized T remove(UUID token) {
        if (token == null || !token.equals(id)) return null;
        T result = approval;
        id = null;
        approval = null;
        return result;
    }
}
