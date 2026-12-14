package com.goodecho.app;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.time.Instant;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class DeliveryStore {
    private static final String KEY = "kind=? AND id=? AND revision=?";
    private static final String SELECT = "SELECT kind,id,revision,span,session,start_ms,end_ms,first_frame,last_frame,"
            + " label,format,media_type,bytes,hash,payload,attempts FROM outbox";
    private static final String REFERENCES_READY =
            "(span IS NULL OR kind='audio' OR last_frame<=first_frame"
            + " OR EXISTS(SELECT 1 FROM spans WHERE spans.id=outbox.span AND refs_sealed=1))";
    private final EventIndex index;

    DeliveryStore(EventIndex index) { this.index = index; }

    static final class Item {
        final String kind, id, span, session, label, format, media, hash, payload;
        final Long start, end;
        final long revision, first, last, bytes;
        final int attempts;

        Item(Cursor row) {
            kind = row.getString(0); id = row.getString(1); revision = row.getLong(2);
            span = row.getString(3); session = row.getString(4);
            start = row.isNull(5) ? null : row.getLong(5);
            end = row.isNull(6) ? null : row.getLong(6);
            first = row.getLong(7); last = row.getLong(8); label = row.getString(9);
            format = row.getString(10); media = row.getString(11);
            bytes = row.getLong(12); hash = row.getString(13); payload = row.getString(14);
            attempts = row.getInt(15);
        }

        String[] key() { return new String[]{kind, id, Long.toString(revision)}; }
    }

    private SQLiteDatabase db() { return index.getWritableDatabase(); }

    void bind(String endpoint, String owner) throws ReceiverClient.Failure {
        SQLiteDatabase db = db();
        db.beginTransaction();
        try {
            try (Cursor pinned = db.rawQuery("SELECT endpoint,owner FROM sync_destination WHERE slot=1", null)) {
                if (!pinned.moveToFirst())
                    db.execSQL("INSERT INTO sync_destination VALUES(1,?,?)", new Object[]{endpoint, owner});
                else if (!endpoint.equals(pinned.getString(0)) || !owner.equals(pinned.getString(1)))
                    throw new ReceiverClient.Failure("DESTINATION_MISMATCH", false);
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    void checkEndpoint(String endpoint) throws ReceiverClient.Failure {
        try (Cursor pinned = db().rawQuery("SELECT endpoint FROM sync_destination WHERE slot=1", null)) {
            if (pinned.moveToFirst() && !endpoint.equals(pinned.getString(0)))
                throw new ReceiverClient.Failure("DESTINATION_MISMATCH", false);
        }
    }

    Item next() {
        try (Cursor row = db().rawQuery(SELECT + " WHERE state='WAITING' AND next_attempt<=? AND " + REFERENCES_READY
                + " ORDER BY next_attempt,rowid LIMIT 1",
                new String[]{Long.toString(System.currentTimeMillis())})) {
            return row.moveToFirst() ? new Item(row) : null;
        }
    }

    String prepare(Item item) throws JSONException, ReceiverClient.Failure {
        if (item.payload != null) return item.payload;
        JSONObject data = new JSONObject().put("schema_version", 1)
                .put("start_utc", utc(item.start)).put("end_utc", utc(item.end));
        if ("audio".equals(item.kind)) {
            data.put("source", item.label).put("format", item.format).put("media_type", item.media)
                    .put("size_bytes", item.bytes).put("sha256", item.hash);
            if ("CAPTURE".equals(item.label))
                data.put("session_id", item.session).put("span_id", item.span).put("start_frame", item.first)
                        .put("frame_count", item.last - item.first).put("sample_rate_hz", 48000);
        } else {
            data.put("kind", item.label);
            JSONArray refs = references(item);
            if (refs.length() > 0) data.put("audio_refs", refs);
        }
        String exact = data.toString();
        if (exact.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 16384)
            throw new ReceiverClient.Failure("DESCRIPTOR_TOO_LARGE", false);
        ContentValues update = new ContentValues();
        update.put("payload", exact);
        db().update("outbox", update, KEY, item.key());
        return exact;
    }

    private JSONArray references(Item item) throws JSONException, ReceiverClient.Failure {
        JSONArray refs = new JSONArray();
        if (item.span != null && item.last > item.first) {
            try (Cursor chunks = db().rawQuery("SELECT id,first_frame,last_frame FROM outbox"
                    + " WHERE kind='audio' AND span=? AND first_frame<CAST(? AS INTEGER) AND last_frame>CAST(? AS INTEGER)"
                    + " ORDER BY first_frame,id LIMIT 129",
                    new String[]{item.span, Long.toString(item.last), Long.toString(item.first)})) {
                while (chunks.moveToNext()) {
                    if (refs.length() == 128) throw new ReceiverClient.Failure("TOO_MANY_AUDIO_REFS", false);
                    long first = chunks.getLong(1);
                    long from = Math.max(first, item.first);
                    refs.put(new JSONObject().put("object_id", chunks.getString(0)).put("start_frame", from - first)
                            .put("frame_count", Math.min(chunks.getLong(2), item.last) - from));
                }
            }
        }
        return refs;
    }

    // Only v2 payloads can predate the seal. A persisted payload may already have reached the Receiver.
    void reconcileLegacyReferences() {
        SQLiteDatabase db = db();
        try (Cursor rows = db.rawQuery(SELECT + " WHERE reference_review=1 AND " + REFERENCES_READY
                + " ORDER BY rowid LIMIT 32", null)) {
            while (rows.moveToNext()) {
                Item item = new Item(rows);
                int review = 0;
                try {
                    JSONArray before = new JSONObject(item.payload).optJSONArray("audio_refs");
                    if (!sameReferences(before, references(item))) {
                        if ("event".equals(item.kind)) appendReferenceRevision(item);
                        else review = 2;
                    }
                } catch (JSONException | ReceiverClient.Failure invalid) {
                    review = 2;
                }
                db.execSQL("UPDATE outbox SET reference_review=? WHERE " + KEY,
                        new Object[]{review, item.kind, item.id, item.revision});
            }
        }
    }

    static boolean sameReferences(JSONArray before, JSONArray after) throws JSONException {
        if (before == null) return after.length() == 0;
        if (before.length() != after.length()) return false;
        for (int i = 0; i < before.length(); i++) {
            JSONObject old = before.getJSONObject(i), complete = after.getJSONObject(i);
            if (!old.getString("object_id").equals(complete.getString("object_id"))
                    || old.getLong("start_frame") != complete.getLong("start_frame")
                    || old.getLong("frame_count") != complete.getLong("frame_count")) return false;
        }
        return true;
    }

    private void appendReferenceRevision(Item item) {
        // Copy only the latest revision. Any newer revision already describes a newer event state.
        db().execSQL("INSERT INTO outbox(kind,id,revision,span,start_ms,end_ms,first_frame,last_frame,label)"
                + " SELECT kind,id,revision+1,span,start_ms,end_ms,first_frame,last_frame,label FROM outbox"
                + " WHERE kind='event' AND id=? AND revision=?"
                + " AND NOT EXISTS(SELECT 1 FROM outbox newer WHERE newer.kind='event'"
                + " AND newer.id=outbox.id AND newer.revision>outbox.revision)", new Object[]{item.id, item.revision});
    }

    private static Object utc(Long millis) {
        return millis == null ? JSONObject.NULL : Instant.ofEpochMilli(millis).toString();
    }

    void delivered(Item item, JSONObject ack) {
        ContentValues update = new ContentValues();
        update.put("state", "ACK");
        update.put("stored_at", ack.optString("stored_at"));
        update.put("receipt", ack.toString());
        update.putNull("error");
        db().update("outbox", update, KEY, item.key());
    }

    void fail(Item item, ReceiverClient.Failure error) {
        ContentValues update = new ContentValues();
        int attempts = Math.min(20, item.attempts + 1);
        update.put("attempts", attempts);
        update.put("error", error.code);
        if (error.temporary)
            update.put("next_attempt", System.currentTimeMillis() + Math.min(3600_000L, 30_000L << Math.min(7, attempts - 1)));
        else update.put("state", "BLOCKED");
        db().update("outbox", update, KEY, item.key());
    }

    void retryAuthentication() {
        db().execSQL("UPDATE outbox SET state='WAITING', next_attempt=0, attempts=0,error=NULL"
                + " WHERE state='BLOCKED' AND error IN ('INVALID_CREDENTIALS','USER_DISABLED','DEVICE_NOT_ALLOWED','HTTP_401','HTTP_403')");
    }

    void addImport(String id, long imported, long size, String hash, String type, String format) {
        SQLiteDatabase db = db();
        db.beginTransaction();
        try {
            db.execSQL("INSERT INTO manual_audio VALUES(?,?,?)", new Object[]{id, imported, size});
            db.execSQL("INSERT INTO outbox(kind,id,label,format,media_type,bytes,hash)"
                    + " VALUES('audio',?,'MANUAL_IMPORT',?,?,?,?)", new Object[]{id, format, type, size, hash});
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    void purge(LocalArchive archive, java.util.function.BooleanSupplier startMore) throws java.io.IOException {
        SQLiteDatabase db = db();
        String criteria = startMore.getAsBoolean() ? "state IN ('ACK','PURGING')" : "state='PURGING'";
        try (Cursor rows = db.rawQuery("SELECT id,label,state FROM outbox WHERE kind='audio' AND "
                + criteria + " AND receipt IS NOT NULL ORDER BY rowid LIMIT 64", null)) {
            while (rows.moveToNext()) {
                String id = rows.getString(0);
                boolean captured = "CAPTURE".equals(rows.getString(1));
                if (!"PURGING".equals(rows.getString(2))) {
                    if (!startMore.getAsBoolean()) continue;
                    db.beginTransaction();
                    try {
                        db.execSQL("UPDATE outbox SET state='PURGING' WHERE kind='audio' AND id=?", new Object[]{id});
                        if (captured) db.execSQL("UPDATE chunks SET state='PURGED' WHERE id=?", new Object[]{id});
                        db.setTransactionSuccessful();
                    } finally { db.endTransaction(); }
                }
                java.io.File file = captured ? archive.file(id) : archive.importedFile(id);
                java.nio.file.Files.deleteIfExists(file.toPath());
                LocalArchive.syncDirectory(file.getParentFile());
                db.execSQL("UPDATE outbox SET state='PURGED' WHERE kind='audio' AND id=?", new Object[]{id});
            }
        }
    }

    String summary() {
        try (Cursor totals = db().rawQuery("SELECT SUM(state IN ('WAITING','BLOCKED')),"
                + " SUM(CASE WHEN state IN ('WAITING','BLOCKED') THEN bytes ELSE 0 END),"
                + " SUM(state IN ('ACK','PURGING','PURGED')),SUM(error IS NOT NULL),MAX(stored_at),"
                + " SUM(reference_review=2) FROM outbox", null);
             Cursor errors = db().rawQuery("SELECT error,COUNT(*) FROM outbox WHERE error IS NOT NULL"
                     + " GROUP BY error ORDER BY COUNT(*) DESC,error", null)) {
            totals.moveToFirst();
            StringBuilder details = new StringBuilder();
            while (errors.moveToNext()) details.append("\n").append(errors.getString(0)).append(": ").append(errors.getLong(1));
            if (totals.getLong(5) > 0) details.append("\nСтарые записи с неполными ссылками: ").append(totals.getLong(5));
            String date = totals.isNull(4) ? "—" : totals.getString(4);
            return "Ожидают: " + totals.getLong(0) + " · " + totals.getLong(1) + " байт\nДоставлено: " + totals.getLong(2)
                    + "\nС ошибками: " + totals.getLong(3) + "\nПоследняя доставка: " + date + details;
        }
    }
}
