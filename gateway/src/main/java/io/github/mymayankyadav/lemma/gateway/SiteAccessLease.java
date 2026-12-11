package io.github.mymayankyadav.lemma.gateway;

import java.util.UUID;

/** The owner's live site-access lease (core OS-L60). current() never blocks and never does I/O. */
public interface SiteAccessLease {
    /** The valid lease now, or null when none is valid; callers must then refuse. */
    Snapshot current();

    /** One life_site_access_lease reply, as fetched. JSON fields are the reply's exact text. */
    record Snapshot(UUID owner, UUID phone, long epoch, String revision, long fetchedElapsedMs,
            String policyJson, String groupsJson, String grantsJson) {}
}
