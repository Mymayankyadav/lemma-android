package io.github.mymayankyadav.lemma.lookup;

import java.util.UUID;

/** Single-use handoff from the app's unlocked confirmation screen to its private service. */
final class LookupStartTicket<T> {
    private UUID id;
    private long expiresAt;
    private T approval;

    synchronized UUID issue(T next, long now) {
        id = UUID.randomUUID();
        expiresAt = now + 10_000L;
        approval = next;
        return id;
    }

    synchronized T take(UUID token, long now) {
        if (token == null || !token.equals(id)) return null;
        T result = now < expiresAt ? approval : null;
        clear();
        return result;
    }

    synchronized void clear() {
        id = null;
        approval = null;
    }
}
