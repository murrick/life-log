package com.goodecho.app;

import java.util.Arrays;
import java.util.function.Consumer;

/** Causal 48→16 kHz FIR, with state carried across input reads. */
final class Signal {
    private final int rate;
    private final float[] history = new float[63], weights = new float[63], window = new float[512];
    private int head, phase, fill;
    long samples;

    Signal(int rate) {
        this.rate = rate;
        double sum = 0;
        for (int i = 0; i < weights.length; i++) {
            int k = i - 31;
            double lowpass = k == 0 ? .29 : Math.sin(Math.PI * .29 * k) / (Math.PI * k);
            weights[i] = (float)(lowpass * (.54 - .46 * Math.cos(2 * Math.PI * i / 62)));
            sum += weights[i];
        }
        for (int i = 0; i < weights.length; i++) weights[i] /= (float)sum;
    }

    void accept(short[] input, int count, Consumer<float[]> callback) {
        for (int i = 0; i < count; i++) {
            float value = input[i] / 32768f;
            if (rate == 48000) {
                history[head] = value;
                head = (head + 1) % history.length;
                if (++phase != 3) continue;
                phase = 0;
                value = 0;
                for (int j = 0; j < weights.length; j++)
                    value += weights[j] * history[(head + j) % history.length];
            }
            window[fill++] = value;
            samples++;
            if (fill == window.length) {
                callback.accept(window);
                fill = 0;
            }
        }
    }

    void finish(Consumer<float[]> callback) {
        if (fill > 0) {
            Arrays.fill(window, fill, window.length, 0);
            callback.accept(window);
            fill = 0;
        }
    }

    int buffered() { return fill; }
}
