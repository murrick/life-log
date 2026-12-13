package com.goodecho.app;

import java.util.ArrayList;
import java.util.List;

/** Retains references to authorized packets across ring reset. Never performs disk I/O. */
final class ArchiveHandoff {
    private static final int CAPACITY = 2;

    private final List<OpusRingBuffer.Seal> pending = new ArrayList<>(CAPACITY);

    synchronized OpusRingBuffer.Seal seal(OpusRingBuffer ring) {
        if (pending.size() >= CAPACITY) return null;
        OpusRingBuffer.Seal detached = ring.archiveSeal();
        if (detached != null) pending.add(detached);
        return detached;
    }

    synchronized void release(OpusRingBuffer.Seal seal) {
        pending.remove(seal);
    }

    synchronized List<OpusRingBuffer.Packet> read(OpusRingBuffer ring, CaptureTimeline.Position pos,
                                                 long first, long end) {
        if (!pos.persistenceAllowed) return java.util.Collections.emptyList();
        for (OpusRingBuffer.Seal seal : pending) {
            if (!seal.matches(pos)) continue;
            List<OpusRingBuffer.Packet> result = new ArrayList<>();
            for (OpusRingBuffer.Packet packet : seal.packets) {
                if (packet.first + OpusRingBuffer.FRAME_SIZE > end) break;
                if (packet.first >= first) result.add(packet);
            }
            return result;
        }
        return ring.packets(pos, first, end);
    }

    synchronized long end(OpusRingBuffer ring, CaptureTimeline.Position pos) {
        if (!pos.persistenceAllowed) return -1;
        for (OpusRingBuffer.Seal seal : pending) if (seal.matches(pos)) return seal.end();
        return ring.archiveEnd(pos);
    }
}
