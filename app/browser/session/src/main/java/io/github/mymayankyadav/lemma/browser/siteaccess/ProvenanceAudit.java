package io.github.mymayankyadav.lemma.browser.siteaccess;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import io.github.mymayankyadav.lemma.browser.siteaccess.SiteAccessCoordinator.Event;

/** BF3 returns its PRE_RELEASE receipt only after record returns. This sink belongs to one owner and phone. */
public final class ProvenanceAudit {
    // A single SQLite statement commits the history row. delivered=1 keeps it out of A20's delivery queue.
    static final String INSERT = "INSERT INTO site_access_audit (event, origin, timestamp_ms, delivered, event_key) "
            + "SELECT ?, ?, ?, 1, ? WHERE NOT EXISTS (SELECT 1 FROM site_access_audit WHERE event_key = ?)";

    record Entry(Event event, String origin, long timeMs, String key) {
        Object[] bindings() {
            return new Object[] {event.name().toLowerCase(Locale.ROOT), origin, timeMs, key, key};
        }
    }

    @FunctionalInterface
    interface Journal {
        void commit(Entry entry);
    }

    private final Journal journal;
    private final BooleanSupplier current;

    ProvenanceAudit(Journal journal, BooleanSupplier current) {
        this.journal = journal;
        this.current = current;
    }

    static String route(String owner, String phone) {
        return "b37-" + opaqueId(owner + "\n" + phone);
    }

    public void record(boolean denial, String requestId, String method, String destination) {
        String origin = originOf(destination);
        if (denial) {
            if (requestId == null || requestId.isEmpty()) throw new IllegalArgumentException("Missing BF3 audit identity");
            journal.commit(new Entry(Event.PROVENANCE_DENIED, origin, System.currentTimeMillis(),
                    "b37-denial:" + opaqueId(requestId)));
            return;
        }
        requireCurrent();
        if (origin == null || !origin.startsWith("https://")) throw new IllegalArgumentException("Invalid release origin");
        Event event;
        if ("GET".equals(method)) event = Event.PROVENANCE_READ;
        else if ("POST".equals(method) && "https://lens.google.com".equals(origin)) event = Event.PROVENANCE_UPLOAD;
        else throw new IllegalArgumentException("Invalid provenance release");
        journal.commit(new Entry(event, origin, System.currentTimeMillis(), null));
        requireCurrent();
    }

    private void requireCurrent() {
        if (!current.getAsBoolean()) throw new IllegalStateException("Provenance binding retired");
    }

    private static UUID opaqueId(String input) {
        return UUID.nameUUIDFromBytes(input.getBytes(StandardCharsets.UTF_8));
    }

    private static String originOf(String destination) {
        if (destination == null) return null;
        try {
            URI address = new URI(destination);
            if (address.getScheme() == null || address.getHost() == null) return null;
            String scheme = address.getScheme().toLowerCase(Locale.ROOT);
            int defaultPort = switch (scheme) {
                case "https", "wss" -> 443;
                case "http", "ws" -> 80;
                default -> -1;
            };
            int port = address.getPort();
            if (defaultPort == -1 || port == 0 || port > 65535) return null;
            return new URI(scheme, null, address.getHost().toLowerCase(Locale.ROOT), port == defaultPort ? -1 : port,
                    null, null, null).toASCIIString();
        } catch (URISyntaxException invalid) {
            return null;
        }
    }
}
