package com.jaewon.foldersync.sync;

import android.app.job.JobParameters;
import android.app.job.JobService;

/**
 * v1.7: fired by the JobScheduler content-uri trigger registered in
 * SafetyNetScheduler whenever a new image appears in MediaStore
 * (in practice: a new screenshot in the watched folder).
 *
 * The job does no sync work itself — it re-arms the one-shot
 * trigger and hands the actual pass to the WorkManager safety net,
 * which applies the network constraint, backoff and the shared
 * PassGate. Runs entirely on bookkeeping calls, so it finishes
 * immediately.
 */
public final class MediaTriggerJobService extends JobService {

    @Override
    public boolean onStartJob(JobParameters params) {
        // Content-trigger jobs are one-shot: re-register first, so
        // the next change is caught even while the pass runs.
        SafetyNetScheduler.scheduleMediaTrigger(getApplicationContext());
        SafetyNetScheduler.enqueueOneTime(getApplicationContext());
        jobFinished(params, false);
        return false; // no work continues on this thread
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true; // reschedule if the system stops the job early
    }
}
