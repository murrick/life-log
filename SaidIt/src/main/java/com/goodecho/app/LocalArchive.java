package com.goodecho.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Single disk owner. Input commands contain coordinates only; PCM stays in the L0 ring. */
final class LocalArchive {
    enum Status { READY, SAVING, FALLBACK, QUOTA, ERROR }
    static final String QUOTA_KEY = "local_archive_quota_mib";
    static final int DEFAULT_QUOTA = 1024;
    private static final long HEADER_RESERVE = 1024;
    private static LocalArchive singleton;

    static synchronized LocalArchive get(Context context) {
        if (singleton == null) singleton = new LocalArchive(context.getApplicationContext());
        return singleton;
    }

    final EventIndex index;
    private final Context app;
    private final File directory, imports;
    private long importReservation;
    private boolean importsReady;
    private volatile long importedBytes, importingBytes;
    private final ThreadPoolExecutor io = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(128), task -> new Thread(task, "LifeLog-Store"));
    private final AtomicBoolean packetUpdate = new AtomicBoolean();
    private final ArchiveHandoff handoff = new ArchiveHandoff();
    private volatile Status status = Status.READY;
    private volatile boolean overloaded;
    private volatile long used, stagedBytes;
    private String session, span, gap, observation, observationKind, event;
    private long anchorNs, anchorUtc, spanNumber, spanUtc, next, desiredEnd, observedEnd, checkpointEnd, acceptedEnd;
    private long eventFirst, eventLast, provisionalEnd = -1;
    private volatile boolean intent;
    private boolean fallback;
    private CaptureTimeline.Position position;
    private OpusRingBuffer ring;
    private Chunk chunk;

    private static final class Chunk {
        final String id;
        final File part;
        final OpusFileWriter writer;
        final long first;
        long last, estimated = HEADER_RESERVE;

        Chunk(File directory, long first) throws IOException {
            this.first = last = first;
            id = EventIndex.id();
            part = new File(directory, id + ".part");
            writer = new OpusFileWriter(part, 48000);
        }
    }

    private LocalArchive(Context context) {
        app = context;
        directory = new File(app.getNoBackupFilesDir(), "lifelog-audio");
        imports = new File(app.getNoBackupFilesDir(), "lifelog-imports");
        index = new EventIndex(app);
        submit(() -> {
            if (!directory.mkdir() && !directory.isDirectory()) throw new IOException("Archive directory");
            index.recover();
            try {
                if (!imports.mkdir() && !imports.isDirectory()) throw new IOException("Import directory");
                recoverImports();
                importsReady = true;
            } catch (IOException error) {
                SyncEngine.settings(app).edit().putString("import_error", "IMPORT_STORAGE_UNAVAILABLE").apply();
            }
            try (Cursor rows = index.getReadableDatabase().rawQuery(
                    "SELECT id,bytes FROM chunks WHERE state='COMPLETE'", null)) {
                while (rows.moveToNext()) {
                    String id = rows.getString(0);
                    if (file(id).length() != rows.getLong(1)) mark(id, "CORRUPT");
                }
            }
            detectOrphans();
            updateUsage();
        });
    }

    private void detectOrphans() {
        File[] files = directory.listFiles();
        if (files == null) return;
        for (File file : files) {
            String name = file.getName();
            if (!name.matches("[0-9a-f-]{36}\\.(part|opus)")) continue;
            String id = name.substring(0, 36);
            try (Cursor entry = index.getReadableDatabase().rawQuery("SELECT 1 FROM chunks WHERE id=?", new String[]{id})) {
                if (entry.moveToFirst()) continue;
            }
            index.getWritableDatabase().insertWithOnConflict("observations", null,
                    values("id", "unindexed-" + name, "utc", file.lastModified(), "state", "ARCHIVE_ORPHAN"),
                    android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE);
        }
    }

    void read(Runnable command) { submit(command::run); }

    Status status() { return status; }
    long bytes() { return used + stagedBytes + importedBytes + importingBytes; }

    int quotaMiB() {
        return app.getSharedPreferences(SaidIt.PACKAGE_NAME, Context.MODE_PRIVATE).getInt(QUOTA_KEY, DEFAULT_QUOTA);
    }

    File file(String id) { return new File(directory, id + ".opus"); }

    File importedFile(String id) { return new File(imports, id + ".audio"); }

    private void recoverImports() throws IOException {
        File[] entries = imports.listFiles();
        if (entries == null) throw new IOException("Import directory unavailable");
        for (File file : entries) {
            String name = file.getName();
            int suffix = name.lastIndexOf('.');
            if (suffix < 0 || !ReceiverClient.uuid(name.substring(0, suffix))) continue;
            if (name.endsWith(".part")) java.nio.file.Files.deleteIfExists(file.toPath());
            else if (name.endsWith(".audio")) {
                try (Cursor row = index.getReadableDatabase().rawQuery("SELECT 1 FROM manual_audio WHERE id=?",
                        new String[]{name.substring(0, suffix)})) {
                    if (!row.moveToFirst()) java.nio.file.Files.deleteIfExists(file.toPath());
                }
            }
        }
        syncDirectory(imports);
    }

    <T> java.util.concurrent.Future<T> storageTask(java.util.concurrent.Callable<T> command)
            throws InterruptedException {
        // Only background sync/import callers wait for a full archive queue.
        java.util.concurrent.FutureTask<T> task = new java.util.concurrent.FutureTask<>(command);
        try { io.execute(task); }
        catch (RejectedExecutionException full) { io.getQueue().put(task); }
        return task;
    }

    long reserveImport(long limit) throws IOException {
        if (!importsReady || importReservation != 0) throw new IOException("Import storage unavailable");
        updateUsage();
        long quota = (long) quotaMiB() * 1024 * 1024;
        long current = chunk == null ? 0 : chunk.estimated;
        importReservation = Math.max(0, Math.min(limit, quota - used - importedBytes - current));
        return importReservation;
    }

    void importProgress(long written) { importingBytes = written; }

    void releaseImport() {
        importingBytes = 0;
        importReservation = 0;
        updateUsage();
    }

    static void syncDirectory(File directory) throws IOException {
        try {
            FileDescriptor dir = Os.open(directory.getPath(), OsConstants.O_RDONLY, 0);
            try { Os.fsync(dir); }
            finally { Os.close(dir); }
        } catch (android.system.ErrnoException error) { throw new IOException("Directory sync failed", error); }
    }

    private interface Command { void run() throws Exception; }

    private void submit(Command command) { submit(command, null); }

    private void submit(Command command, OpusRingBuffer.Seal seal) {
        try {
            io.execute(() -> {
                try {
                    if (overloaded && intent) {
                        if (span != null && next < desiredEnd) note("AUDIO_UNAVAILABLE", next, desiredEnd);
                        intent = false;
                        finishChunk();
                    }
                    command.run();
                } catch (Exception failure) {
                    status = Status.ERROR;
                    Log.e("LifeLog-Store", "Local archive operation failed", failure);
                    abandonChunk();
                } finally {
                    if (seal != null) handoff.release(seal);
                }
            });
        } catch (RejectedExecutionException full) {
            if (seal != null) handoff.release(seal);
            // Unknown coverage after overload must never be treated as saved.
            overloaded = true;
            status = Status.ERROR;
        }
    }

    void start(String id, long mono, long utc, OpusRingBuffer sourceRing) {
        submit(() -> {
            if (session != null) end(session, mono);
            index.getWritableDatabase().execSQL(
                    "UPDATE observations SET end_utc=? WHERE state='OFF' AND end_utc IS NULL", new Object[]{utc});
            session = id;
            anchorNs = mono;
            anchorUtc = utc;
            ring = sourceRing;
            overloaded = false;
            if (status != Status.ERROR) status = Status.READY;
            index.add("sessions", values("id", id, "utc", utc, "mono", mono, "state", "ACTIVE"));
        });
    }

    void span(CaptureTimeline.Position pos) {
        submit(() -> {
            if (!pos.sessionId.equals(session)) return;
            closeSpan(acceptedEnd);
            if (gap != null) {
                index.change("gaps", gap, values("end_utc", utc(pos.spanStartNs), "result", "RECOVERED"));
                gap = null;
            }
            span = EventIndex.id();
            spanNumber = pos.spanId;
            position = pos;
            spanUtc = utc(pos.spanStartNs);
            next = desiredEnd = observedEnd = checkpointEnd = acceptedEnd = 0;
            index.add("spans", values("id", span, "session", session, "number", spanNumber,
                    "utc", spanUtc, "mono", pos.spanStartNs, "allowed", pos.persistenceAllowed ? 1 : 0));
            observe(pos.persistenceAllowed ? "UNKNOWN" : "STORAGE_DENIED", 0);
        });
    }

    void gap(String id, long startNs, long lastFrame, String reason, OpusRingBuffer source) {
        OpusRingBuffer.Seal sealed = handoff.seal(source);
        submit(() -> {
            if (!id.equals(session)) return;
            closeSpan(lastFrame);
            if (gap != null) return;
            gap = EventIndex.id();
            index.add("gaps", values("id", gap, "session", session, "utc", utc(startNs),
                    "reason", reason, "result", "PENDING"));
        }, sealed);
    }

    void stop(String id, long endNs, long lastFrame, OpusRingBuffer source) {
        OpusRingBuffer.Seal sealed = handoff.seal(source);
        submit(() -> {
            if (!id.equals(session)) return;
            closeSpan(lastFrame);
            end(id, endNs);
        }, sealed);
    }

    private void end(String id, long endNs) throws Exception {
        closeSpan(acceptedEnd);
        long endUtc = utc(endNs);
        if (gap != null) index.change("gaps", gap, values("end_utc", endUtc, "result", "STOPPED"));
        gap = null;
        index.change("sessions", id, values("end_utc", endUtc, "state", "FINISHED"));
        index.add("observations", values("id", EventIndex.id(), "utc", endUtc, "state", "OFF"));
        session = null;
        ring = null;
    }

    private boolean matches(CaptureTimeline.Position pos) {
        return span != null && pos.sessionId.equals(session) && pos.spanId == spanNumber;
    }

    void analysisBreak(CaptureTimeline.Position pos, boolean loss) {
        if (!loss || !pos.persistenceAllowed) return;
        submit(() -> {
            if (!matches(pos)) return;
            finishIntent();
            finishEvent();
            closeObservation(observedEnd);
            if (pos.startFrame > observedEnd)
                note("DOWNSTREAM_LOSS", observedEnd, pos.startFrame);
            observedEnd = Math.max(observedEnd, pos.startFrame);
            observe("UNKNOWN", observedEnd);
        });
    }

    void analysisFailed(CaptureTimeline.Position pos) {
        if (!pos.persistenceAllowed) return;
        submit(() -> {
            if (!matches(pos) || fallback) return;
            finishEvent();
            if (pos.startFrame > observedEnd) {
                closeObservation(observedEnd);
                note("UNKNOWN", observedEnd, pos.startFrame);
                observedEnd = pos.startFrame;
            }
            observe("FALLBACK_UNKNOWN", observedEnd);
            fallback = true;
            if (overloaded || status == Status.ERROR || status == Status.QUOTA) return;
            status = Status.FALLBACK;
            if (!intent) {
                intent = true;
                next = ArchiveRange.firstPacket(pos.startFrame, next);
                desiredEnd = next;
            }
            flush();
        });
    }

    void observed(CaptureTimeline.Position pos, long at, long requested, long classifiedAt, String kind) {
        // Forbidden spans have only structural metadata from capture, never content observations.
        if (!pos.persistenceAllowed) return;
        submit(() -> {
            if (!matches(pos) || fallback) return;
            acceptedEnd = Math.max(acceptedEnd, at);
            long from = Math.max(pos.startFrame, classifiedAt - 1536);
            if (classifiedAt > observedEnd) {
                if (from > observedEnd) {
                    closeObservation(observedEnd);
                    note("UNKNOWN", observedEnd, from);
                }
                observe(kind, Math.max(observedEnd, from));
                observedEnd = classifiedAt;
            }
            if ("SPEECH".equals(kind) && event == null) {
                eventFirst = requested < 0 ? from : requested;
                event = EventIndex.id();
                eventLast = from;
                index.add("events", values("id", event, "span", span, "utc", frameUtc(eventFirst),
                        "first", eventFirst, "last", eventLast, "state", "OPEN"));
            }
            if (event != null) eventLast = Math.max(eventLast, at);
            if (at - checkpointEnd >= 2 * 48000) {
                checkpointEnd = at;
                index.change("spans", span, values("end_frame", at));
                if (observation != null)
                    index.change("observations", observation, values("end_utc", frameUtc(observedEnd), "last", observedEnd));
                if (event != null && provisionalEnd < 0) index.change("events", event, values("last", eventLast));
            }
            if (overloaded || status == Status.ERROR || status == Status.QUOTA) return;
            if (requested < 0) {
                finishIntent();
            } else {
                if (!intent) {
                    intent = true;
                    next = ArchiveRange.firstPacket(requested, next);
                    desiredEnd = next;
                }
                desiredEnd = Math.max(desiredEnd, ArchiveRange.packetEnd(at));
                flush();
            }
        });
    }

    void boundary(CaptureTimeline.Position pos, BoundaryDetector.Event boundary) {
        if (!pos.persistenceAllowed) return;
        submit(() -> {
            if (!matches(pos) || fallback || event == null) return;
            long left = pos.startFrame + boundary.left() * 3;
            long right = boundary.right() < 0 ? -1 : pos.startFrame + boundary.right() * 3;
            long applied = boundary.state().equals("RESUMED") ? Math.max(eventLast, right) : left;
            provisionalEnd = boundary.state().equals("PROVISIONAL_END") ? left : -1;
            // Keep detector decisions as immutable revisions independent of chunk boundaries.
            android.database.sqlite.SQLiteDatabase db = index.getWritableDatabase();
            db.beginTransaction();
            try {
                index.add("boundaries", values("id", EventIndex.id(), "event", event, "kind", boundary.state(),
                        "left_frame", left, "right_frame", right < 0 ? null : right,
                        "decision_frame", pos.startFrame + boundary.at() * 3,
                        "available_frame", pos.startFrame + boundary.available() * 3));
                index.change("events", event, values("last", Math.max(eventFirst, applied), "state", boundary.state()));
                if (boundary.state().equals("CLOSED")) {
                    event = EventIndex.id();
                    eventFirst = right;
                    eventLast = Math.max(right, eventLast);
                    index.add("events", values("id", event, "span", span, "utc", frameUtc(right),
                            "first", right, "last", eventLast, "state", "OPEN"));
                }
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
        });
    }

    void packetsReady() {
        if (!intent || !packetUpdate.compareAndSet(false, true)) return;
        try {
            io.execute(() -> {
                packetUpdate.set(false);
                if (!intent || overloaded || status == Status.ERROR || status == Status.QUOTA) return;
                try { flush(); }
                catch (Exception e) {
                    status = Status.ERROR;
                    abandonChunk();
                    Log.e("LifeLog-Store", "Packet write failed", e);
                }
            });
        } catch (RejectedExecutionException busy) {
            packetUpdate.set(false); // The next analysis observation also drains available packets.
        }
    }

    private void flush() throws Exception {
        if (fallback) {
            long end = handoff.end(ring, position);
            if (end > desiredEnd) desiredEnd = end;
            if (end > observedEnd) observedEnd = end;
            if (end > acceptedEnd) acceptedEnd = end;
            if (observedEnd - checkpointEnd >= 2 * 48000L) {
                checkpointEnd = observedEnd;
                index.change("spans", span, values("end_frame", observedEnd));
                index.change("observations", observation, values("end_utc", frameUtc(observedEnd),
                        "last", observedEnd));
            }
        }
        for (OpusRingBuffer.Packet packet : handoff.read(ring, position, next, desiredEnd)) {
            if (packet.first > next) {
                finishChunk();
                note("AUDIO_UNAVAILABLE", next, packet.first);
                next = packet.first;
            }
            long size = ArchiveRange.packetBytes(packet.bytes.length);
            long quota = (long) quotaMiB() * 1024 * 1024;
            if (!ArchiveRange.fitsQuota(quota, used + importedBytes + importReservation, chunk == null ? HEADER_RESERVE : chunk.estimated, size)) {
                finishChunk();
                status = Status.QUOTA;
                note("QUOTA", next, desiredEnd);
                intent = false;
                return;
            }
            if (chunk == null) {
                chunk = new Chunk(directory, next);
                index.add("chunks", values("id", chunk.id, "session", session, "span", span, "utc", frameUtc(next),
                        "first", next, "last", next, "state", "WRITING"));
                status = fallback ? Status.FALLBACK : Status.SAVING;
            }
            chunk.writer.writeFrame(packet.bytes, 0, packet.bytes.length);
            next = chunk.last = packet.first + OpusRingBuffer.FRAME_SIZE;
            chunk.estimated += size;
            if (chunk.last - chunk.first == ArchiveRange.CHUNK_FRAMES) finishChunk();
        }
        stagedBytes = chunk == null ? 0 : chunk.part.length();
    }

    private void finishIntent() throws Exception {
        if (intent && !overloaded && status != Status.ERROR && status != Status.QUOTA) {
            flush();
            if (intent && next < desiredEnd) note("AUDIO_UNAVAILABLE", next, desiredEnd);
        }
        intent = false;
        finishChunk();
    }

    private void finishChunk() throws Exception {
        if (chunk == null) return;
        Chunk closing = chunk;
        chunk = null;
        try {
            closing.writer.close();
            if (closing.writer.getTotalPcmSamples() != closing.last - closing.first)
                throw new IOException("PCM coordinate mismatch");
            try (RandomAccessFile file = new RandomAccessFile(closing.part, "rw")) { file.getFD().sync(); }
            String hash = StoredOgg.inspect(closing.part, closing.last - closing.first);
            File finalFile = file(closing.id);
            if (finalFile.exists() || !closing.part.renameTo(finalFile)) throw new IOException("Chunk publish");
            FileDescriptor dir = Os.open(directory.getPath(), OsConstants.O_RDONLY, 0);
            try { Os.fsync(dir); }
            finally { Os.close(dir); }
            index.change("chunks", closing.id, values("last", closing.last, "bytes", finalFile.length(),
                    "sha256", hash, "state", "COMPLETE"));
            if (status == Status.SAVING) status = Status.READY;
        } catch (Exception failure) {
            mark(closing.id, "CORRUPT");
            throw failure;
        } finally {
            stagedBytes = 0;
            updateUsage();
        }
    }

    private void abandonChunk() {
        if (chunk == null) return;
        Chunk broken = chunk;
        chunk = null;
        stagedBytes = 0;
        try { broken.writer.close(); }
        catch (IOException ignored) { }
        try { mark(broken.id, "INTERRUPTED"); updateUsage(); }
        catch (RuntimeException e) { Log.e("LifeLog-Store", "Cannot mark interrupted chunk", e); }
    }

    private void mark(String id, String state) { index.change("chunks", id, values("state", state)); }

    File verified(EventIndex.Fragment fragment) throws IOException {
        File file = file(fragment.id);
        try {
            if (!StoredOgg.inspect(file, fragment.last - fragment.first).equals(fragment.hash))
                throw new IOException("Chunk SHA-256 mismatch");
            return file;
        } catch (IOException invalid) {
            index.getWritableDatabase().execSQL("UPDATE chunks SET state='CORRUPT' WHERE id=? AND state='COMPLETE'",
                    new Object[]{fragment.id});
            throw invalid;
        }
    }

    void refreshUsage() { updateUsage(); }

    private void updateUsage() {
        File[] entries = directory.listFiles();
        if (entries == null) return;
        long total = 0;
        for (File entry : entries) if (chunk == null || !entry.equals(chunk.part)) total += entry.length();
        used = total;
        File[] saved = imports.listFiles((dir, name) -> name.endsWith(".audio") || !importsReady && name.endsWith(".part"));
        if (saved != null) {
            long importTotal = 0;
            for (File file : saved) importTotal += file.length();
            importedBytes = importTotal;
        }
    }

    private void closeSpan(long lastFrame) throws Exception {
        if (span == null) return;
        if (fallback && intent) desiredEnd = Math.max(desiredEnd, ArchiveRange.packetEnd(lastFrame));
        finishIntent();
        finishEvent();
        if (fallback) {
            closeObservation(Math.max(lastFrame, observedEnd));
            if (status == Status.FALLBACK) status = Status.READY;
            fallback = false;
        } else if (position.persistenceAllowed && lastFrame > observedEnd) {
            closeObservation(observedEnd);
            note("UNKNOWN", observedEnd, lastFrame);
        } else closeObservation(Math.max(lastFrame, observedEnd));
        index.change("spans", span, values("end_frame", Math.max(lastFrame, observedEnd)));
        span = null;
        position = null;
    }

    private void finishEvent() {
        if (event == null) return;
        long end = provisionalEnd < 0 ? eventLast : provisionalEnd;
        index.change("events", event, values("last", Math.max(eventFirst, end), "state", "INCOMPLETE"));
        event = null;
        provisionalEnd = -1;
    }

    private void observe(String kind, long frame) {
        if (observation != null && kind.equals(observationKind)) return;
        closeObservation(frame);
        observation = EventIndex.id();
        observationKind = kind;
        index.add("observations", values("id", observation, "span", span, "utc", frameUtc(frame), "first", frame, "last", frame, "state", kind));
    }

    private void closeObservation(long frame) {
        if (observation == null) return;
        index.closeObservation(observation, frameUtc(frame), frame);
        observation = null;
    }

    private void note(String kind, long first, long last) {
        if (last <= first) return;
        index.add("observations", values("id", EventIndex.id(), "span", span,
                "utc", frameUtc(first), "end_utc", frameUtc(last), "first", first, "last", last, "state", kind));
    }

    private long utc(long ns) { return anchorUtc + (ns - anchorNs) / 1000000; }
    private long frameUtc(long frame) { return spanUtc + frame / 48; }

    private static ContentValues values(Object... pairs) {
        ContentValues row = new ContentValues();
        for (int i = 0; i < pairs.length; i += 2) {
            String key = (String) pairs[i];
            Object value = pairs[i + 1];
            if (value == null) row.putNull(key);
            else if (value instanceof Number) row.put(key, ((Number) value).longValue());
            else row.put(key, (String) value);
        }
        return row;
    }
}
