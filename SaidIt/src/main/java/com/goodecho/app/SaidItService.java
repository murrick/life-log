package com.goodecho.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import androidx.core.app.NotificationCompat;
import android.text.format.DateUtils;
import android.util.Log;
import android.widget.RemoteViews;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;

import io.github.jaredmdobson.concentus.OpusApplication;
import io.github.jaredmdobson.concentus.OpusEncoder;
import io.github.jaredmdobson.concentus.OpusException;
import static com.goodecho.app.SaidIt.*;

public class SaidItService extends Service {
    static final String TAG = SaidItService.class.getSimpleName();
    private static final int FOREGROUND_NOTIFICATION_ID = 458;
    private static final String YOUR_NOTIFICATION_CHANNEL_ID = "SaidItServiceChannel";
    public static final long RESERVED_MEMORY = 50 * 1024 * 1024; // 50 MB for app overhead

    volatile int SAMPLE_RATE;
    volatile int FILL_RATE;


    File opusFile;
    private AudioSourceProvider source;
    private AudioSourceProvider.Observation route;
    private final CaptureTimeline timeline = new CaptureTimeline();
    private L1Worker l1;
    private LocalArchive archive;
    private long archiveSpan;
    private final byte[] input = new byte[8192];
    private final byte[] packet = new byte[OpusRingBuffer.MAX_PACKET_BYTES];
    private static final long RETRY_MS = 1000;
    private static final int READ_MS = 40;
    private static final String PERSISTENCE_ALLOWED_KEY = "capture_persistence_allowed";
    private static final String START = "lifelog.START", STOP = "lifelog.STOP",
            SUSPEND = "lifelog.SUSPEND", RESUME = "lifelog.RESUME", STORAGE = "lifelog.STORAGE";
    private volatile String sessionId;
    private volatile boolean suspended;
    private PersistenceBoundary persistence;
    private long sourceGeneration;
    private static volatile SaidItService liveService;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable permissionCheck = new Runnable() {
        @Override public void run() {
            if (sessionId == null) return;
            if (!microphoneAllowed()) {
                endSession(true);
                return;
            }
            mainHandler.postDelayed(this, 1000);
        }
    };
    private long openedAt, lastRead, attempts, lastStatusAt, outputErrors;

    CaptureTimeline.Block pollPcm() { return timeline.poll(); }
    void subscribePcm(boolean enabled) { timeline.subscribe(enabled); }

    private boolean microphoneAllowed() {
        return checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }
    OpusFileWriter opusFileWriter; // used only in the audio thread
    final OpusRingBuffer opusRingBuffer = new OpusRingBuffer(); // used only in the audio thread
    OpusEncoder opusEncoder; // used only in the audio thread
    final byte[] pcmBuf = new byte[OpusRingBuffer.FRAME_SIZE * 2];
    int pcmBufBytes;
    private CaptureTimeline.Position packetPosition;

    HandlerThread audioThread;
    Handler audioHandler; // used to post messages to audio thread

    @Override
    public void onCreate() {

        liveService = this;
        archive = LocalArchive.get(this);
        l1 = new L1Worker(getAssets(), timeline::poll, archive);
        persistence = new PersistenceBoundary(getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE)
                .getBoolean(PERSISTENCE_ALLOWED_KEY, true));
        removeCaptureNotification(this);
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(YOUR_NOTIFICATION_CHANNEL_ID,
                        getString(R.string.recording_channel, getString(R.string.app_name)),
                        NotificationManager.IMPORTANCE_DEFAULT));
        SAMPLE_RATE = 48000;
        FILL_RATE = 2 * SAMPLE_RATE;

        audioThread = new HandlerThread("audioThread", Thread.MAX_PRIORITY);
        audioThread.start();
        audioHandler = new Handler(audioThread.getLooper());

    }

    @Override
    public void onDestroy() {
        endSession(false);
        l1.close();
        if (liveService == this) liveService = null;
        audioThread.quitSafely();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return new BackgroundRecorderBinder();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        return true;
    }

    public void enableListening() {
        getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE)
                .edit().putBoolean(AUDIO_MEMORY_ENABLED_KEY, true).commit();

        innerStartListening();
    }

    public void disableListening() {
        getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE)
                .edit().putBoolean(AUDIO_MEMORY_ENABLED_KEY, false).commit();

        innerStopListening();
    }

    volatile int state;

    static final int STATE_READY = 0;
    static final int STATE_LISTENING = 1;
    static final int STATE_RECORDING = 2;

    private synchronized void innerStartListening() {
        if (state != STATE_READY || !microphoneAllowed()) return;
        String id = java.util.UUID.randomUUID().toString();
        sessionId = id;
        state = STATE_LISTENING;
        suspended = false;
        try {
            startForegroundService(new Intent(this, getClass()).setAction(START).putExtra("session", id));
        } catch (RuntimeException error) {
            sessionId = null;
            state = STATE_READY;
            Log.w(TAG, "Foreground start rejected", error);
        }
    }

    private void innerStopListening() { endSession(true); }

    private synchronized void endSession(boolean stop) {
        if (sessionId == null) return;
        String ending = sessionId;
        l1.stop(ending);
        sessionId = null;
        state = STATE_READY;
        pendingRecording = null;
        audioHandler.post(() -> {
            captureStarted = false;
            audioHandler.removeCallbacks(audioReader);
            closeSource();
            archive.stop(ending, SystemClock.elapsedRealtimeNanos(), timeline.spanFrames(), opusRingBuffer);
            subscribePcm(false);
            timeline.finish(SystemClock.elapsedRealtimeNanos());
            opusRingBuffer.clear();
            finishWriter(null);
        });
        mainHandler.removeCallbacks(permissionCheck);
        stopForeground(STOP_FOREGROUND_REMOVE);
        removeCaptureNotification(this);
        if (stop) stopSelf();
    }

    private static void removeCaptureNotification(android.content.Context context) {
        context.getSystemService(NotificationManager.class).cancel(FOREGROUND_NOTIFICATION_ID);
    }

    /** Called when the UI returns, including after Android has killed the capture process. */
    static void reconcileCaptureNotification(android.content.Context context) {
        SaidItService service = liveService;
        if (service != null && service.sessionId != null) {
            if (!service.microphoneAllowed()) service.endSession(true);
        } else {
            removeCaptureNotification(context);
        }
    }

    private void closeSource() {
        if (source != null) {
            try { source.close(); }
            catch (RuntimeException error) { Log.w(TAG, "Microphone release", error); }
            source = null;
        }
        route = null;
        opusEncoder = null;
        pcmBufBytes = 0;
    }

    private void interruptSource(String reason) {
        timeline.interrupt(SystemClock.elapsedRealtimeNanos(), reason);
        l1.captureGap(sessionId);
        String id = sessionId;
        if (id != null) archive.gap(id, timeline.gapStartNs(), timeline.spanFrames(), reason, opusRingBuffer);
        closeSource();
        opusRingBuffer.clear();
        if (opusFileWriter != null)
            finishWriter(new SaidItFragment.NotifyFileReceiver(this));
        refreshCaptureStatus(true);
    }

    private void finishWriter(RecordingReceiver receiver) {
        if (opusFileWriter == null) return;
        try {
            opusFileWriter.close();
            if (receiver != null)
                reportFile(receiver, opusFile, opusFileWriter.getTotalPcmSamples() / (float) SAMPLE_RATE);
        } catch (IOException error) {
            Log.e(TAG, "Recording close", error);
        } finally {
            opusFileWriter = null;
            if (state == STATE_RECORDING) state = STATE_LISTENING;
        }
    }

    public void dumpRecording(final float memorySeconds, final RecordingReceiver recordingReceiver, String newFileName) {
        if(state != STATE_LISTENING) throw new IllegalStateException("Not listening!");

        audioHandler.post(new Runnable() {
            @Override
            public void run() {
                flushAudioRecord();
                if (sessionId == null || !persistence.isAllowed() || suspended) {
                    showToast(getString(R.string.capture_storage_blocked));
                    return;
                }
                int prependFrames = (int)(memorySeconds * SAMPLE_RATE / OpusRingBuffer.FRAME_SIZE);
                int framesAvailable = opusRingBuffer.getPersistableFrameCount();

                int skipFrames = Math.max(0, framesAvailable - prependFrames);

                int useFrames = framesAvailable - skipFrames;
                if (useFrames == 0) {
                    showToast(getString(R.string.capture_no_history));
                    return;
                }
                long millis  = System.currentTimeMillis() - 1000L * useFrames * OpusRingBuffer.FRAME_SIZE / SAMPLE_RATE;
                final int flags = DateUtils.FORMAT_SHOW_TIME | DateUtils.FORMAT_SHOW_WEEKDAY | DateUtils.FORMAT_SHOW_DATE;
                final String dateTime = DateUtils.formatDateTime(SaidItService.this, millis, flags);
                String filename = "Echo - " + dateTime + ".opus";
                if(!newFileName.equals("")){
                    filename = newFileName + ".opus";
                }

                File storageDir;
                if(isExternalStorageWritable()){
                    storageDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Echo");
                }else{
                    storageDir = new File(getFilesDir(), "Echo");
                }

                if(!storageDir.exists()){
                    storageDir.mkdir();
                }
                File file = new File(storageDir, filename);

                if (!file.exists()) {
                    try {
                        if (!file.createNewFile()) {
                            throw new IOException("Failed to create file");
                        }
                    } catch (IOException e) {
                        e.printStackTrace();
                        showToast(getString(R.string.cant_create_file) + file.getAbsolutePath());
                    }
                }
                try (OpusFileWriter writer = new OpusFileWriter(file, SAMPLE_RATE)) {
                    try {
                        opusRingBuffer.read(skipFrames, new OpusRingBuffer.FrameConsumer() {
                            @Override
                            public void consume(byte[] frame, int offset, int length) throws IOException {
                                writer.writeFrame(frame, offset, length);
                            }
                        });
                    } catch (IOException e) {
                        showToast(getString(R.string.error_during_writing_history_into) + file.getAbsolutePath());
                        Log.e(TAG, "Error during writing history into " + file.getAbsolutePath(), e);
                    }
                    if (recordingReceiver != null) {
                        reportFile(recordingReceiver, file, writer.getTotalPcmSamples() / (float) SAMPLE_RATE);
                    }
                } catch (IOException e) {
                    showToast(getString(R.string.cant_create_file) + file.getAbsolutePath());
                    Log.e(TAG, "Can't create file " + file.getAbsolutePath(), e);
                }
            }
        });

    }
    private static boolean isExternalStorageWritable() {
        String state = Environment.getExternalStorageState();
        return Environment.MEDIA_MOUNTED.equals(state);
    }
    private void reportFile(RecordingReceiver receiver, File file, float duration) {
        new Handler(Looper.getMainLooper()).post(() -> receiver.fileReady(file, duration));
    }

    private void showToast(String message) {
        new Handler(Looper.getMainLooper()).post(
                () -> Toast.makeText(SaidItService.this, message, Toast.LENGTH_LONG).show());
    }

    public void startRecording(final float prependedMemorySeconds) {
        switch(state) {
            case STATE_READY:
                innerStartListening();
                break;
            case STATE_LISTENING:
                break;
            case STATE_RECORDING:
                return;
        }
        String id = sessionId;
        if (id == null) return;
        state = STATE_RECORDING;
        pendingRecording = () -> {
            if (id.equals(sessionId) && state == STATE_RECORDING) beginManualWriter(prependedMemorySeconds);
        };
        audioHandler.post(this::runPendingRecording);
    }

    private volatile Runnable pendingRecording;
    private volatile boolean captureStarted;

    private void runPendingRecording() {
        if (!captureStarted || !timeline.isOpen()) return;
        Runnable pending = pendingRecording;
        pendingRecording = null;
        if (pending != null) pending.run();
    }

    private void beginManualWriter(final float prependedMemorySeconds) {
        if (sessionId == null || !persistence.isAllowed() || suspended) {
            showToast(getString(R.string.capture_storage_blocked));
            if (state == STATE_RECORDING) state = STATE_LISTENING;
            return;
        }
        int prependFrames = (int)(prependedMemorySeconds * SAMPLE_RATE / OpusRingBuffer.FRAME_SIZE);
        int framesAvailable = opusRingBuffer.getPersistableFrameCount();

        int skipFrames = Math.max(0, framesAvailable - prependFrames);

        int useFrames = framesAvailable - skipFrames;
        long millis  = System.currentTimeMillis() - 1000L * useFrames * OpusRingBuffer.FRAME_SIZE / SAMPLE_RATE;
        final int flags = DateUtils.FORMAT_SHOW_TIME | DateUtils.FORMAT_SHOW_WEEKDAY | DateUtils.FORMAT_SHOW_DATE;
        final String dateTime = DateUtils.formatDateTime(SaidItService.this, millis, flags);
        String filename = "Echo - " + dateTime + ".opus";

        File storageDir;
        if(isExternalStorageWritable()){
            storageDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Echo");
        }else{
            storageDir = new File(getFilesDir(), "Echo");
        }
        final String storagePath = storageDir.getAbsolutePath();

        String path = storagePath + "/" + filename;

        opusFile = new File(path);
        try {
            opusFile.createNewFile();
        } catch (IOException e) {
            filename = filename.replace(':', '.');
            path = storagePath + "/" + filename;
            opusFile = new File(path);
        }
        try {
            opusFileWriter = new OpusFileWriter(opusFile, SAMPLE_RATE);
        } catch (IOException e) {
            final String errorMessage = getString(R.string.cant_create_file) + path;
            showToast(errorMessage);
            Log.e(TAG, errorMessage, e);
            state = STATE_LISTENING;
            return;
        }

        if(skipFrames < framesAvailable) {
            try {
                opusRingBuffer.read(skipFrames, new OpusRingBuffer.FrameConsumer() {
                    @Override
                    public void consume(byte[] frame, int offset, int length) throws IOException {
                        opusFileWriter.writeFrame(frame, offset, length);
                    }
                });
            } catch (IOException e) {
                showToast(getString(R.string.error_during_writing_history_into) + path);
                Log.e(TAG, "Error during writing history into " + path, e);
                stopRecording(new SaidItFragment.NotifyFileReceiver(SaidItService.this), "");
            }
        }
    }

    public long getMemorySize() {
        SharedPreferences preferences = this.getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE);
        long pref = preferences.getLong(AUDIO_MEMORY_SIZE_KEY, getAvailableMemory());
        long available = getAvailableMemory();
        if (pref > available) pref = available;
        return pref;
    }

    public long getAvailableMemory() {
        return Runtime.getRuntime().maxMemory() - RESERVED_MEMORY;
    }

    public void setMemorySize(final long memorySize) {
        final SharedPreferences preferences = this.getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE);
        long clamped = memorySize;
        long available = getAvailableMemory();
        if (clamped > available) clamped = available;
        final long finalSize = clamped;
        preferences.edit().putLong(AUDIO_MEMORY_SIZE_KEY, finalSize).commit();

        if(preferences.getBoolean(AUDIO_MEMORY_ENABLED_KEY, true)) {
            audioHandler.post(new Runnable() {
                @Override
                public void run() {
                    opusRingBuffer.allocate(finalSize);
                }
            });
        }
    }

    public interface RecordingReceiver {
        public void fileReady(File file, float runtime);
    }

    public void stopRecording(final RecordingReceiver recordingReceiver, String newFileName) {
        switch(state) {
            case STATE_READY:
            case STATE_LISTENING:
                return;
            case STATE_RECORDING:
                break;
        }
        state = STATE_LISTENING;

        audioHandler.post(() -> {
            flushAudioRecord();
            finishWriter(recordingReceiver);
        });
        if (!getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE)
                .getBoolean(AUDIO_MEMORY_ENABLED_KEY, true)) innerStopListening();
    }

    private void flushAudioRecord() {
        // Only allowed on the audio thread
        assert audioHandler.getLooper() == Looper.myLooper();
        audioHandler.removeCallbacks(audioReader); // remove any delayed callbacks
        audioReader.run();
    }

    final Runnable audioReader = new Runnable() {
        @Override public void run() {
            if (sessionId == null || !captureStarted || suspended) return;
            if (!microphoneAllowed()) {
                interruptSource("PERMISSION_REVOKED");
                endSession(true);
                return;
            }
            int delay = READ_MS;
            try {
                readSource();
                runPendingRecording();
            } catch (RuntimeException error) {
                Log.w(TAG, "Capture epoch interrupted", error);
                interruptSource("SOURCE_ERROR");
            } finally {
                if (source == null) delay = (int) RETRY_MS;
                if (sessionId != null && !suspended) {
                    audioHandler.removeCallbacks(this);
                    audioHandler.postDelayed(this, delay);
                }
                refreshCaptureStatus(false);
            }
        }
    };

    private void readSource() {
        long now = SystemClock.elapsedRealtime();
        if (source == null) {
            if (now - openedAt < RETRY_MS) return;
            openedAt = lastRead = now;
            attempts++;
            source = new InternalMicProvider(AudioMemory.CHUNK_SIZE);
            sourceGeneration = persistence.generation();
        }
        AudioSourceProvider.Observation before = source.observe();
        if (before.status != AudioSourceProvider.Status.READY) {
            if (timeline.isOpen() || before.status != AudioSourceProvider.Status.UNAVAILABLE
                    || now - openedAt >= RETRY_MS) interruptSource(before.status.name());
            return;
        }
        int read = source.read(input);
        AudioSourceProvider.Observation after = source.observe();
        if (after.status != AudioSourceProvider.Status.READY || !before.matches(after)
                || (route != null && !route.matches(after))) {
            interruptSource(after.status == AudioSourceProvider.Status.READY
                    ? "ROUTE_CHANGED" : after.status.name());
            return;
        }
        if (read < 0 || (read & 1) != 0 || source.overrunFrames() > 0) {
            interruptSource(read < 0 ? "READ_" + read : "INPUT_DISCONTINUITY");
            return;
        }
        if (read == 0) {
            if (now - lastRead >= 2 * RETRY_MS) interruptSource("READ_TIMEOUT");
            return;
        }
        // Discard initial buffered PCM before accepting an epoch.
        if (now - openedAt < 250) return;
        CaptureTimeline.Position position;
        synchronized (this) {
            if (!microphoneAllowed() || sessionId == null) return;
            lastRead = now;
            route = after;
            position = timeline.accept(input, read, SystemClock.elapsedRealtimeNanos(),
                    after.deviceType, after.deviceId, persistence.canPersist(sourceGeneration));
            if (archiveSpan != position.spanId) {
                archiveSpan = position.spanId;
                archive.span(position);
            }
            l1.pcmReady(position);
        }
        try {
            encode(position, read);
            if (position.persistenceAllowed) archive.packetsReady();
        } catch (OpusException | IOException error) {
            outputErrors++;
            pcmBufBytes = 0;
            opusEncoder = null;
            opusRingBuffer.clear();
            finishWriter(new SaidItFragment.NotifyFileReceiver(this));
            Log.w(TAG, "Opus output interrupted", error);
        }
    }

    private void encode(CaptureTimeline.Position position, int read) throws OpusException, IOException {
        if (opusEncoder == null)
            opusEncoder = new OpusEncoder(SAMPLE_RATE, 1, OpusApplication.OPUS_APPLICATION_AUDIO);
        for (int offset = 0; offset < read;) {
            if (pcmBufBytes == 0) packetPosition = position.advance(offset / 2);
            int copy = Math.min(read - offset, pcmBuf.length - pcmBufBytes);
            System.arraycopy(input, offset, pcmBuf, pcmBufBytes, copy);
            offset += copy;
            pcmBufBytes += copy;
            if (pcmBufBytes == pcmBuf.length) {
                int size = opusEncoder.encode(pcmBuf, 0, OpusRingBuffer.FRAME_SIZE, packet, 0, packet.length);
                pcmBufBytes = 0;
                opusRingBuffer.store(java.util.Arrays.copyOf(packet, size), packetPosition);
                if (packetPosition.persistenceAllowed && opusFileWriter != null)
                    opusFileWriter.writeFrame(packet, 0, size);
            }
        }
    }

    L1Worker.Snapshot analysisStatus() { return l1.snapshot(); }

    boolean analysisStorageAllowed() { return persistence.isAllowed(); }

    boolean archiveFallback() { return archive.status() == LocalArchive.Status.FALLBACK; }

    public interface StateCallback {
        public void state(boolean listeningEnabled, boolean recording, float memorized, float totalMemory, float recorded);
    }

    public void getState(final StateCallback stateCallback) {
        final boolean listeningEnabled = sessionId != null;
        final boolean recording = (state == STATE_RECORDING);
        final Handler sourceHandler = new Handler();
        audioHandler.post(new Runnable() {
            @Override
            public void run() {
                int frameCount = opusRingBuffer.getPersistableFrameCount();
                float frameSeconds = (float) frameCount * OpusRingBuffer.FRAME_SIZE / SAMPLE_RATE;

                int recordedSamples = 0;
                if(opusFileWriter != null) {
                    recordedSamples += opusFileWriter.getTotalPcmSamples();
                }
                float recordedSeconds = recordedSamples / (float) SAMPLE_RATE;

                final float finalFrameSeconds = frameSeconds;
                final float finalRecordedSeconds = recordedSeconds;
                sourceHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        stateCallback.state(listeningEnabled, recording,
                                finalFrameSeconds,
                                finalFrameSeconds,
                                finalRecordedSeconds);
                    }
                });
            }
        });
    }

    public float getMemorizedSeconds() {
        long mem = getMemorySize();
        int maxFrames = (int) (mem / (OpusRingBuffer.AVG_FRAME_BUDGET));
        return Math.min(maxFrames, OpusRingBuffer.MAX_FRAMES) * (float) OpusRingBuffer.FRAME_SIZE / SAMPLE_RATE;
    }

    class BackgroundRecorderBinder extends Binder {
        public SaidItService getService() {
            return SaidItService.this;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String id = sessionId;
        if (id == null || intent == null || !id.equals(intent.getStringExtra("session"))) {
            if (id == null) {
                removeCaptureNotification(this);
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        if (START.equals(action)) {
            try {
                startForeground(FOREGROUND_NOTIFICATION_ID, buildNotification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } catch (RuntimeException error) {
                Log.w(TAG, "Microphone foreground service denied", error);
                endSession(true);
                return START_NOT_STICKY;
            }
            mainHandler.removeCallbacks(permissionCheck);
            mainHandler.post(permissionCheck);
            audioHandler.post(() -> {
                if (!id.equals(sessionId) || captureStarted) return;
                long started = SystemClock.elapsedRealtimeNanos();
                long utc = System.currentTimeMillis();
                timeline.start(id, started, utc);
                android.content.SharedPreferences prefs = getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE);
                synchronized (SaidItService.this) {
                    if (!id.equals(sessionId)) return;
                    archiveSpan = 0;
                    archive.start(id, started, utc, opusRingBuffer);
                    l1.start(id, prefs.getInt(L1Worker.PRE_ROLL_KEY, PersistenceGate.PRE_ROLL_SECONDS),
                            prefs.getInt(L1Worker.HOLD_KEY, PersistenceGate.HOLD_SECONDS));
                }
                subscribePcm(true);
                opusRingBuffer.allocate(getMemorySize());
                opusRingBuffer.setPersistenceAllowed(persistence.isAllowed());
                attempts = outputErrors = 0;
                openedAt = -RETRY_MS;
                captureStarted = true;
                audioReader.run();
            });
        } else if (STOP.equals(action)) {
            endSession(true);
        } else {
            audioHandler.post(() -> {
                if (!id.equals(sessionId)) return;
                if (SUSPEND.equals(action) && !suspended) {
                    suspended = true;
                    audioHandler.removeCallbacks(audioReader);
                    interruptSource("USER_SUSPEND");
                } else if (RESUME.equals(action) && suspended && microphoneAllowed()) {
                    suspended = false;
                    audioReader.run();
                } else if (STORAGE.equals(action)) {
                    changePersistence(!persistence.isAllowed());
                }
                refreshCaptureStatus(true);
            });
        }
        return START_NOT_STICKY;
    }

    private void changePersistence(boolean allowed) {
        // AudioRecord may still contain unread PCM from the previous policy.
        // Destroy that queue before opening a source under the new policy.
        if (source != null) {
            timeline.interrupt(SystemClock.elapsedRealtimeNanos(), "PERSISTENCE_BOUNDARY");
            l1.captureGap(sessionId);
            String id = sessionId;
            if (id != null) archive.gap(id, timeline.gapStartNs(), timeline.spanFrames(), "PERSISTENCE_BOUNDARY", opusRingBuffer);
        }
        closeSource();
        opusRingBuffer.clear();
        finishWriter(new SaidItFragment.NotifyFileReceiver(this));
        persistence.change(allowed);
        opusRingBuffer.setPersistenceAllowed(allowed);
        getSharedPreferences(PACKAGE_NAME, MODE_PRIVATE).edit()
                .putBoolean(PERSISTENCE_ALLOWED_KEY, allowed).apply();
    }

    private synchronized void refreshCaptureStatus(boolean force) {
        long now = SystemClock.elapsedRealtime();
        String id = sessionId;
        if (id == null || (!force && now - lastStatusAt < 1000)) return;
        lastStatusAt = now;
        Notification update = buildNotification();
        mainHandler.post(() -> publishForegroundStatus(id, update));
    }

    private synchronized void publishForegroundStatus(String id, Notification update) {
        if (!id.equals(sessionId)) return;
        if (!microphoneAllowed()) {
            endSession(true);
            return;
        }
        try {
            // Keep every update owned by the foreground service.
            startForeground(FOREGROUND_NOTIFICATION_ID, update, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } catch (RuntimeException error) {
            Log.w(TAG, "Microphone foreground update denied", error);
            endSession(true);
        }
    }

    private PendingIntent captureAction(String action, int request) {
        return PendingIntent.getService(this, request, new Intent(this, getClass())
                .setAction(action).setData(android.net.Uri.parse("lifelog://capture/" + sessionId))
                .putExtra("session", sessionId),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification buildNotification() {
        Intent intent = new Intent(this, SaidItActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE);

        String sourceState = getString(suspended ? R.string.capture_suspended
                : timeline.isOpen() ? R.string.capture_active : R.string.capture_waiting);
        String title = getString(R.string.capture_title, getString(R.string.app_name), sourceState);
        String storage = getString(persistence.isAllowed() ? R.string.capture_storage_allowed
                : R.string.capture_storage_denied);
        String buffer = getString(R.string.capture_buffer_value,
                opusRingBuffer.getFrameCount() / 50, (int) getMemorizedSeconds());
        long seconds = timeline.acceptedFrames / 48000;
        String elapsed = String.format(java.util.Locale.getDefault(), "%02d:%02d:%02d",
                seconds / 3600, seconds / 60 % 60, seconds % 60);
        RemoteViews details = new RemoteViews(getPackageName(), R.layout.capture_notification);
        details.setTextViewText(R.id.capture_metric_source, sourceState);
        details.setTextViewText(R.id.capture_metric_storage, storage);
        details.setTextViewText(R.id.capture_metric_buffer, buffer);
        details.setTextViewText(R.id.capture_metric_elapsed, elapsed);
        details.setTextViewText(R.id.capture_metric_gaps, Long.toString(timeline.gaps));
        details.setTextViewText(R.id.capture_metric_attempts, Long.toString(attempts));
        details.setTextViewText(R.id.capture_metric_errors, Long.toString(outputErrors));

        String summary = getString(R.string.capture_summary, storage, buffer);
        if (archive.status() == LocalArchive.Status.FALLBACK) summary += " · " + getString(R.string.local_fallback);
        if (archive.status() == LocalArchive.Status.QUOTA) summary += " · " + getString(R.string.local_quota_reached);
        if (archive.status() == LocalArchive.Status.ERROR) summary += " · " + getString(R.string.local_error);
        return new NotificationCompat.Builder(this, YOUR_NOTIFICATION_CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(summary)
                .setSmallIcon(R.drawable.ic_stat_notify_recording)
                .setContentIntent(pendingIntent)
                .setOnlyAlertOnce(true)
                .setShowWhen(true)
                .setWhen(System.currentTimeMillis())
                .setOngoing(true)
                .setStyle(new NotificationCompat.DecoratedCustomViewStyle())
                .setCustomBigContentView(details)
                .addAction(0, getString(suspended ? R.string.capture_resume : R.string.capture_suspend),
                        captureAction(suspended ? RESUME : SUSPEND, 2))
                .addAction(0, getString(persistence.isAllowed() ? R.string.capture_deny_save : R.string.capture_allow_save),
                        captureAction(STORAGE, 3))
                .addAction(0, getString(R.string.capture_stop), captureAction(STOP, 4))
                .build();
    }
}
