package io.github.mymayankyadav.lemma.health;

import java.io.IOException;
import java.time.LocalDate;

/** Implemented by the host application so Android can start a job after recreating its process. */
public interface HealthHost {
    /** Oldest day accepted by Core, whose date is in UTC. */
    static LocalDate firstUploadDay(LocalDate utcToday) {
        return utcToday.minusDays(30);
    }

    /** The current signed-in account, or null when signed out. */
    String healthOwnerId();

    /**
     * Upsert by owner and day. The host must verify ownerId against the session used for the write.
     * Return only when the server acknowledges the aggregate.
     */
    void upsertHealthDay(String ownerId, Day row) throws IOException;

    /** A null metric means Health Connect had no value for that day. */
    record Day(LocalDate day, Long steps, Integer sleepMinutes, Integer exerciseMinutes) {}
}
