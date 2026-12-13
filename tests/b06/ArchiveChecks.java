package com.goodecho.app;

import io.github.jaredmdobson.concentus.OpusApplication;
import io.github.jaredmdobson.concentus.OpusEncoder;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;

public final class ArchiveChecks {
    public static void main(String[] args) throws Exception {
        File directory = new File(args[0]);
        long end = ArchiveRange.CHUNK_FRAMES;
        check(end == 2880000, "60-second boundary");
        check(ArchiveRange.firstPacket(1, 0) == 960 && ArchiveRange.packetEnd(1919) == 960,
                "safe packet alignment");
        check(ArchiveRange.firstPacket(960, 2880000) == 2880000, "pre-roll deduplicates already written audio");
        check(ArchiveRange.fitsQuota(4096, 2000, 1000, 1096)
                && !ArchiveRange.fitsQuota(4096, 2000, 1000, 1097)
                && !ArchiveRange.fitsQuota(4096, 5000, 0, 1), "quota includes staging");

        CaptureTimeline.Position first = new CaptureTimeline.Position("session", 1, 0, 0, 15, 1, true, 0, 0);
        OpusRingBuffer ring = new OpusRingBuffer();
        ring.allocate(Long.MAX_VALUE);
        OpusEncoder encoder = new OpusEncoder(48000, 1, OpusApplication.OPUS_APPLICATION_AUDIO);
        byte[] pcm = new byte[1920], encoded = new byte[4096];
        int size = encoder.encode(pcm, 0, 960, encoded, 0, encoded.length);
        byte[] packet = java.util.Arrays.copyOf(encoded, size);
        for (long at = 0; at < end + 960; at += 960) ring.store(packet, first.advance(at));
        List<OpusRingBuffer.Packet> preRoll = ring.packets(first, 0, 30 * 48000L);
        List<OpusRingBuffer.Packet> live = ring.packets(first, 30 * 48000L, end);
        check(preRoll.size() == 1500 && live.size() == 1500, "pre-roll/live packet counts");
        check(preRoll.get(preRoll.size() - 1).first + 960 == live.get(0).first, "no pre-roll/live overlap or hole");
        File chunk = new File(directory, "chunk.opus");
        try (OpusFileWriter writer = new OpusFileWriter(chunk, 48000)) {
            for (List<OpusRingBuffer.Packet> range : java.util.Arrays.asList(preRoll, live))
                for (OpusRingBuffer.Packet frame : range) writer.writeFrame(frame.bytes, 0, frame.bytes.length);
        }
        List<OpusRingBuffer.Packet> next = ring.packets(first, end, end + 960);
        check(next.size() == 1 && next.get(0).first == end, "no duplicate after rotation");
        File tail = new File(directory, "tail.opus");
        try (OpusFileWriter writer = new OpusFileWriter(tail, 48000)) {
            writer.writeFrame(packet, 0, size);
        }
        check(StoredOgg.inspect(chunk, end).length() == 64 && StoredOgg.inspect(tail, 960).length() == 64,
                "CRC/granule/EOS and SHA");
        byte[] data = Files.readAllBytes(tail.toPath());
        File invalid = new File(directory, "invalid.opus");
        Files.write(invalid.toPath(), java.util.Arrays.copyOf(data, data.length - 1));
        reject(invalid);
        data[data.length - 1] ^= 1;
        Files.write(invalid.toPath(), data);
        reject(invalid);

        CaptureTimeline.Position otherSpan = new CaptureTimeline.Position("session", 2, 0, 0, 15, 1, true, 0, 0);
        check(ring.packets(otherSpan, 0, end).isEmpty(), "capture epoch isolation");
        ring.setPersistenceAllowed(false);
        ring.store(packet, new CaptureTimeline.Position("session", 2, 0, 0, 15, 1, false, 0, 0));
        check(ring.packets(otherSpan, 0, end).isEmpty(), "R01 no forbidden pre-roll");
        ring.setPersistenceAllowed(true);
        check(ring.packets(otherSpan, 0, end).isEmpty(), "R01 no recovery of denied history");
        checkDelayedFinalization(packet);
        System.out.println("PASS: packet stitch, independent 60 s chunks, quota, authorization, valid and damaged Ogg");
    }

    private static CaptureTimeline.Position position(long span, boolean allowed) {
        return new CaptureTimeline.Position("session", span, 0, 0, 15, 1, allowed, 0, 0);
    }

    private static void checkDelayedFinalization(byte[] bytes) {
        OpusRingBuffer ring = new OpusRingBuffer();
        ring.allocate(Long.MAX_VALUE);
        ArchiveHandoff handoff = new ArchiveHandoff();
        CaptureTimeline.Position old = position(1, true);
        ring.store(bytes, old);
        ring.store(bytes, old.advance(960));
        ring.store(bytes, old.advance(1920));
        java.util.Queue<Runnable> delayed = new java.util.ArrayDeque<>();
        // Analysis and stop are already ordered on the disk executor, but neither has run.
        delayed.add(() -> {
            List<OpusRingBuffer.Packet> requested = handoff.read(ring, old, 960, 1920);
            check(requested.size() == 1 && requested.get(0).first == 960 && requested.get(0).bytes == bytes,
                    "delayed requested audio survives clearing without copying bytes");
        });
        OpusRingBuffer.Seal sealed = handoff.seal(ring);
        check(sealed != null, "authorized buffer sealed");
        check(handoff.read(ring, position(1, false), 0, 960).isEmpty()
                && handoff.end(ring, position(1, false)) == -1, "denial dominates a matching handoff");
        delayed.add(() -> {
            check(handoff.end(ring, old) == 2880, "delayed fallback end still belongs to old span");
            check(handoff.read(ring, old, 1920, 3840).size() == 1, "unavailable tail is not fabricated");
            handoff.release(sealed);
        });

        ring.clear();
        ring.setPersistenceAllowed(false);
        CaptureTimeline.Position denied = position(2, false);
        ring.store(bytes, denied);
        check(handoff.seal(ring) == null && handoff.end(ring, denied) == -1, "no fallback in denied epoch");
        ring.setPersistenceAllowed(true);
        CaptureTimeline.Position fresh = position(3, true);
        ring.store(bytes, fresh);
        OpusRingBuffer.Seal freshSeal = handoff.seal(ring);
        check(freshSeal != null, "second outstanding handoff");
        ring.clear();
        ring.store(bytes, position(4, true));
        check(handoff.seal(ring) == null, "handoff memory bound");
        while (!delayed.isEmpty()) delayed.remove().run();
        check(handoff.read(ring, old, 0, 2880).isEmpty(), "released span cannot mix with live span");
        handoff.release(freshSeal);
        check(handoff.read(ring, fresh, 0, 960).isEmpty(), "fresh seal released");
        System.out.println("PASS R01/R02: deny fallback, bounded handoff and delayed archive after ring clear");
    }

    private static void reject(File invalid) throws Exception {
        try {
            StoredOgg.inspect(invalid, 960);
            throw new AssertionError("Corrupt chunk accepted");
        } catch (IOException expected) { }
    }

    private static void check(boolean passed, String reason) {
        if (!passed) throw new AssertionError(reason);
    }
}
