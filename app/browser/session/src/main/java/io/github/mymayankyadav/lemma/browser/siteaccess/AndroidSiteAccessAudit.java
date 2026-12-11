package io.github.mymayankyadav.lemma.browser.siteaccess;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Durable What it saw outbox for one owner and phone. Reason text has no storage field. */
public final class AndroidSiteAccessAudit extends SQLiteOpenHelper implements SiteAccessCoordinator.Audit {
    public record PendingRow(long id, SiteAccessCoordinator.AuditRow row) {}
    private final Context application;
    private final String ownerId;
    private final String phoneId;
    private boolean closed;

    public AndroidSiteAccessAudit(Context context, String ownerId, String phoneId) {
        super(context.getApplicationContext(), databaseName(context, ownerId, phoneId), null, 2);
        this.application = context.getApplicationContext();
        this.ownerId = ownerId;
        this.phoneId = phoneId;
    }

    public String provenanceRoute() { return ProvenanceAudit.route(ownerId, phoneId); }

    public ProvenanceAudit provenanceWriter(java.util.function.BooleanSupplier current) {
        return new ProvenanceAudit(this::commitProvenance, current);
    }

    private synchronized void commitProvenance(ProvenanceAudit.Entry entry) {
        if (closed) {
            if (entry.event() != SiteAccessCoordinator.Event.PROVENANCE_DENIED)
                throw new IllegalStateException("Provenance release belongs to a retired account");
            // BF3 may deliver a staged denial after sign-out. Reopen only this journal for that one write.
            try (var archived = new AndroidSiteAccessAudit(application, ownerId, phoneId)) {
                archived.commitProvenance(entry);
            }
        } else {
            getWritableDatabase().execSQL(ProvenanceAudit.INSERT, entry.bindings());
        }
    }

    boolean belongsTo(Context context, String ownerId, String phoneId) {
        return getDatabaseName().equals(databaseName(context, ownerId, phoneId));
    }

    @Override public synchronized void close() {
        closed = true;
        super.close();
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE site_access_audit (id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "event TEXT NOT NULL, session_id TEXT, origin TEXT, level TEXT, duration TEXT, "
                + "timestamp_ms INTEGER NOT NULL, source TEXT, refusal TEXT, delivered INTEGER NOT NULL DEFAULT 0, event_key TEXT)");
        db.execSQL("CREATE INDEX site_access_audit_pending ON site_access_audit(delivered, id)");
        db.execSQL("CREATE UNIQUE INDEX site_access_audit_key ON site_access_audit(event_key)");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion == 1 && newVersion == 2) {
            db.execSQL("ALTER TABLE site_access_audit ADD COLUMN event_key TEXT");
            db.execSQL("CREATE UNIQUE INDEX site_access_audit_key ON site_access_audit(event_key)");
        } else throw new IllegalStateException("Unsupported site-access audit version");
    }

    /** A failed insert propagates, so the coordinator cannot publish an unaudited grant. */
    @Override public synchronized void record(SiteAccessCoordinator.AuditRow row) {
        insert(row, null);
    }

    @Override public synchronized void recordGrantOnce(String grantId, SiteAccessCoordinator.AuditRow row) {
        if (!SiteGrant.validId(grantId) || row.event() != SiteAccessCoordinator.Event.GRANT)
            throw new IllegalArgumentException("Invalid grant audit identity");
        insert(row, "grant:" + grantId);
    }

    synchronized SiteAccessCoordinator.AuditRow grantRow(String grantId) {
        if (!SiteGrant.validId(grantId)) throw new IllegalArgumentException("Invalid grant audit identity");
        return rowWithKey("grant:" + grantId);
    }

    @Override public synchronized void recordRevocationOnce(String operationId, String entryId,
            SiteAccessCoordinator.AuditRow row) {
        boolean validEntry = "installed".equals(entryId) || "empty".equals(entryId)
                || (entryId != null && entryId.startsWith("grant:") && SiteGrant.validId(entryId.substring(6)));
        if (!SiteGrant.validId(operationId) || !validEntry || row.event() != SiteAccessCoordinator.Event.REVOCATION)
            throw new IllegalArgumentException("Invalid revoke audit identity");
        insert(row, "revoke:" + operationId + ":" + entryId);
    }

    private void insert(SiteAccessCoordinator.AuditRow row, String key) {
        requireOpen();
        Objects.requireNonNull(row);
        Objects.requireNonNull(row.event());
        Objects.requireNonNull(row.time());
        if ((row.sessionId() != null && !SiteGrant.validId(row.sessionId()))
                || (row.origin() != null && !SiteGrant.isCanonicalOrigin(row.origin()))) {
            throw new IllegalArgumentException("Invalid site-access audit context");
        }
        var values = new ContentValues();
        values.put("event", row.event().name());
        values.put("session_id", row.sessionId());
        values.put("origin", row.origin());
        values.put("level", row.level() == null ? null : row.level().wireName);
        values.put("duration", row.duration() == null ? null : row.duration().wireName);
        values.put("timestamp_ms", row.time().toEpochMilli());
        values.put("source", row.source() == null ? null : row.source().wireName);
        values.put("refusal", row.refusal() == null ? null : row.refusal().wireName);
        values.put("event_key", key);
        if (key == null) getWritableDatabase().insertOrThrow("site_access_audit", null, values);
        else {
            // A crash after this commit but before delivery cleanup must not duplicate the audit event.
            var db = getWritableDatabase();
            db.beginTransaction();
            try {
                var existing = rowWithKey(key);
                if (existing == null) db.insertOrThrow("site_access_audit", null, values);
                else if (!existing.equals(row)) throw new IllegalStateException("Site-access audit key changed its row");
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
        }
    }

    private SiteAccessCoordinator.AuditRow rowWithKey(String key) {
        var rows = readRows("event_key = ?", new String[] {key}, null, 1);
        return rows.isEmpty() ? null : rows.get(0).row();
    }

    /** Local journal outbox. Core projects remote audit rows from verified command results. */
    public synchronized List<PendingRow> pendingRows(int limit) {
        return readRows("delivered = 0", null, "id ASC", limit);
    }

    /** Owner-visible native history includes delivered records; the last ID is a stable page cursor. */
    public synchronized List<PendingRow> historyRows(int limit, long beforeId) {
        if (beforeId < 0) throw new IllegalArgumentException("Invalid audit history cursor");
        return readRows(beforeId == 0 ? null : "id < ?", beforeId == 0 ? null : new String[] {Long.toString(beforeId)},
                "id DESC", limit);
    }

    private List<PendingRow> readRows(String selection, String[] arguments, String order, int limit) {
        requireOpen();
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Invalid audit batch size");
        var result = new ArrayList<PendingRow>();
        try (Cursor cursor = getReadableDatabase().query("site_access_audit", new String[] {
                "id", "event", "session_id", "origin", "level", "duration", "timestamp_ms", "source", "refusal"
        }, selection, arguments, null, null, order, Integer.toString(limit))) {
            while (cursor.moveToNext()) {
                var row = new SiteAccessCoordinator.AuditRow(
                        SiteAccessCoordinator.Event.valueOf(cursor.getString(1).toUpperCase(java.util.Locale.ROOT)),
                        nullable(cursor, 2), nullable(cursor, 3),
                        level(nullable(cursor, 4)), duration(nullable(cursor, 5)), Instant.ofEpochMilli(cursor.getLong(6)),
                        source(nullable(cursor, 7)), refusal(nullable(cursor, 8)));
                result.add(new PendingRow(cursor.getLong(0), row));
            }
        }
        return java.util.Collections.unmodifiableList(result);
    }

    /** Call only after the gateway acknowledges this owner's row; historical local rows remain intact. */
    public synchronized void acknowledge(long id) {
        requireOpen();
        if (id < 1) throw new IllegalArgumentException("Invalid audit row ID");
        var values = new ContentValues();
        values.put("delivered", 1);
        if (getWritableDatabase().update("site_access_audit", values, "id = ?", new String[] {Long.toString(id)}) != 1) {
            throw new IllegalStateException("Unknown site-access audit row");
        }
    }

    private void requireOpen() {
        if (closed) throw new IllegalStateException("Site access history is closed");
    }

    private static String nullable(Cursor cursor, int column) {
        return cursor.isNull(column) ? null : cursor.getString(column);
    }

    private static SiteAccessCoordinator.Level level(String wire) {
        if (wire == null) return null;
        for (var value : SiteAccessCoordinator.Level.values()) if (value.wireName.equals(wire)) return value;
        throw new IllegalStateException("Invalid stored access level");
    }

    private static SiteAccessCoordinator.Duration duration(String wire) {
        if (wire == null) return null;
        for (var value : SiteAccessCoordinator.Duration.values()) if (value.wireName.equals(wire)) return value;
        throw new IllegalStateException("Invalid stored access duration");
    }

    private static SiteAccessCoordinator.Source source(String wire) {
        if (wire == null) return null;
        for (var value : SiteAccessCoordinator.Source.values()) if (value.wireName.equals(wire)) return value;
        throw new IllegalStateException("Invalid stored audit source");
    }

    private static SiteAccessCoordinator.Refusal refusal(String wire) {
        if (wire == null) return null;
        for (var value : SiteAccessCoordinator.Refusal.values()) if (value.wireName.equals(wire)) return value;
        throw new IllegalStateException("Invalid stored refusal");
    }

    private static String databaseName(Context context, String owner, String phone) {
        if (!SiteGrant.validId(owner) || !SiteGrant.validId(phone)) throw new IllegalArgumentException("Invalid audit owner");
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest((owner + "\n" + phone + "\n")
                    .getBytes(StandardCharsets.US_ASCII));
            var name = new StringBuilder("lemma.a20.audit.");
            for (byte value : hash) name.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
            return context.getApplicationContext().getNoBackupFilesDir().toPath().resolve(name + ".db").toString();
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }
}
