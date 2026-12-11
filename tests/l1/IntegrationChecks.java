package com.goodecho.app;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class IntegrationChecks {
    private static CaptureTimeline.Block block(long span, long start, int count, long lost) {
        return new CaptureTimeline.Block(new CaptureTimeline.Position("test", span, start, 0,
                15, 1, true, 0, 0), new byte[count * 2], lost);
    }

    public static void main(String[] args) {
        checkGate();
        checkContinuity();
        checkHorizon();
        System.out.println("PASS B05: independent Gate, permission precedence, span/loss continuity, incomplete horizon");
    }

    private static void checkGate() {
        PersistenceGate gate = new PersistenceGate(30, 60);
        gate.observe(512, 0, false, true);
        gate.observe(640000, 624000, false, true);
        require(gate.state() == PersistenceGate.State.BUFFERING && gate.permittedFrom() == -1, "idle");

        long first = 640512;
        gate.observe(first, first - 16000, true, true);
        require(gate.state() == PersistenceGate.State.PERSISTING && gate.permittedFrom() == 160000, "pre-roll");
        gate.observe(first + 960000, first, false, true);
        require(gate.state() == PersistenceGate.State.HOLD, "unconfirmed time cannot expire hold");
        gate.observe(first + 960512, first + 700000, true, true);
        require(gate.state() == PersistenceGate.State.PERSISTING && gate.permittedFrom() == 160000, "resume");
        gate.observe(first + 961024, first + 700000, false, false);
        require(gate.state() == PersistenceGate.State.HOLD && gate.permittedFrom() == -1, "owner denied");
        long allowed = first + 961536;
        gate.observe(allowed, first + 700000, true, true);
        require(gate.permittedFrom() == allowed - 512, "no pre-roll over denied interval");
        gate.observe(allowed + 980000, allowed + 960000, false, true);
        require(gate.state() == PersistenceGate.State.BUFFERING, "confirmed hold expiry");
    }

    private static void checkContinuity() {
        L1Continuity continuity = new L1Continuity();
        require(continuity.advance(block(1, 0, 48, 0)) == L1Continuity.Break.NONE, "initial span");
        require(continuity.advance(block(1, 48, 48, 0)) == L1Continuity.Break.NONE, "contiguous");
        require(continuity.advance(block(1, 144, 48, 48)) == L1Continuity.Break.DOWNSTREAM_LOSS
                && continuity.lostFrames == 48, "account loss exactly once");
        require(continuity.advance(block(2, 0, 48, 0)) == L1Continuity.Break.CAPTURE_GAP
                && continuity.lostFrames == 48, "source gap is not downstream loss");
        require(continuity.advance(block(3, 48, 48, 96)) == L1Continuity.Break.CAPTURE_GAP
                && continuity.lostFrames == 144, "source gap and mailbox loss remain distinct");

        CaptureTimeline mailbox = new CaptureTimeline();
        mailbox.start("test", 0, 0);
        mailbox.subscribe(true);
        mailbox.accept(new byte[96], 96, 1000000, 15, 1, true);
        mailbox.interrupt(2000000, "test gap");
        mailbox.accept(new byte[96], 96, 3000000, 15, 1, true);
        require(mailbox.poll("test", 1) == null, "stale consumer cannot steal new span");
        CaptureTimeline.Block latest = mailbox.poll("test", 2);
        require(latest != null && latest.downstreamLostFrames == 48 && mailbox.gaps == 1, "mailbox loss");
    }

    private static void checkHorizon() {
        long s = 16000;
        List<BoundaryDetector.Event> events = new ArrayList<>();
        BoundaryDetector detector = new BoundaryDetector(events::add);
        detector.feed(110 * s, 110 * s, Arrays.asList(
                new BoundaryDetector.Edge(0, true), new BoundaryDetector.Edge(50 * s, false)));
        require(events.size() == 1 && events.get(0).state().equals("PROVISIONAL_END"), "candidate");
        detector.feed(179 * s, 179 * s, Arrays.asList(new BoundaryDetector.Edge(120 * s, true)));
        require(events.size() == 1, "one second short of confirmed horizon");
        BoundaryDetector nextSpan = new BoundaryDetector(events::add);
        nextSpan.feed(80 * s, 80 * s, new ArrayList<>());
        require(events.size() == 1, "never close prior span through a gap");
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
