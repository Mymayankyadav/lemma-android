package io.github.mymayankyadav.lemma.usage;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;

/** Implemented by the host application that owns the signed-in session and upload transport. */
public interface UsageHost {
    String usageOwnerId();

    /**
     * Upsert the day's rows in one write. The server key includes owner, day, dimension and key.
     * The host must check the active account and return only after the write is acknowledged.
     */
    void upsertUsageDay(String ownerId, LocalDate day, List<Row> rows) throws IOException;

    enum Dimension { CATEGORY, APP }

    record Row(Dimension dimension, String key, int minutes) {}
}
