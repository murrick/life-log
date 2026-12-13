package com.goodecho.app;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/** Validate the single-stream, one-packet pages written by the B03 retained-packet writer. */
final class StoredOgg {
    private static final int[] CRC = new int[256];

    static {
        for (int i = 0; i < CRC.length; i++) {
            int value = i << 24;
            for (int j = 0; j < 8; j++)
                value = (value << 1) ^ (value < 0 ? 0x04c11db7 : 0);
            CRC[i] = value;
        }
    }

    static String inspect(File file, long samples) throws IOException {
        if (samples <= 0 || samples % OpusRingBuffer.FRAME_SIZE != 0)
            throw new IOException("Invalid chunk duration");
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        byte[] header = new byte[27], laces = new byte[255], body = new byte[4096];
        long pages = 2 + samples / OpusRingBuffer.FRAME_SIZE;
        try (DataInputStream in = new DataInputStream(new DigestInputStream(
                new java.io.BufferedInputStream(new FileInputStream(file)), digest))) {
            for (int seq = 0; seq < pages; seq++) {
                in.readFully(header);
                boolean last = seq == pages - 1;
                int flags = seq == 0 ? 2 : last ? 4 : 0;
                long granule = seq < 2 ? 0 : (long) (seq - 1) * OpusRingBuffer.FRAME_SIZE;
                if (!starts(header, "OggS") || header[4] != 0 || header[5] != flags
                        || little(header, 6, 8) != granule || little(header, 14, 4) != 1
                        || little(header, 18, 4) != seq)
                    throw new IOException("Invalid Ogg page");
                int segments = header[26] & 255, length = 0;
                in.readFully(laces, 0, segments);
                if (segments == 0) throw new IOException("Missing Opus packet");
                for (int i = 0; i < segments; i++) {
                    int lace = laces[i] & 255;
                    if ((lace == 255) == (i == segments - 1)) throw new IOException("Invalid packet lacing");
                    length += lace;
                }
                if (length == 0 || length > body.length) throw new IOException("Invalid Opus packet size");
                in.readFully(body, 0, length);
                if (seq == 0 && (length != 19 || !starts(body, "OpusHead") || body[9] != 1
                        || little(body, 10, 2) != 0 || little(body, 12, 4) != 48000))
                    throw new IOException("Unexpected Opus format");
                if (seq == 1 && (length < 8 || !starts(body, "OpusTags")))
                    throw new IOException("Missing OpusTags");
                long expected = little(header, 22, 4);
                java.util.Arrays.fill(header, 22, 26, (byte) 0);
                int crc = update(update(update(0, header, header.length), laces, segments), body, length);
                if ((crc & 0xffffffffL) != expected) throw new IOException("Ogg CRC mismatch");
            }
            if (in.read() != -1) throw new IOException("Bytes after EOS");
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte value : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", value & 255));
        return hex.toString();
    }

    private static int update(int value, byte[] bytes, int length) {
        for (int i = 0; i < length; i++) value = (value << 8) ^ CRC[((value >>> 24) ^ bytes[i]) & 255];
        return value;
    }

    private static boolean starts(byte[] bytes, String prefix) {
        for (int i = 0; i < prefix.length(); i++) if (bytes[i] != prefix.charAt(i)) return false;
        return true;
    }

    private static long little(byte[] bytes, int offset, int width) {
        long value = 0;
        for (int i = 0; i < width; i++) value |= (bytes[offset + i] & 255L) << (8 * i);
        return value;
    }
}
