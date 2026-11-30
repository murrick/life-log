package io.github.jaredmdobson.concentus;
public class OpusEncoder {
    public OpusEncoder(int rate, int channels, OpusApplication app) throws OpusException {}
    public int getLookahead() { return 312; }
    public int encode(byte[] pcm, int offset, int size, byte[] packet, int start, int length) throws OpusException { packet[start] = (byte) 0xf8; packet[start + 1] = (byte) 0xff; packet[start + 2] = (byte) 0xfe; return 3; }
}
