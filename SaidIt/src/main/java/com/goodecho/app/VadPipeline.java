package com.goodecho.app;

import android.content.res.AssetManager;
import com.k2fsa.sherpa.onnx.SpeechSegment;
import com.k2fsa.sherpa.onnx.SileroVadModelConfig;
import com.k2fsa.sherpa.onnx.Vad;
import com.k2fsa.sherpa.onnx.VadModelConfig;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

final class VadPipeline implements AutoCloseable {
    interface IntervalListener { void interval(long left, long right, long received); }

    private final Vad vad;
    private final BoundaryDetector detector;
    private final IntervalListener listener;
    private final ArrayDeque<BoundaryDetector.Edge> pending = new ArrayDeque<>();
    private long processed, watermark, anchor = -1;
    boolean speech;
    long worstLag, inferNs, maxInferNs, frames;
    int peakPending;

    VadPipeline(AssetManager assets, boolean detectEvents, IntervalListener listener,
                Consumer<BoundaryDetector.Event> event) {
        VadModelConfig config = new VadModelConfig();
        config.setSampleRate(16000);
        config.setNumThreads(1);
        config.setProvider("cpu");
        config.setDebug(false);
        SileroVadModelConfig silero = config.getSileroVadModelConfig();
        silero.setModel("silero_vad.onnx");
        silero.setThreshold(.5f);
        silero.setMinSpeechDuration(.25f);
        silero.setMinSilenceDuration(.25f);
        silero.setWindowSize(512);
        silero.setMaxSpeechDuration(15f);
        vad = new Vad(assets,config);
        this.listener = listener;
        detector = detectEvents ? new BoundaryDetector(event) : null;
    }

    void frame(float[] data) {
        long before = System.nanoTime();
        vad.acceptWaveform(data);
        long ns = System.nanoTime() - before;
        inferNs += ns;
        maxInferNs = Math.max(maxInferNs, ns);
        frames++;
        processed += data.length;
        drain(processed);
        boolean now = vad.isSpeechDetected();
        // JNI exposes the speech flag, but not the exact start of the active segment.
        if (now && !speech) anchor = Math.max(0, processed - 16000);
        if (!now) anchor = -1;
        speech = now;
        if (anchor >= 0 && processed - anchor > 60 * 16000L)
            throw new IllegalStateException("Открытый VAD-интервал превысил окно квалификации 60 с");
    }

    private void drain(long limit) {
        while (!vad.empty()) {
            SpeechSegment segment = vad.front();
            long a = segment.getStart(), b = Math.min(limit, a + segment.getSamples().length);
            vad.pop();
            if (b <= a) continue;
            if (a <= watermark && !(a == 0 && watermark == 0))
                throw new IllegalStateException("Поздний край VAD за watermark");
            listener.interval(a,b,limit);
            if (detector == null) continue;
            BoundaryDetector.Edge last = pending.peekLast();
            if (last != null && !last.speech() && last.at() == a) pending.removeLast();
            else pending.add(new BoundaryDetector.Edge(a, true));
            pending.add(new BoundaryDetector.Edge(b, false));
            peakPending = Math.max(peakPending,pending.size());
            if (pending.size() > 4096) throw new IllegalStateException("Превышен лимит очереди VAD");
        }
    }

    long watermark() { return watermark; }

    boolean isAtUnheldWatermark() { return watermark > 0 && anchor < 0; }

    void publish(long arrival) {
        long target = Math.max(0, processed - 16000);
        if (anchor >= 0) target = Math.min(target,Math.max(0,anchor-1));
        deliver(target,arrival);
    }

    private void deliver(long target,long arrival) {
        if (target < watermark) throw new IllegalStateException("Watermark VAD регрессировал");
        watermark = target;
        worstLag = Math.max(worstLag,arrival-target);
        if (detector == null) return;
        List<BoundaryDetector.Edge> ready = new ArrayList<>();
        while (!pending.isEmpty() && pending.peekFirst().at()<=target) ready.add(pending.removeFirst());
        detector.feed(target,arrival,ready);
    }

    void finish(float[] last, long length) {
        if (last != null) {
            vad.acceptWaveform(last);
            frames++;
        }
        vad.flush();
        drain(length);
        speech = false;
        deliver(length,length);
    }

    public void close() { vad.release(); }
}
