package com.goodecho.app;

import android.app.job.JobParameters;
import android.app.job.JobService;
import java.util.HashMap;
import java.util.Map;

public final class SyncJob extends JobService {
    private final Map<Integer, SyncEngine.Run> runs = new HashMap<>();

    @Override public boolean onStartJob(JobParameters parameters) {
        SyncEngine.Run run = new SyncEngine.Run();
        runs.put(parameters.getJobId(), run);
        SyncEngine.NETWORK.execute(() -> {
            boolean retry;
            try { retry = run.execute(getApplicationContext()); }
            catch (RuntimeException failure) {
                SyncEngine.settings(this).edit().putString("receiver_status", "LOCAL_STORE_ERROR").apply();
                retry = true;
            }
            boolean reschedule = retry;
            getMainExecutor().execute(() -> {
                if (runs.remove(parameters.getJobId(), run)) jobFinished(parameters, reschedule);
            });
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters parameters) {
        SyncEngine.Run run = runs.remove(parameters.getJobId());
        if (run != null) run.stop();
        return true;
    }
}
