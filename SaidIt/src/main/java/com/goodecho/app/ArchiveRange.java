package com.goodecho.app;

final class ArchiveRange {
    static final long CHUNK_FRAMES = 60 * 48000L;

    static long firstPacket(long frame, long alreadyWritten) {
        long lower = Math.max(frame, alreadyWritten);
        return (lower + OpusRingBuffer.FRAME_SIZE - 1) / OpusRingBuffer.FRAME_SIZE * OpusRingBuffer.FRAME_SIZE;
    }

    static long packetEnd(long frame) {
        return frame / OpusRingBuffer.FRAME_SIZE * OpusRingBuffer.FRAME_SIZE;
    }

    static long packetBytes(int length) { return 28L + length / 255 + length; }

    static boolean fitsQuota(long quota, long retained, long staging, long packet) {
        return retained <= quota && staging <= quota - retained && packet <= quota - retained - staging;
    }

    private ArchiveRange() {}
}
