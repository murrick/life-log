package com.goodecho.app;

import android.database.sqlite.SQLiteDatabase;

/** Triggers commit source changes and the corresponding immutable delivery snapshots together. */
final class OutboxSchema {
    static void install(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE sync_destination (slot INTEGER PRIMARY KEY CHECK(slot=1), endpoint TEXT NOT NULL, owner TEXT NOT NULL)");
        db.execSQL("CREATE TABLE sync_floor (name TEXT PRIMARY KEY, floor INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE outbox (kind TEXT NOT NULL,id TEXT NOT NULL,revision INTEGER NOT NULL DEFAULT 0,"
                + " span TEXT,session TEXT,start_ms INTEGER,end_ms INTEGER,first_frame INTEGER,last_frame INTEGER,"
                + " label TEXT,format TEXT,media_type TEXT,bytes INTEGER NOT NULL DEFAULT 0,hash TEXT,payload TEXT,"
                + " state TEXT NOT NULL DEFAULT 'WAITING',attempts INTEGER NOT NULL DEFAULT 0,next_attempt INTEGER NOT NULL DEFAULT 0,"
                + " error TEXT,stored_at TEXT,receipt TEXT,PRIMARY KEY(kind,id,revision))");
        db.execSQL("CREATE INDEX outbox_work ON outbox(state,next_attempt)");
        db.execSQL("CREATE TABLE manual_audio (id TEXT PRIMARY KEY, imported_ms INTEGER NOT NULL,bytes INTEGER NOT NULL)");
        remember(db, "sessions");
        remember(db, "chunks");
        remember(db, "events");
        remember(db, "observations");
        remember(db, "gaps");
        trigger(db, "chunks", "UPDATE", "NEW.state='COMPLETE' AND OLD.state='WRITING'",
                "INSERT INTO outbox(kind,id,span,session,start_ms,end_ms,first_frame,last_frame,label,format,media_type,bytes,hash)"
                + " VALUES('audio',NEW.id,NEW.span,NEW.session,NEW.utc,NEW.utc+(NEW.last-NEW.first)/48,"
                + " NEW.first,NEW.last,'CAPTURE','ogg-opus','audio/ogg',NEW.bytes,NEW.sha256)");
        String event = "INSERT INTO outbox(kind,id,revision,span,start_ms,end_ms,first_frame,last_frame,label)"
                + " VALUES('event',NEW.id,1+COALESCE((SELECT MAX(revision) FROM outbox WHERE kind='event' AND id=NEW.id),0),"
                + " NEW.span,NEW.utc,CASE WHEN NEW.state IN ('CLOSED','PROVISIONAL_END') THEN NEW.utc+(NEW.last-NEW.first)/48 END,"
                + " NEW.first,NEW.last,NEW.state)";
        trigger(db, "events", "INSERT", "1", event);
        trigger(db, "events", "UPDATE", "NEW.state<>OLD.state", event);
        String observation = "INSERT INTO outbox(kind,id,span,start_ms,end_ms,first_frame,last_frame,label)"
                + " VALUES('observation',NEW.id,NEW.span,NEW.utc,NEW.end_utc,NEW.first,NEW.last,NEW.state)";
        trigger(db, "observations", "INSERT", "(NEW.end_utc IS NOT NULL OR NEW.state='UNKNOWN' AND NEW.span IS NULL)"
                + " AND length(NEW.id)=36", observation);
        trigger(db, "observations", "UPDATE", "NEW.state='OFF' AND OLD.end_utc IS NULL AND NEW.end_utc IS NOT NULL AND length(NEW.id)=36"
                + " AND NOT EXISTS(SELECT 1 FROM outbox WHERE kind='observation' AND id=NEW.id)", observation);
        trigger(db, "gaps", "UPDATE", "OLD.result='PENDING' AND NEW.result<>'PENDING'",
                "INSERT INTO outbox(kind,id,start_ms,end_ms,label) VALUES('observation',NEW.id,NEW.utc,NEW.end_utc,'CAPTURE_GAP')");
    }

    static void installReferenceFinalization(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE spans ADD COLUMN refs_sealed INTEGER NOT NULL DEFAULT 0");
        db.execSQL("ALTER TABLE outbox ADD COLUMN reference_review INTEGER NOT NULL DEFAULT 0");
        db.execSQL("UPDATE outbox SET reference_review=1 WHERE kind IN ('event','observation')"
                + " AND payload IS NOT NULL AND span IS NOT NULL AND last_frame>first_frame");
        db.execSQL("CREATE INDEX outbox_audio_range ON outbox(span,first_frame,id) WHERE kind='audio'");
    }

    static void closingObservation(SQLiteDatabase db, String id) {
        db.execSQL("INSERT OR IGNORE INTO outbox(kind,id,span,start_ms,end_ms,first_frame,last_frame,label)"
                + " SELECT 'observation',id,span,utc,end_utc,first,last,state FROM observations"
                + " WHERE rowid>(SELECT floor FROM sync_floor WHERE name='observations') AND length(id)=36"
                + " AND (? IS NULL OR id=?)", new Object[]{id, id});
    }

    private static void remember(SQLiteDatabase db, String table) {
        db.execSQL("INSERT INTO sync_floor SELECT '" + table + "',COALESCE(MAX(rowid),0) FROM " + table);
    }

    private static void trigger(SQLiteDatabase db, String table, String operation, String condition, String insert) {
        db.execSQL("CREATE TRIGGER outbox_" + table + "_" + operation + " AFTER " + operation + " ON " + table
                + " WHEN NEW.rowid>(SELECT floor FROM sync_floor WHERE name='" + table + "') AND (" + condition
                + ") BEGIN " + insert + "; END");
    }
}
