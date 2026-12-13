package com.goodecho.app;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

public class OpusRingBuffer {

    public static final int FRAME_SIZE = 960;

    private static final int AVG_FRAME_OVERHEAD = 32;
    public static final int AVG_FRAME_BUDGET = 60 + AVG_FRAME_OVERHEAD;

    static final int MAX_FRAMES = 6000;
    static final int MAX_PACKET_BYTES = 4096;

    private byte[][] frames = new byte[0][];
    private CaptureTimeline.Position[] positions = new CaptureTimeline.Position[0];
    private long byteBudget;
    private boolean persistenceAllowed = true;
    private int head;
    private int count;
    private int capacity;
    private int totalFrameBytes;

    public synchronized void allocate(long byteBudget) {
        this.byteBudget = Math.min(byteBudget, (long) MAX_FRAMES * (MAX_PACKET_BYTES + AVG_FRAME_OVERHEAD));
        int maxFrames = (int) Math.min(MAX_FRAMES, this.byteBudget / AVG_FRAME_BUDGET);
        if (maxFrames < 1) maxFrames = 1;
        capacity = maxFrames;
        frames = new byte[capacity][];
        positions = new CaptureTimeline.Position[capacity];
        head = 0;
        count = 0;
        totalFrameBytes = 0;
    }

    public synchronized long getAllocatedSize() {
        return totalFrameBytes + (long) count * AVG_FRAME_OVERHEAD;
    }

    public synchronized void store(byte[] frame) { store(frame, null); }

    synchronized void store(byte[] frame, CaptureTimeline.Position position) {
        if (capacity == 0 || frame.length > MAX_PACKET_BYTES
                || frame.length + AVG_FRAME_OVERHEAD > byteBudget) return;
        while (count == capacity || getAllocatedSize() + frame.length + AVG_FRAME_OVERHEAD > byteBudget) {
            totalFrameBytes -= frames[head].length;
            frames[head] = null;
            positions[head] = null;
            head = (head + 1) % capacity;
            count--;
        }
        int tail = (head + count) % capacity;
        frames[tail] = frame;
        positions[tail] = position;
        totalFrameBytes += frame.length;
        count++;
    }

    synchronized void setPersistenceAllowed(boolean allowed) {
        if (persistenceAllowed == allowed) return;
        clear();
        persistenceAllowed = allowed;
    }

    synchronized int getPersistableFrameCount() {
        return persistenceAllowed ? count : 0;
    }

    public synchronized int getFrameCount() {
        return count;
    }

    public interface FrameConsumer {
        void consume(byte[] frame, int offset, int length) throws IOException;
    }

    public synchronized void read(int skipFrames, FrameConsumer consumer) throws IOException {
        readPersistable(skipFrames, (position, frame) -> consumer.consume(frame, 0, frame.length));
    }

    interface PersistableConsumer {
        void consume(CaptureTimeline.Position position, byte[] frame) throws IOException;
    }

    synchronized void readPersistable(int skipFrames, PersistableConsumer consumer) throws IOException {
        if (!persistenceAllowed) return;
        int toRead = count - skipFrames;
        if (toRead <= 0) return;
        int start = (head + skipFrames) % capacity;
        for (int i = 0; i < toRead; i++) {
            int idx = (start + i) % capacity;
            byte[] frame = frames[idx];
            if (positions[idx] == null || positions[idx].persistenceAllowed)
                consumer.consume(positions[idx], frame);
        }
    }

    static final class Packet {
        final long first;
        final byte[] bytes;

        Packet(long first, byte[] bytes) {
            this.first = first;
            this.bytes = bytes;
        }
    }

    /** Snapshot references only. The caller must never modify the packet bytes. */
    synchronized java.util.List<Packet> packets(CaptureTimeline.Position source, long first, long end) {
        java.util.List<Packet> result = new java.util.ArrayList<>();
        if (!persistenceAllowed || count == 0) return result;
        CaptureTimeline.Position earliest = positions[head];
        if (earliest == null || !source.sessionId.equals(earliest.sessionId) || source.spanId != earliest.spanId)
            return result;
        long skip = Math.max(0, (first - earliest.startFrame) / FRAME_SIZE);
        for (int i = (int) Math.min(count, skip); i < count; i++) {
            int index = (head + i) % capacity;
            CaptureTimeline.Position position = positions[index];
            if (position == null || !position.persistenceAllowed || position.spanId != source.spanId
                    || !position.sessionId.equals(source.sessionId) || position.startFrame + FRAME_SIZE > end) break;
            if (position.startFrame >= first) result.add(new Packet(position.startFrame, frames[index]));
        }
        return result;
    }

    static final class Seal {
        final CaptureTimeline.Position first;
        final List<OpusRingBuffer.Packet> packets;

        Seal(CaptureTimeline.Position first, List<OpusRingBuffer.Packet> packets) {
            this.first = first;
            this.packets = packets;
        }

        boolean matches(CaptureTimeline.Position pos) {
            return first.sessionId.equals(pos.sessionId) && first.spanId == pos.spanId;
        }

        long end() {
            return packets.get(packets.size() - 1).first + OpusRingBuffer.FRAME_SIZE;
        }
    }

    synchronized Seal archiveSeal() {
        if (!persistenceAllowed || count == 0) return null;
        CaptureTimeline.Position first = positions[head];
        if (first == null || !first.persistenceAllowed) return null;
        java.util.List<Packet> detached = packets(first, first.startFrame, Long.MAX_VALUE);
        return detached.isEmpty() ? null : new Seal(first, detached);
    }

    synchronized long archiveEnd(CaptureTimeline.Position source) {
        if (!persistenceAllowed || count == 0) return -1;
        CaptureTimeline.Position tail = positions[(head + count - 1) % capacity];
        if (tail == null || !tail.persistenceAllowed || tail.spanId != source.spanId
                || !tail.sessionId.equals(source.sessionId)) return -1;
        return tail.startFrame + FRAME_SIZE;
    }

    public synchronized void clear() {
        Arrays.fill(frames, null);
        Arrays.fill(positions, null);
        head = 0;
        count = 0;
        totalFrameBytes = 0;
    }
}
