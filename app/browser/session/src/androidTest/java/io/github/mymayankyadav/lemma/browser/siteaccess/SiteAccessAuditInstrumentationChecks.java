package io.github.mymayankyadav.lemma.browser.siteaccess;

import android.content.Context;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Exercises the actual SQLite outbox, persistence and account boundary on a disposable device. */
final class SiteAccessAuditInstrumentationChecks {
    private SiteAccessAuditInstrumentationChecks() {}

    static void run(Context context) {
        String owner = UUID.randomUUID().toString();
        String phone = UUID.randomUUID().toString();
        String session = UUID.randomUUID().toString();
        String grant = UUID.randomUUID().toString();
        String operation = UUID.randomUUID().toString();
        String origin = "https://catalogue.fixture.invalid:8443";
        Instant time = Instant.ofEpochMilli(1_700_000_120_123L);
        var rows = java.util.Arrays.asList(
                row(SiteAccessCoordinator.Event.REQUEST, session, origin, time, SiteAccessCoordinator.Source.CHAT, null),
                row(SiteAccessCoordinator.Event.GRANT, session, origin, time.plusMillis(1), SiteAccessCoordinator.Source.STEP, null),
                row(SiteAccessCoordinator.Event.REFUSAL, session, origin, time.plusMillis(2), SiteAccessCoordinator.Source.CHAT,
                        SiteAccessCoordinator.Refusal.DECLINED),
                row(SiteAccessCoordinator.Event.REVOCATION, session, origin, time.plusMillis(3), SiteAccessCoordinator.Source.WEB, null));
        String database;
        try (var audit = new AndroidSiteAccessAudit(context, owner, phone)) {
            database = audit.getDatabaseName();
            for (var row : rows) {
                if (row.event() == SiteAccessCoordinator.Event.GRANT) audit.recordGrantOnce(grant, row);
                else if (row.event() == SiteAccessCoordinator.Event.REVOCATION)
                    audit.recordRevocationOnce(operation, "grant:" + grant, row);
                else audit.record(row);
            }
            check(audit.pendingRows(100).stream().map(AndroidSiteAccessAudit.PendingRow::row)
                    .collect(java.util.stream.Collectors.toList()).equals(rows),
                    "Audit lost the exact event, site, level, duration, time or provenance");
            Set<String> columns = new HashSet<>();
            try (var cursor = audit.getReadableDatabase().rawQuery("PRAGMA table_info(site_access_audit)", null)) {
                while (cursor.moveToNext()) columns.add(cursor.getString(cursor.getColumnIndexOrThrow("name")));
            }
            check(columns.equals(new HashSet<>(java.util.Arrays.asList("id", "event", "session_id", "origin", "level", "duration",
                    "timestamp_ms", "source", "refusal", "delivered", "event_key"))),
                    "The audit schema can retain unapproved free text");
            try {
                audit.record(row(SiteAccessCoordinator.Event.REQUEST, session,
                        origin + "/?reason=private-person", time, SiteAccessCoordinator.Source.CHAT, null));
                throw new AssertionError("Audit accepted a page address containing private request text");
            } catch (IllegalArgumentException expected) {
                check(audit.pendingRows(100).size() == 4, "Invalid audit input wrote a row");
            }
        }
        try {
            try (var restored = new AndroidSiteAccessAudit(context, owner, phone)) {
                restored.recordGrantOnce(grant, rows.get(1));
                restored.recordRevocationOnce(operation, "grant:" + grant, rows.get(3));
                var pending = restored.pendingRows(100);
                check(pending.stream().map(AndroidSiteAccessAudit.PendingRow::row)
                        .collect(java.util.stream.Collectors.toList()).equals(rows),
                        "A restart lost rows or duplicated a recovered grant or revoke audit intent");
                restored.acknowledge(pending.get(0).id());
                var newest = restored.historyRows(2, 0);
                var older = restored.historyRows(2, newest.get(1).id());
                check(newest.size() == 2 && older.size() == 2
                                && newest.get(0).row().equals(rows.get(3)) && older.get(1).row().equals(rows.get(0)),
                        "Native What it saw pagination omitted delivered history or repeated rows");
                check(restored.pendingRows(1).get(0).row().equals(rows.get(1)),
                        "An acknowledgment dropped or reordered another pending audit row");
                try (var cursor = restored.getReadableDatabase().rawQuery("SELECT COUNT(*) FROM site_access_audit", null)) {
                    check(cursor.moveToFirst() && cursor.getLong(0) == 4, "Delivery erased local audit history");
                }
            }
            String otherDatabase;
            try (var other = new AndroidSiteAccessAudit(context, UUID.randomUUID().toString(), phone)) {
                otherDatabase = other.getDatabaseName();
                check(other.pendingRows(100).isEmpty(), "Another owner's gateway can see these audit rows");
            }
            context.deleteDatabase(otherDatabase);
        } finally {
            context.deleteDatabase(database);
        }
        verifyProvenanceHistory(context, owner, phone);
    }

    private static void verifyProvenanceHistory(Context context, String owner, String phone) {
        ProvenanceAudit retired;
        String database;
        try (var audit = new AndroidSiteAccessAudit(context, owner, phone)) {
            database = audit.getDatabaseName();
            retired = audit.provenanceWriter(() -> true);
            retired.record(false, "first-read", "GET", "https://catalogue.fixture.invalid/photo.jpg?secret=1");
            retired.record(false, "lens-upload", "POST", "https://lens.google.com/upload");
        }
        String newDatabase;
        try (var replacement = new AndroidSiteAccessAudit(context, UUID.randomUUID().toString(), phone)) {
            newDatabase = replacement.getDatabaseName();
            for (int attempt = 0; attempt < 2; attempt++)
                retired.record(true, "staged-denial", null, "https://publisher.fixture.invalid/page#fragment");
            check(replacement.historyRows(100, 0).isEmpty(), "A denial escaped its retired account");
        }
        try (var restored = new AndroidSiteAccessAudit(context, owner, phone)) {
            var history = restored.historyRows(100, 0);
            check(history.size() == 3 && restored.pendingRows(100).isEmpty(),
                    "Retried provenance delivery duplicated a row or reached the A20 outbox");
            check(history.get(0).row().event() == SiteAccessCoordinator.Event.PROVENANCE_DENIED
                            && "https://publisher.fixture.invalid".equals(history.get(0).row().origin()),
                    "Retired denial lost its redacted provenance");
            check(history.get(1).row().event() == SiteAccessCoordinator.Event.PROVENANCE_UPLOAD
                            && "https://lens.google.com".equals(history.get(1).row().origin()),
                    "Upload did not reach owner-visible history");
            check(history.get(2).row().event() == SiteAccessCoordinator.Event.PROVENANCE_READ
                            && "https://catalogue.fixture.invalid".equals(history.get(2).row().origin()),
                    "Read did not reach owner-visible history");
        } finally {
            context.deleteDatabase(database);
            context.deleteDatabase(newDatabase);
        }
    }

    private static SiteAccessCoordinator.AuditRow row(SiteAccessCoordinator.Event event, String session,
            String origin, Instant time, SiteAccessCoordinator.Source source, SiteAccessCoordinator.Refusal refusal) {
        return new SiteAccessCoordinator.AuditRow(event, session, origin, SiteAccessCoordinator.Level.READ_ONLY,
                SiteAccessCoordinator.Duration.SESSION, time, source, refusal);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
