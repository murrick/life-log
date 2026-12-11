package com.goodecho.app;

public final class CaptureChecks {
    public static void main(String[] args) throws Exception {
        CaptureTimeline timeline = new CaptureTimeline();
        timeline.start("session", 0, 1000);
        timeline.subscribe(true);
        byte[] pcm = new byte[1920];
        CaptureTimeline.Position first = timeline.accept(pcm, pcm.length, 20_000_000, 15, 1, true);
        CaptureTimeline.Position second = timeline.accept(pcm, pcm.length, 40_000_000, 15, 1, false);
        CaptureTimeline.Block delivered = timeline.poll();
        check(delivered.downstreamLostFrames == 960 && timeline.gaps == 0, "R02 consumer loss");
        check(delivered.position.equals(second) && !second.persistenceAllowed, "immutable policy");
        check(first.spanId == second.spanId && second.startFrame == 960 && second.sessionStartUtcMs == 1000, "continuous coordinates");
        timeline.interrupt(45_000_000, "SILENCED");
        check(timeline.lastGap == null && timeline.gaps == 1, "premature recovery");
        CaptureTimeline.Position recovered = timeline.accept(pcm, pcm.length, 120_000_000, 15, 1, true);
        check(recovered.spanId == first.spanId + 1 && recovered.startFrame == 0, "new span");
        check(timeline.lastGap.startNs == 40_000_000 && timeline.lastGap.endNs == 100_000_000
                && timeline.lastGap.result.equals("RECOVERED"), "confirmed gap");
        timeline.interrupt(125_000_000, "USER_SUSPEND");
        timeline.finish(150_000_000);
        check(timeline.lastGap.result.equals("STOPPED") && timeline.poll() == null, "terminal gap");

        OpusRingBuffer ring = new OpusRingBuffer();
        ring.allocate(Long.MAX_VALUE);
        for (int i = 0; i < 6010; i++) ring.store(new byte[] {1}, first.advance(i * 960L));
        check(ring.getFrameCount() == 6000, "120 second cap");
        int[] read = {0};
        ring.readPersistable(5999, (position, data) -> {
            check(position.startFrame == 6009 * 960L, "packet coordinate");
            read[0]++;
        });
        check(read[0] == 1, "retrospective tail");
        ring.setPersistenceAllowed(false);
        ring.store(new byte[] {2}, second);
        check(ring.getFrameCount() == 1 && ring.getPersistableFrameCount() == 0, "R01 independent capture");
        ring.read(0, (data, offset, length) -> { throw new AssertionError("R01 denied data leaked"); });
        ring.setPersistenceAllowed(true);
        check(ring.getFrameCount() == 0, "R01 no retrospective access after regrant");
        ring.store(new byte[] {2}, second);
        ring.read(0, (data, offset, length) -> { throw new AssertionError("R01 packet policy ignored"); });
        ring.allocate(1000);
        ring.store(new byte[800]);
        ring.store(new byte[800]);
        check(ring.getFrameCount() == 1 && ring.getAllocatedSize() <= 1000, "byte cap");
        checkPersistenceBoundary();
        System.out.println("PASS B04: gap and recovery coordinates, separate downstream loss, packet policy, 120 s and byte caps");
    }

    private static void checkPersistenceBoundary() throws Exception {
        PersistenceBoundary policy = new PersistenceBoundary(true);
        long firstRecorder = policy.generation();
        policy.change(false);
        long forbiddenRecorder = policy.generation();
        check(!policy.canPersist(firstRecorder) && !policy.canPersist(forbiddenRecorder),
                "denial invalidates queued reads");
        policy.change(true);
        long freshRecorder = policy.generation();
        check(!policy.canPersist(forbiddenRecorder) && !policy.canPersist(firstRecorder)
                && policy.canPersist(freshRecorder), "only a fresh recorder after grant may persist");

        CaptureTimeline timeline = new CaptureTimeline();
        timeline.start("policy-boundary", 0, 1000);
        OpusRingBuffer ring = new OpusRingBuffer();
        ring.allocate(4096);
        byte[] pcm = new byte[1920];
        for (long reader : new long[] {forbiddenRecorder, freshRecorder}) {
            CaptureTimeline.Position position = timeline.accept(pcm, pcm.length, 20_000_000,
                    15, 1, policy.canPersist(reader));
            ring.store(new byte[] {(byte) reader}, position);
        }
        int[] exported = {0};
        ring.readPersistable(0, (position, packet) -> {
            check(packet[0] == freshRecorder, "queued forbidden PCM became visible in history");
            exported[0]++;
        });
        check(exported[0] == 1, "fresh history remains available");
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
