package com.goodecho.app;

import java.util.Arrays;

/** Worker-owned coordinates and one bounded, nonblocking downstream mailbox. */
final class CaptureTimeline {
    static final class Position {
        final String sessionId;
        final long spanId, startFrame, spanStartNs, sessionStartNs, sessionStartUtcMs;
        final int deviceType, deviceId;
        final boolean persistenceAllowed;

        Position(String sessionId, long spanId, long startFrame, long spanStartNs,
                 int deviceType, int deviceId, boolean persistenceAllowed,
                 long sessionStartNs, long sessionStartUtcMs) {
            this.sessionStartNs = sessionStartNs;
            this.sessionStartUtcMs = sessionStartUtcMs;
            this.sessionId = sessionId;
            this.spanId = spanId;
            this.startFrame = startFrame;
            this.spanStartNs = spanStartNs;
            this.deviceType = deviceType;
            this.deviceId = deviceId;
            this.persistenceAllowed = persistenceAllowed;
        }

        Position advance(long frames) {
            return new Position(sessionId, spanId, startFrame + frames, spanStartNs,
                    deviceType, deviceId, persistenceAllowed, sessionStartNs, sessionStartUtcMs);
        }
    }

    static final class Block {
        final Position position;
        final byte[] pcm;
        final long downstreamLostFrames;

        Block(Position position, byte[] pcm, long downstreamLostFrames) {
            this.position = position;
            this.pcm = pcm;
            this.downstreamLostFrames = downstreamLostFrames;
        }
    }

    static final class Gap {
        final long startNs, endNs;
        final String reason, result;

        Gap(long startNs, long endNs, String reason, String result) {
            this.startNs = startNs;
            this.endNs = endNs;
            this.reason = reason;
            this.result = result;
        }
    }

    private String sessionId;
    private long sessionStartNs, sessionStartUtcMs;
    private long spanId, spanFrames, spanStart, lastEnd, gapStart = -1;
    private int deviceType, deviceId;
    private String reason;
    private boolean open;
    private volatile boolean subscribed;
    private Block pending;
    private long lostFrames;
    Gap lastGap;
    long acceptedFrames, gaps;

    synchronized void start(String id, long startNs, long startUtcMs) {
        sessionId = id;
        sessionStartNs = startNs;
        sessionStartUtcMs = startUtcMs;
        spanId = spanFrames = spanStart = lastEnd = acceptedFrames = gaps = 0;
        gapStart = -1;
        lastGap = null;
        pending = null;
        lostFrames = 0;
        open = false;
    }

    long spanFrames() { return spanFrames; }

    long gapStartNs() { return gapStart; }

    boolean isOpen() { return open; }

    Position accept(byte[] pcm, int bytes, long now, int type, int id, boolean mayPersist) {
        if (!open) {
            spanId++;
            spanFrames = 0;
            spanStart = Math.max(lastEnd, Math.max(sessionStartNs, now - duration(bytes / 2)));
            deviceType = type;
            deviceId = id;
            open = true;
            closeGap(spanStart, "RECOVERED");
        }
        Position position = new Position(sessionId, spanId, spanFrames, spanStart, deviceType, deviceId, mayPersist,
                sessionStartNs, sessionStartUtcMs);
        spanFrames += bytes / 2;
        acceptedFrames += bytes / 2;
        lastEnd = spanStart + duration(spanFrames);
        if (subscribed) offer(position, pcm, bytes);
        return position;
    }

    private static long duration(long frames) {
        return frames / 48000 * 1000000000L + frames % 48000 * 1000000000L / 48000;
    }

    void interrupt(long now, String reason) {
        open = false;
        if (gapStart >= 0) return;
        gapStart = spanId == 0 ? now : Math.min(now, lastEnd);
        this.reason = reason;
        gaps++;
    }

    void finish(long now) {
        open = false;
        closeGap(now, "STOPPED");
        synchronized (this) { pending = null; lostFrames = 0; }
    }

    private void closeGap(long now, String result) {
        if (gapStart < 0) return;
        lastGap = new Gap(gapStart, Math.max(gapStart, now), reason, result);
        gapStart = -1;
    }

    synchronized void subscribe(boolean enabled) {
        subscribed = enabled;
        pending = null;
        lostFrames = 0;
    }

    private synchronized void offer(Position position, byte[] pcm, int bytes) {
        if (!subscribed) return;
        if (pending != null) lostFrames += pending.pcm.length / 2;
        pending = new Block(position, Arrays.copyOf(pcm, bytes), lostFrames);
    }

    synchronized Block poll(String id, long span) {
        if (pending == null || !id.equals(pending.position.sessionId) || span != pending.position.spanId)
            return null;
        return poll();
    }

    synchronized Block poll() {
        Block block = pending;
        pending = null;
        lostFrames = 0;
        return block;
    }
}
