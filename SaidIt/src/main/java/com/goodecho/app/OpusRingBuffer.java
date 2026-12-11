package com.goodecho.app;

import java.io.IOException;
import java.util.Arrays;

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

    public synchronized void clear() {
        Arrays.fill(frames, null);
        Arrays.fill(positions, null);
        head = 0;
        count = 0;
        totalFrameBytes = 0;
    }
}
