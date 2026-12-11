package io.github.mymayankyadav.lemma.browser.siteaccess;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** JVM BF3 sink tests. Python's standard SQLite driver executes the production statement on a real file. */
public final class ProvenanceAuditChecks {
    private static final String DRIVER = """
            import sqlite3, sys
            with sqlite3.connect(sys.argv[1]) as db:
                rows = db.execute(sys.argv[2], [value or None for value in sys.argv[3:]])
                for row in rows:
                    print('|'.join(str(column) for column in row))
            """;
    private static final String SCHEMA = """
            CREATE TABLE site_access_audit (
                id INTEGER PRIMARY KEY, event TEXT NOT NULL, origin TEXT, timestamp_ms INTEGER NOT NULL,
                delivered INTEGER NOT NULL DEFAULT 0, event_key TEXT UNIQUE)
            """;

    private record Journal(Path path) implements ProvenanceAudit.Journal {
        String sql(String sql, Object... arguments) {
            var command = new ArrayList<>(List.of("python3", "-c", DRIVER, path.toString(), sql));
            for (Object argument : arguments) command.add(argument == null ? "" : argument.toString());
            try {
                var process = new ProcessBuilder(command).redirectErrorStream(true).start();
                String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                if (process.waitFor() != 0) throw new IllegalStateException(output);
                return output.stripTrailing();
            } catch (IOException | InterruptedException unavailable) {
                throw new AssertionError(unavailable);
            }
        }

        @Override public void commit(ProvenanceAudit.Entry entry) {
            sql(ProvenanceAudit.INSERT, entry.bindings());
        }

        String count() { return sql("SELECT count(*) FROM site_access_audit"); }
        String history() { return sql("SELECT event, origin FROM site_access_audit ORDER BY id"); }
    }

    public static void main(String[] args) {
        Path work = Path.of(args[0]);
        String initial = ProvenanceAudit.route("original-owner", "original-phone");
        String changed = ProvenanceAudit.route("other-owner", "original-phone");
        String otherPhone = ProvenanceAudit.route("original-owner", "other-phone");
        check(!initial.equals(changed) && !initial.equals(otherPhone) && !changed.equals(otherPhone),
                "different accounts or devices share an audit route");
        check(initial.equals(ProvenanceAudit.route("original-owner", "original-phone")), "unstable route");
        var original = new Journal(work.resolve(initial));
        var replacement = new Journal(work.resolve(changed));
        var phone = new Journal(work.resolve(otherPhone));
        for (var db : List.of(original, replacement, phone)) db.sql(SCHEMA);
        var selected = new AtomicReference<>(initial);
        BooleanSupplier current = () -> initial.equals(selected.get());
        var writer = new ProvenanceAudit(original, current);

        original.sql("INSERT INTO site_access_audit(event,timestamp_ms,event_key) VALUES('GRANT',1,'grant:fixture')");
        original.sql("INSERT INTO site_access_audit(event,timestamp_ms,event_key) VALUES('REVOCATION',2,'revoke:fixture')");
        var beforeReturn = new AtomicBoolean();
        var read = new ProvenanceAudit(original, () -> {
            if (beforeReturn.getAndSet(true)) {
                check(original.count().equals("3"), "release returned before another connection could see the read");
            }
            return true;
        });
        read.record(false, "read", "GET", "https://name:secret@Publisher.example:8443/photo.jpg?x=bytes#pixel");
        writer.record(false, "upload", "POST", "https://lens.google.com/upload?private=jpeg");
        check(original.history().equals("GRANT|None\nREVOCATION|None\nprovenance_read|https://publisher.example:8443"
                + "\nprovenance_upload|https://lens.google.com"), "history event type or redaction failed");

        // No table at this destination: the real SQL failure must prevent the simulated BF3 acknowledgment.
        var missing = new ProvenanceAudit(new Journal(work.resolve("unavailable")), current);
        try {
            missing.record(false, "failed", "GET", "https://publisher.example");
            throw new AssertionError("failed commit acknowledged PRE_RELEASE");
        } catch (IllegalStateException expected) { /* BF3 sees a failed callback */ }

        // Simulate BF3 losing its receipt after SQLite committed. The staged record still targets its old route.
        var ambiguous = new ProvenanceAudit(entry -> {
            original.commit(entry);
            throw new IllegalStateException("delivery interrupted after commit");
        }, current);
        String id = "original-denial";
        String address = "https://publisher.example/secret.jpg?x=private#gps";
        try {
            ambiguous.record(true, id, "GET", address);
            throw new AssertionError("ambiguous delivery acknowledged");
        } catch (IllegalStateException expected) { /* retry after owner switch */ }
        Runnable staged = () -> writer.record(true, "staged-before-account-switch", "POST", "https://lens.google.com/upload");
        selected.set(changed);
        staged.run();
        staged.run();
        new ProvenanceAudit(replacement, () -> true).record(false, "other", "GET", "https://other.example");
        writer.record(true, id, "GET", address);
        // Rebinding the original opaque route after restart must also deduplicate.
        new ProvenanceAudit(original, () -> false).record(true, id, "GET", address);
        writer.record(true, "anonymous-navigation-denial", null, null);
        check(original.sql("SELECT event, origin FROM site_access_audit WHERE event = 'provenance_denied' ORDER BY id")
                .equals("provenance_denied|https://publisher.example\nprovenance_denied|https://lens.google.com\nprovenance_denied|None"), "retried denial lost or duplicated");
        check(replacement.history().equals("provenance_read|https://other.example") && phone.count().equals("0"),
                "denial moved to another owner or phone");
        check(original.sql("SELECT event FROM site_access_audit WHERE delivered = 0 ORDER BY id").equals("GRANT\nREVOCATION"),
                "A20 outbox contents changed");

        try {
            writer.record(false, "retired", "GET", address);
            throw new AssertionError("retired owner acknowledged a fresh release");
        } catch (IllegalStateException expected) { /* denied */ }
        check(original.count().equals("7"), "a retired release wrote history");
        System.out.println("Provenance audit passed: release commit ordering, write failure, redaction, owner switch, retry and A20 isolation");
    }

    private static void check(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }
}
