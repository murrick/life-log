package com.goodecho.app;

/** One running source epoch. Lifecycle and reads belong to the capture worker. */
interface AudioSourceProvider extends AutoCloseable {
    enum Status { READY, UNAVAILABLE, SILENCED, ROUTE_CHANGED }
    final class Observation {
        final Status status;
        final int deviceType, deviceId;
        final String configuration;

        Observation(Status status, int deviceType, int deviceId, String configuration) {
            this.status = status;
            this.deviceType = deviceType;
            this.deviceId = deviceId;
            this.configuration = configuration;
        }

        boolean matches(Observation other) {
            return status == other.status && deviceType == other.deviceType
                    && deviceId == other.deviceId && configuration.equals(other.configuration);
        }
    }

    final class Format {
        final int sampleRate, channels, bitsPerSample;

        Format(int sampleRate, int channels, int bitsPerSample) {
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.bitsPerSample = bitsPerSample;
        }
    }

    Format format();
    Observation observe();
    int read(byte[] pcm);
    long overrunFrames();
    @Override void close();
}
