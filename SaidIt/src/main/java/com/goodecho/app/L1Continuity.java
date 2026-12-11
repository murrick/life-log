package com.goodecho.app;

final class L1Continuity {
    enum Break { NONE, CAPTURE_GAP, DOWNSTREAM_LOSS }

    private long span, next;
    private boolean started;
    long lostFrames;

    Break advance(CaptureTimeline.Block block) {
        long start = block.position.startFrame;
        boolean gap = started && span != block.position.spanId;
        long missing = gap || !started ? start : Math.max(0, start - next);
        // The mailbox may report erased frames from more than one span.
        long lost = Math.max(missing, block.downstreamLostFrames);
        lostFrames += lost;
        Break reason = gap ? Break.CAPTURE_GAP
                : lost > 0 || (started && start != next) ? Break.DOWNSTREAM_LOSS : Break.NONE;
        started = true;
        span = block.position.spanId;
        next = start + block.pcm.length / 2;
        return reason;
    }
}
