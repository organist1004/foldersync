package com.jaewon.foldersync.sync;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Restart the watcher after reboot when watching was left on. */
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        AppState state = new AppState(context);
        if (state.watching() && state.treeUri() != null) {
            WatcherService.start(context);
            // v1.7: WorkManager work survives reboot on its own, but
            // the one-shot MediaStore trigger job does not — re-arm
            // both safety nets alongside the watcher.
            SafetyNetScheduler.ensureScheduled(context);
        }
    }
}
