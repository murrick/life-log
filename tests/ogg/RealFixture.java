package com.goodecho.app;
import java.io.File;
import io.github.jaredmdobson.concentus.*;
public class RealFixture {
    static byte[] samples(int start, int count) {
        byte[] b = new byte[count * 2];
        for (int i = 0; i < count; i++) {
            int x = (int)(12000 * Math.sin(2 * Math.PI * 437 * (start + i) / 48000));
            b[2*i] = (byte)x; b[2*i+1] = (byte)(x >> 8);
        }
        return b;
    }
    public static void main(String[] args) throws Exception {
        File dir = new File(args[0]);
        for (int n : new int[]{0, 960, 1440, 1800, 1920}) {
            try (OpusFileWriter w = new OpusFileWriter(new File(dir, "pcm"+n+".opus"), 48000)) {
                byte[] b = samples(0, n); w.write(b, 0, b.length);
            }
        }
        OpusEncoder enc = new OpusEncoder(48000, 1, OpusApplication.OPUS_APPLICATION_AUDIO);
        try (OpusFileWriter fresh = new OpusFileWriter(new File(dir, "fresh.opus"), 48000);
             OpusFileWriter cut = new OpusFileWriter(new File(dir, "cut.opus"), 48000)) {
            for (int i = 0; i < 70; i++) {
                byte[] p = new byte[4096]; byte[] b = samples(i * 960, 960);
                int len = enc.encode(b, 0, 960, p, 0, p.length);
                if (i < 50) fresh.writeFrame(p, 0, len);
                if (i >= 20) cut.writeFrame(p, 0, len);
            }
        }
    }
}
