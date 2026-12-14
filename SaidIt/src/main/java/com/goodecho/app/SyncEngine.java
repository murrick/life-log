package com.goodecho.app;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONException;
import org.json.JSONObject;

final class SyncEngine {
    static final ExecutorService NETWORK = Executors.newSingleThreadExecutor();
    static final ExecutorService IMPORT = Executors.newSingleThreadExecutor();
    private static final int PERIODIC = 701, NOW = 702, BATCH = 703;

    static SharedPreferences settings(Context context) {
        return context.getSharedPreferences("lifelog-sync", Context.MODE_PRIVATE);
    }

    static void schedule(Context context, boolean now) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        ComponentName service = new ComponentName(context, SyncJob.class);
        if (scheduler.getPendingJob(PERIODIC) == null)
            scheduler.schedule(new JobInfo.Builder(PERIODIC, service).setPersisted(true)
                    .setPeriodic(15 * 60 * 1000L).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).build());
        if (now && scheduler.getPendingJob(NOW) == null)
            scheduler.schedule(new JobInfo.Builder(NOW, service).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build());
    }

    static void batch(Context context) {
        if (!settings(context).getBoolean("configured", false)) return;
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler.getPendingJob(BATCH) != null) return;
        ComponentName service = new ComponentName(context, SyncJob.class);
        scheduler.schedule(new JobInfo.Builder(BATCH, service).setMinimumLatency(5 * 60 * 1000L)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).build());
    }

    static void restoreCleanup(Context context) {
        Context app = context.getApplicationContext();
        NETWORK.execute(() -> {
            LocalArchive archive = LocalArchive.get(app);
            Run.cleanup(archive, new DeliveryStore(archive.index), settings(app));
        });
    }

    static void configure(Context context, ReceiverCredentials credentials) throws Exception {
        DeliveryStore store = new DeliveryStore(LocalArchive.get(context).index);
        store.checkEndpoint(credentials.endpoint);
        String owner = credentials.client().owner();
        store.bind(credentials.endpoint, owner);
        credentials.save(context);
        store.retryAuthentication();
        settings(context).edit().remove("identity_paused").putString("receiver_status", "READY")
                .putBoolean("configured", true).apply();
        schedule(context, true);
    }

    static final class Run {
        private volatile boolean stopped;
        private volatile ReceiverClient client;

        void stop() {
            stopped = true;
            ReceiverClient running = client;
            if (running != null) new Thread(running::cancel, "LifeLog-StopSync").start();
        }

        boolean execute(Context context) {
            if (stopped) return false;
            LocalArchive archive = LocalArchive.get(context);
            DeliveryStore store = new DeliveryStore(archive.index);
            SharedPreferences prefs = settings(context);
            // Recover an interrupted purge before considering new cleanup or a network request.
            cleanup(archive, store, prefs);
            if (stopped) return false;
            store.reconcileLegacyReferences();
            if (prefs.getBoolean("identity_paused", false)) return false;
            ReceiverCredentials config;
            try { config = ReceiverCredentials.load(context); }
            catch (Exception unreadable) {
                status(prefs, "CREDENTIALS_UNAVAILABLE");
                return false;
            }
            if (config == null) return false;
            try {
                store.checkEndpoint(config.endpoint);
                client = config.client();
                if (stopped) return false;
                store.bind(config.endpoint, client.owner());
                status(prefs, "READY");
                for (int i = 0; i < 32 && !stopped; i++) {
                    DeliveryStore.Item item = store.next();
                    if (item == null) return false;
                    try {
                        String exact = store.prepare(item);
                        if (stopped) return false;
                        File file = item.label.equals("CAPTURE") ? archive.file(item.id) : archive.importedFile(item.id);
                        JSONObject ack = client.send(item.kind, item.id, item.revision, exact, file, item.bytes, item.hash);
                        store.delivered(item, ack);
                        if (item.kind.equals("audio") && prefs.getBoolean("purge", false)) cleanup(archive, store, prefs);
                    } catch (ReceiverClient.Failure rejected) {
                        if (stopped) return false;
                        store.fail(item, rejected);
                        if (authentication(rejected.code)) return identityProblem(prefs, rejected.code);
                        if (rejected.code.equals("AUTH_RATE_LIMIT") || rejected.code.equals("AUTH_BUSY")) return true;
                    } catch (javax.net.ssl.SSLHandshakeException invalidTls) {
                        return identityProblem(prefs, "TLS_HANDSHAKE_FAILED");
                    } catch (IOException unavailable) {
                        if (stopped) return false;
                        store.fail(item, new ReceiverClient.Failure("NETWORK_UNAVAILABLE", true));
                        status(prefs, "NETWORK_UNAVAILABLE");
                        return true;
                    } catch (JSONException invalid) {
                        store.fail(item, new ReceiverClient.Failure("INVALID_LOCAL_DESCRIPTOR", false));
                    }
                }
                return !stopped && store.next() != null;
            } catch (ReceiverClient.Failure unavailable) {
                if (stopped) return false;
                if (!unavailable.temporary) return identityProblem(prefs, unavailable.code);
                status(prefs, unavailable.code);
                return true;
            } catch (javax.net.ssl.SSLHandshakeException invalidTls) {
                return identityProblem(prefs, "TLS_HANDSHAKE_FAILED");
            } catch (IOException unavailable) {
                if (stopped) return false;
                status(prefs, "NETWORK_UNAVAILABLE");
                return true;
            } finally { client = null; }
        }

        static void cleanup(LocalArchive archive, DeliveryStore store, SharedPreferences prefs) {
            try {
                store.purge(archive, () -> prefs.getBoolean("purge", false));
                archive.storageTask(() -> { archive.refreshUsage(); return null; }).get();
                prefs.edit().remove("cleanup_error").apply();
            } catch (Exception failure) {
                prefs.edit().putString("cleanup_error", "CLEANUP_PENDING").apply();
            }
        }

        private static void status(SharedPreferences prefs, String code) {
            prefs.edit().putString("receiver_status", code).apply();
        }

        private static boolean identityProblem(SharedPreferences prefs, String code) {
            prefs.edit().putBoolean("identity_paused", true).putString("receiver_status", code).commit();
            return false;
        }

        private static boolean authentication(String code) {
            return code.equals("HTTP_401") || code.equals("HTTP_403") || code.equals("INVALID_CREDENTIALS")
                    || code.equals("USER_DISABLED") || code.equals("DEVICE_NOT_ALLOWED");
        }
    }
}
