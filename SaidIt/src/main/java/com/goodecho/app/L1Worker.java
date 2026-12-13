package com.goodecho.app;

import android.content.res.AssetManager;
import android.util.Log;
import java.util.ArrayDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;

/** Session-scoped L1 work. The native model and detector live exclusively on this worker. */
final class L1Worker {
    enum State { OFF, UNKNOWN, SPEECH, NON_SPEECH, CAPTURE_GAP, DOWNSTREAM_LOSS, ERROR }
    static final String PRE_ROLL_KEY = "l1_pre_roll_seconds", HOLD_KEY = "l1_hold_seconds";

    static final class Snapshot {
        final State state;
        final PersistenceGate.State gate;
        final long candidates, closed, losses, errors, permittedFrom;
        final String[] transitions;

        Snapshot(State state, PersistenceGate.State gate, long candidates, long closed,
                 long losses, long errors, long permittedFrom, String[] transitions) {
            this.state = state;
            this.gate = gate;
            this.candidates = candidates;
            this.closed = closed;
            this.losses = losses;
            this.errors = errors;
            this.permittedFrom = permittedFrom;
            this.transitions = transitions;
        }
    }

    private static final class Input {
        final String id;
        final long span;
        final boolean gap;
        final int preRoll, hold;

        Input(String id, long span, boolean gap, int preRoll, int hold) {
            this.id = id;
            this.span = span;
            this.gap = gap;
            this.preRoll = preRoll;
            this.hold = hold;
        }
    }

    private final AssetManager assets;
    private final LocalArchive archive;
    private final BiFunction<String, Long, CaptureTimeline.Block> poll;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(
            job -> new Thread(job, "LifeLog-L1"));
    private final AtomicBoolean queued = new AtomicBoolean(), dirty = new AtomicBoolean();
    private final short[] pcm = new short[4096];
    private final ArrayDeque<String> transitions = new ArrayDeque<>();
    private volatile Input input;
    private volatile boolean closedWorker;
    private volatile Snapshot snapshot = new Snapshot(State.OFF, PersistenceGate.State.BUFFERING,
            0, 0, 0, 0, -1, new String[0]);

    private String session;
    private long candidates, closed, errors, failedSpan = -1;
    private CaptureTimeline.Position segmentStart;
    private L1Continuity continuity = new L1Continuity();
    private Signal signal;
    private VadPipeline vad;
    private PersistenceGate gate;
    private long lastSpeechEnd;
    private boolean mayPersist;

    L1Worker(AssetManager assets, BiFunction<String, Long, CaptureTimeline.Block> poll, LocalArchive archive) {
        this.assets = assets;
        this.poll = poll;
        this.archive = archive;
    }

    synchronized void start(String id, int preRoll, int hold) {
        input = new Input(id, 0, false, preRoll, hold);
        schedule();
    }

    synchronized void captureGap(String id) {
        Input current = input;
        if (current == null || !current.id.equals(id)) return;
        input = new Input(id, current.span, true, current.preRoll, current.hold);
        schedule();
    }

    synchronized void pcmReady(CaptureTimeline.Position pos) {
        Input current = input;
        if (current == null || !current.id.equals(pos.sessionId)) return;
        if (current.gap || current.span != pos.spanId)
            input = new Input(pos.sessionId, pos.spanId, false, current.preRoll, current.hold);
        schedule();
    }

    synchronized void stop(String id) {
        if (input != null && input.id.equals(id)) {
            input = null;
            schedule();
        }
    }

    synchronized void close() {
        if (closedWorker) return;
        input = null;
        closedWorker = true;
        executor.execute(this::resetSegment);
        executor.shutdown();
    }

    Snapshot snapshot() { return snapshot; }

    private void schedule() {
        if (closedWorker) return;
        dirty.set(true);
        if (!queued.compareAndSet(false, true)) return;
        try {
            executor.execute(this::drain);
        } catch (RejectedExecutionException stopped) {
            queued.set(false);
        }
    }

    private void drain() {
        try {
            do {
                dirty.set(false);
                step(input);
            } while (dirty.get() && !closedWorker);
        } finally {
            queued.set(false);
            if (dirty.get() && !closedWorker) schedule();
        }
    }

    private void step(Input current) {
        if (current == null) {
            resetSegment();
            publish(State.OFF);
            return;
        }
        if (!current.id.equals(session)) {
            resetSegment();
            session = current.id;
            continuity = new L1Continuity();
            candidates = closed = errors = 0;
            failedSpan = -1;
            transitions.clear();
        }
        if (current.gap) {
            resetSegment();
            publish(State.CAPTURE_GAP);
            return;
        }
        CaptureTimeline.Block block = poll.apply(current.id, current.span);
        if (!matches(current, block)) {
            if (current.span == 0) publish(State.UNKNOWN);
            return;
        }
        CaptureTimeline.Position pos = block.position;
        L1Continuity.Break boundary = continuity.advance(block);
        try {
            if (failedSpan == pos.spanId) {
                if (input == current) publish(State.ERROR);
                return;
            }
            if (boundary != L1Continuity.Break.NONE) resetSegment();
            if (vad == null) {
                openSegment(current, pos);
                // Model loading can outlast the mailbox. Consume the latest block with a fresh engine.
                if (dirty.get()) {
                    Input newer = input;
                    if (newer != current) {
                        resetSegment();
                        return;
                    }
                    CaptureTimeline.Block latest = poll.apply(current.id, current.span);
                    if (matches(current, latest)) {
                        if (continuity.advance(latest) == L1Continuity.Break.NONE) {
                            archive.analysisBreak(pos, boundary == L1Continuity.Break.DOWNSTREAM_LOSS);
                            mayPersist = pos.persistenceAllowed;
                            consume(block.pcm);
                            boundary = L1Continuity.Break.NONE;
                        } else {
                            continuity.lostFrames += block.pcm.length / 2;
                            if (boundary != L1Continuity.Break.CAPTURE_GAP)
                                boundary = L1Continuity.Break.DOWNSTREAM_LOSS;
                            segmentStart = latest.position;
                        }
                        block = latest;
                        pos = latest.position;
                    }
                }
            }
            if (input != current) return;
            archive.analysisBreak(pos, boundary == L1Continuity.Break.DOWNSTREAM_LOSS);
            mayPersist = pos.persistenceAllowed;
            consume(block.pcm);
            if (input != current) return;
            if (boundary == L1Continuity.Break.CAPTURE_GAP) publish(State.CAPTURE_GAP);
            else if (boundary == L1Continuity.Break.DOWNSTREAM_LOSS) publish(State.DOWNSTREAM_LOSS);
            else if (vad.speech) publish(State.SPEECH);
            else if (vad.isAtUnheldWatermark() && vad.watermark() >= lastSpeechEnd)
                publish(State.NON_SPEECH);
            else publish(State.UNKNOWN);
        } catch (RuntimeException | LinkageError failure) {
            Log.w("LifeLog-L1", "Analysis stopped for this capture span", failure);
            failedSpan = pos.spanId;
            errors++;
            archive.analysisFailed(pos);
            resetSegment();
            if (input == current) publish(State.ERROR);
        }
    }

    private static boolean matches(Input current, CaptureTimeline.Block block) {
        return block != null && current.id.equals(block.position.sessionId)
                && current.span == block.position.spanId;
    }

    private void openSegment(Input current, CaptureTimeline.Position pos) {
        segmentStart = pos;
        signal = new Signal(48000);
        gate = new PersistenceGate(current.preRoll, current.hold);
        lastSpeechEnd = 0;
        vad = new VadPipeline(assets, true, (left, right, received) -> lastSpeechEnd = right, this::event);
    }

    private void consume(byte[] bytes) {
        int count = bytes.length / 2;
        for (int i = 0; i < count; i++)
            pcm[i] = (short) ((bytes[2 * i] & 255) | (bytes[2 * i + 1] << 8));
        signal.accept(pcm, count, window -> {
            vad.frame(window);
            // Advance at the model window cadence, independent of capture block size.
            vad.publish(signal.samples);
            gate.observe(signal.samples, vad.watermark(), vad.speech, mayPersist);
            if (mayPersist) {
                long first = segmentStart.startFrame;
                long requested = gate.permittedFrom();
                boolean speech = vad.speech;
                boolean quiet = vad.isAtUnheldWatermark() && vad.watermark() - 512 >= lastSpeechEnd;
                archive.observed(segmentStart, first + signal.samples * 3,
                        requested < 0 ? -1 : first + requested * 3,
                        first + (speech ? signal.samples : vad.watermark()) * 3,
                        speech ? "SPEECH" : quiet ? "NON_SPEECH" : "UNKNOWN");
            }
        });
    }

    private void event(BoundaryDetector.Event event) {
        if (mayPersist) archive.boundary(segmentStart, event);
        if (event.state().equals("PROVISIONAL_END")) candidates++;
        if (event.state().equals("CLOSED")) closed++;
        long ms = (segmentStart.spanStartNs - segmentStart.sessionStartNs) / 1000000
                + segmentStart.startFrame / 48 + event.at() / 16;
        if (transitions.size() == 3) transitions.removeFirst();
        transitions.addLast(event.state() + " · +" + ms / 1000 + " s");
    }

    private void publish(State state) {
        snapshot = new Snapshot(state, gate == null ? PersistenceGate.State.BUFFERING : gate.state(),
                candidates, closed, continuity.lostFrames, errors,
                gate == null ? -1 : gate.permittedFrom(), transitions.toArray(new String[0]));
    }

    private void resetSegment() {
        // At an unknown boundary, abandon the pending horizon. No artificial silence is fed.
        if (vad != null) {
            try { vad.close(); }
            catch (RuntimeException | LinkageError error) { Log.w("LifeLog-L1", "VAD release", error); }
        }
        vad = null;
        signal = null;
        gate = null;
        segmentStart = null;
    }
}
