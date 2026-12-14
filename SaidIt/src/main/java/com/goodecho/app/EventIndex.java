package com.goodecho.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Private, versioned metadata. Files are published separately before marking COMPLETE. */
final class EventIndex extends SQLiteOpenHelper {
    private final Context app;

    EventIndex(Context context) {
        super(context, new java.io.File(context.getNoBackupFilesDir(), "lifelog-events.db").getPath(), null, 3);
        app = context.getApplicationContext();
    }

    @Override public void onConfigure(SQLiteDatabase db) {
        db.execSQL("PRAGMA synchronous=FULL");
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE sessions (id TEXT PRIMARY KEY, utc INTEGER NOT NULL, mono INTEGER NOT NULL, "
                + "end_utc INTEGER, state TEXT NOT NULL)");
        db.execSQL("CREATE TABLE spans (id TEXT PRIMARY KEY, session TEXT NOT NULL, number INTEGER NOT NULL, "
                + "utc INTEGER NOT NULL, mono INTEGER NOT NULL, end_frame INTEGER NOT NULL DEFAULT 0, allowed INTEGER NOT NULL, "
                + "UNIQUE(session,number))");
        db.execSQL("CREATE TABLE gaps (id TEXT PRIMARY KEY, session TEXT NOT NULL, utc INTEGER NOT NULL, "
                + "end_utc INTEGER, reason TEXT NOT NULL, result TEXT NOT NULL)");
        db.execSQL("CREATE TABLE chunks (id TEXT PRIMARY KEY, session TEXT NOT NULL, span TEXT NOT NULL, "
                + "utc INTEGER NOT NULL, first INTEGER NOT NULL, last INTEGER NOT NULL, bytes INTEGER NOT NULL DEFAULT 0, "
                + "sha256 TEXT, state TEXT NOT NULL, UNIQUE(span,first))");
        db.execSQL("CREATE TABLE events (id TEXT PRIMARY KEY, span TEXT NOT NULL, utc INTEGER NOT NULL, "
                + "first INTEGER NOT NULL, last INTEGER NOT NULL, state TEXT NOT NULL)");
        db.execSQL("CREATE TABLE boundaries (id TEXT PRIMARY KEY, event TEXT NOT NULL, kind TEXT NOT NULL, "
                + "left_frame INTEGER NOT NULL, right_frame INTEGER, decision_frame INTEGER NOT NULL, "
                + "available_frame INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE observations (id TEXT PRIMARY KEY, span TEXT, utc INTEGER NOT NULL, "
                + "end_utc INTEGER, first INTEGER NOT NULL DEFAULT 0, last INTEGER NOT NULL DEFAULT 0, state TEXT NOT NULL)");
        db.execSQL("CREATE INDEX chunk_span ON chunks(span, state, first, last)");
        OutboxSchema.install(db);
        OutboxSchema.installReferenceFinalization(db);
    }

    @Override public void onUpgrade(SQLiteDatabase db, int from, int to) {
        if (to != 3 || from < 1 || from > 2) throw new IllegalStateException("Unsupported Event Store upgrade");
        if (from == 1) OutboxSchema.install(db);
        OutboxSchema.installReferenceFinalization(db);
    }

    static String id() { return UUID.randomUUID().toString(); }

    void add(String table, ContentValues values) {
        getWritableDatabase().insertOrThrow(table, null, values);
        if ("observations".equals(table) || "events".equals(table)) scheduleDelivery();
    }

    void change(String table, String id, ContentValues values) {
        getWritableDatabase().update(table, values, "id=?", new String[]{id});
        if ("COMPLETE".equals(values.getAsString("state")) || "gaps".equals(table)) scheduleDelivery();
    }

    private void scheduleDelivery() {
        // A periodic job also restores work if coalesced scheduling is denied.
        try { SyncEngine.batch(app); }
        catch (RuntimeException unavailable) { /* Local persistence has already succeeded. */ }
    }

    void recover() {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.execSQL("UPDATE chunks SET state='INTERRUPTED' WHERE state='WRITING'");
            db.execSQL("INSERT INTO observations(id,utc,state) "
                    + "SELECT CASE WHEN rowid<=(SELECT floor FROM sync_floor WHERE name='sessions')"
                    + " THEN lower(hex(randomblob(16))) ELSE lower(hex(randomblob(4))||'-'||hex(randomblob(2))||'-4'||substr(hex(randomblob(2)),2)"
                    + "||'-8'||substr(hex(randomblob(2)),2)||'-'||hex(randomblob(6))) END, COALESCE((SELECT MAX(spans.utc+end_frame/48) "
                    + "FROM spans WHERE spans.session=sessions.id),sessions.utc), 'UNKNOWN' FROM sessions WHERE state='ACTIVE'");
            db.execSQL("UPDATE sessions SET state='INTERRUPTED' WHERE state='ACTIVE'");
            db.execSQL("UPDATE gaps SET result='INTERRUPTED' WHERE result='PENDING'");
            db.execSQL("UPDATE events SET state='INCOMPLETE' WHERE state IN ('OPEN','PROVISIONAL_END','RESUMED')");
            OutboxSchema.closingObservation(db, null);
            // Startup recovery runs before the archive worker can open another span.
            db.execSQL("UPDATE spans SET refs_sealed=1 WHERE refs_sealed=0");
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    void sealSpan(String id, long endFrame) {
        getWritableDatabase().execSQL("UPDATE spans SET end_frame=?,refs_sealed=1 WHERE id=?",
                new Object[]{endFrame, id});
        scheduleDelivery();
    }

    void closeObservation(String id, long utc, long frame) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.execSQL("UPDATE observations SET end_utc=?,last=? WHERE id=?", new Object[]{utc, frame, id});
            OutboxSchema.closingObservation(db, id);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    static final class Row {
        final String id, type, state, span;
        final long utc, end, first, last;

        Row(Cursor row) {
            id = row.getString(0);
            type = row.getString(1);
            state = row.getString(2);
            span = row.getString(3);
            utc = row.getLong(4);
            end = row.isNull(5) ? -1 : row.getLong(5);
            first = row.getLong(6);
            last = row.getLong(7);
        }
    }

    List<Row> page(int offset) {
        String sql = "SELECT * FROM ("
                + "SELECT id,'EVENT' type,state,span,utc,utc+(last-first)/48 end_ms,first,last FROM events UNION ALL "
                + "SELECT id,'CHUNK',state,span,utc,utc+(last-first)/48,first,last FROM chunks UNION ALL "
                + "SELECT id,'OBSERVATION',state,span,utc,end_utc,first,last FROM observations UNION ALL "
                + "SELECT id,'IMPORT',CASE WHEN EXISTS(SELECT 1 FROM outbox "
                + "WHERE kind='audio' AND outbox.id=manual_audio.id AND state IN ('PURGING','PURGED')) "
                + "THEN 'PURGED' ELSE 'LOCAL' END,NULL,imported_ms,NULL,0,0 FROM manual_audio UNION ALL "
                + "SELECT id,'GAP',reason,NULL,utc,end_utc,0,0 FROM gaps UNION ALL "
                + "SELECT id,'SESSION',state,NULL,utc,end_utc,0,0 FROM sessions"
                + ") ORDER BY utc DESC,id LIMIT 40 OFFSET ?";
        List<Row> rows = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(sql, new String[]{Integer.toString(offset)})) {
            while (cursor.moveToNext()) rows.add(new Row(cursor));
        }
        return rows;
    }

    static final class Fragment {
        final String id, hash;
        final long first, last, from, to;

        Fragment(String id, long first, long last, long from, long to, String hash) {
            this.id = id;
            this.first = first;
            this.last = last;
            this.from = from;
            this.to = to;
            this.hash = hash;
        }
    }

    List<Fragment> fragments(Row row, int offset) {
        List<Fragment> result = new ArrayList<>();
        if (row.span == null || row.last <= row.first) return result;
        String where = row.type.equals("CHUNK") ? "id=?" : "span=? AND first<? AND last>?";
        String[] args = row.type.equals("CHUNK") ? new String[]{row.id, Integer.toString(offset)}
                : new String[]{row.span, Long.toString(row.last), Long.toString(row.first), Integer.toString(offset)};
        try (Cursor c = getReadableDatabase().rawQuery("SELECT id,first,last,sha256 FROM chunks WHERE state='COMPLETE' AND "
                + where + " ORDER BY first LIMIT 40 OFFSET ?", args)) {
            while (c.moveToNext()) {
                long first = c.getLong(1), last = c.getLong(2);
                result.add(new Fragment(c.getString(0), first, last, Math.max(first, row.first),
                        Math.min(last, row.last), c.getString(3)));
            }
        }
        return result;
    }

    boolean deliveredWithoutCopy(Row row) {
        if (row.state.equals("PURGED")) return true;
        if (row.span == null || row.type.equals("CHUNK")) return false;
        try (Cursor found = getReadableDatabase().rawQuery("SELECT 1 FROM chunks WHERE span=? AND state='PURGED'"
                + " AND first<CAST(? AS INTEGER) AND last>CAST(? AS INTEGER) LIMIT 1",
                new String[]{row.span, Long.toString(row.last), Long.toString(row.first)})) {
            return found.moveToFirst();
        }
    }

    String importHash(String id) {
        try (Cursor row = getReadableDatabase().rawQuery("SELECT hash FROM outbox WHERE kind='audio' AND id=?"
                + " AND label='MANUAL_IMPORT' AND state NOT IN ('PURGING','PURGED')", new String[]{id})) {
            return row.moveToFirst() ? row.getString(0) : null;
        }
    }

    long availableFrames(Row row) {
        if (row.span == null || row.last <= row.first) return 0;
        String where = row.type.equals("CHUNK") ? " AND id=?" : "";
        List<String> args = new ArrayList<>(java.util.Arrays.asList(Long.toString(row.last), Long.toString(row.first),
                row.span, Long.toString(row.last), Long.toString(row.first)));
        if (row.type.equals("CHUNK")) args.add(row.id);
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COALESCE(SUM(MIN(last,CAST(? AS INTEGER))-MAX(first,CAST(? AS INTEGER))),0) FROM chunks "
                + "WHERE state='COMPLETE' AND span=? AND first<? AND last>?" + where, args.toArray(new String[0]))) {
            return c.moveToFirst() ? c.getLong(0) : 0;
        }
    }
}
