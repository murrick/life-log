package com.goodecho.app;

import android.annotation.SuppressLint;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.AudioTimestamp;
import android.media.MediaRecorder;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

final class InternalMicProvider implements AudioSourceProvider {
    static final Format FORMAT = new Format(48000, 1, 16);
    private final AudioRecord record;
    private final AtomicBoolean silenceReported = new AtomicBoolean();
    private final AudioTimestamp timestamp = new AudioTimestamp();
    private long framesRead;
    private long lagBaseline = Long.MIN_VALUE;
    private final AudioManager.AudioRecordingCallback callback = new AudioManager.AudioRecordingCallback() {
        @Override public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
            for (AudioRecordingConfiguration config : configs) {
                if (config.getClientAudioSessionId() == record.getAudioSessionId() && config.isClientSilenced()) {
                    silenceReported.set(true);
                }
            }
        }
    };

    @SuppressLint("MissingPermission")
    InternalMicProvider(int bufferBytes) {
        record = new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC)
                .setPrivacySensitive(false)
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(FORMAT.sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(bufferBytes).build();
        try {
            if (record.getState() != AudioRecord.STATE_INITIALIZED)
                throw new IllegalStateException("AudioRecord not initialized");
            record.registerAudioRecordingCallback(Runnable::run, callback);
            record.startRecording();
            if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                throw new IllegalStateException("AudioRecord did not enter recording state");
        } catch (RuntimeException error) {
            close();
            throw error;
        }
    }

    @Override public Format format() { return FORMAT; }

    @Override public Observation observe() {
        AudioRecordingConfiguration config = record.getActiveRecordingConfiguration();
        AudioDeviceInfo route = record.getRoutedDevice();
        int type = route == null ? 0 : route.getType();
        int id = route == null ? 0 : route.getId();
        if (silenceReported.getAndSet(false) || (config != null && config.isClientSilenced()))
            return new Observation(Status.SILENCED, type, id, "");
        if (config == null || route == null)
            return new Observation(Status.UNAVAILABLE, type, id, "");
        if (type != AudioDeviceInfo.TYPE_BUILTIN_MIC
                || config.getClientAudioSource() != MediaRecorder.AudioSource.MIC
                || config.getClientFormat().getSampleRate() != FORMAT.sampleRate
                || config.getClientFormat().getChannelCount() != FORMAT.channels
                || config.getClientFormat().getEncoding() != AudioFormat.ENCODING_PCM_16BIT)
            return new Observation(Status.ROUTE_CHANGED, type, id, "");
        return new Observation(Status.READY, type, id, config.getFormat().toString());
    }

    @Override public int read(byte[] pcm) {
        int count = record.read(pcm, 0, pcm.length, AudioRecord.READ_NON_BLOCKING);
        if (count > 0) framesRead += count / 2;
        return count;
    }

    @Override public long overrunFrames() {
        if (record.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) != AudioRecord.SUCCESS)
            return 0;
        long lag = timestamp.framePosition - framesRead;
        lagBaseline = Math.min(lagBaseline == Long.MIN_VALUE ? lag : lagBaseline, lag);
        return Math.max(0, lag - lagBaseline - record.getBufferSizeInFrames());
    }

    @Override public void close() {
        try {
            record.unregisterAudioRecordingCallback(callback);
            if (record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) record.stop();
        } finally {
            record.release();
        }
    }
}
