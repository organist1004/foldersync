package com.jaewon.foldersync.sync;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.provider.MediaStore;

import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import java.util.concurrent.TimeUnit;

/**
 * v1.7: owns every system-scheduled safety-net trigger.
 *
 * Two independent nets, both idempotent to (re)register and both
 * gated on watching being on with a folder chosen:
 *
 *  1. A periodic WorkManager request (15 minutes — WorkManager's
 *     minimum period — with a connected-network constraint). It is
 *     persisted by the system, so it wakes the app even after the
 *     process was killed, and SafetyNetWorker then syncs whatever
 *     backlog accumulated while the watcher was dead.
 *
 *  2. A JobScheduler content-uri trigger on the MediaStore images
 *     collection. New screenshots land there, so a new file wakes
 *     the app within moments instead of at the next period. The job
 *     itself does no I/O: it enqueues a one-time safety-net pass
 *     (unique, KEEP — bursts collapse into one pass) and re-arms.
 *
 * MediaStore coverage note: the trigger watches the primary
 * external volume's image collection, which is where the watched
 * folder lives in this app's actual use (the Screenshots folder).
 * Files added to non-media locations or other volumes do not fire
 * it; the periodic net above still covers those.
 */
public final class SafetyNetScheduler {

    static final String PERIODIC_NAME = "safetynet-periodic";
    static final String ONETIME_NAME = "safetynet-once";
    static final int MEDIA_JOB_ID = 7001;

    private SafetyNetScheduler() {}

    private static boolean active(AppState state) {
        // v2.0: the periodic net also serves 받기-only setups.
        // v2.0.1: a direction counts only with its Drive folder picked.
        // v2.1: the Drive folder may be a SAF tree or a REST folder id.
        return (state.watching() && state.treeUri() != null
                    && state.sendDriveReady())
                || (state.receiveEnabled() && state.receiveTreeUri() != null
                    && state.receiveDriveReady());
    }

    private static Constraints networkConstraints() {
        return new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();
    }

    /**
     * Register (or harmlessly re-affirm) both nets. Safe to call on
     * every app start, boot, service start and watch toggle: KEEP
     * policy leaves an existing periodic request untouched, and
     * re-scheduling the job under the same id just replaces it.
     */
    public static void ensureScheduled(Context context) {
        Context app = context.getApplicationContext();
        if (!active(new AppState(app))) return;
        PeriodicWorkRequest periodic = new PeriodicWorkRequest.Builder(
                SafetyNetWorker.class, 15, TimeUnit.MINUTES)
                .setConstraints(networkConstraints())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,
                        10, TimeUnit.MINUTES)
                .build();
        WorkManager.getInstance(app).enqueueUniquePeriodicWork(
                PERIODIC_NAME, ExistingPeriodicWorkPolicy.KEEP, periodic);
        scheduleMediaTrigger(app);
    }

    /** Enqueue a single safety-net pass now (media trigger path). */
    public static void enqueueOneTime(Context context) {
        Context app = context.getApplicationContext();
        if (!active(new AppState(app))) return;
        OneTimeWorkRequest once = new OneTimeWorkRequest.Builder(
                SafetyNetWorker.class)
                .setConstraints(networkConstraints())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,
                        10, TimeUnit.MINUTES)
                .build();
        WorkManager.getInstance(app).enqueueUniqueWork(
                ONETIME_NAME, ExistingWorkPolicy.KEEP, once);
    }

    /**
     * (Re)arm the MediaStore content trigger. Content-trigger jobs
     * are one-shot by nature, so MediaTriggerJobService calls this
     * again every time it fires.
     */
    static void scheduleMediaTrigger(Context context) {
        Context app = context.getApplicationContext();
        if (!active(new AppState(app))) return;
        JobInfo.Builder b = new JobInfo.Builder(MEDIA_JOB_ID,
                new ComponentName(app, MediaTriggerJobService.class))
                .addTriggerContentUri(new JobInfo.TriggerContentUri(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
                // Batch screenshot bursts: fire at most ~a minute
                // after the first change instead of once per file.
                .setTriggerContentMaxDelay(60_000L)
                .setPersisted(false);
        JobScheduler js =
                (JobScheduler) app.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js != null) js.schedule(b.build());
    }

    /** Watching was turned off: retire both nets. */
    public static void cancelAll(Context context) {
        Context app = context.getApplicationContext();
        WorkManager wm = WorkManager.getInstance(app);
        wm.cancelUniqueWork(PERIODIC_NAME);
        wm.cancelUniqueWork(ONETIME_NAME);
        JobScheduler js =
                (JobScheduler) app.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js != null) js.cancel(MEDIA_JOB_ID);
    }
}
