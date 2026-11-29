package com.goodecho.app;
import java.io.File;
public class Fixture {
    public static void main(String[] args) throws Exception {
        try (OpusFileWriter writer = new OpusFileWriter(new File(args[0]), 48000)) {
            if (args.length > 1 && args[1].equals("lacing")) {
                writer.writeFrame(new byte[255], 0, 255);
            } else if (args.length > 1 && args[1].equals("partial")) {
                writer.write(new byte[(960 + 480) * 2], 0, (960 + 480) * 2);
            } else {
                byte[] silence = {(byte) 0xf8, (byte) 0xff, (byte) 0xfe};
                for (int i = 0; i < 50; i++) writer.writeFrame(silence, 0, silence.length);
            }
        }
    }
}
