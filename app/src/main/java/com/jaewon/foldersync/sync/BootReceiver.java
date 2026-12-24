package com.jaewon.foldersync.sync;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Restart the watcher after reboot when watching was left on. */
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        AppState state = new AppState(context);
        boolean watching = state.watching() && state.treeUri() != null;
        // v2.2.15: a receive-only setup (받기 on, watching off) got
        // nothing here — the branch below only ever re-armed the
        // nets as a side effect of the watcher restart, so after a
        // reboot a receive-only phone silently stopped receiving
        // until the app was opened again (Sulhwa source review,
        // 2026-12-24). ensureScheduled is gated on the same
        // conditions internally; call it for either direction.
        boolean receiving = state.receiveEnabled()
                && state.receiveTreeUri() != null;
        if (watching) {
            WatcherService.start(context);
        }
        if (watching || receiving) {
            // v1.7: WorkManager work survives reboot on its own, but
            // the one-shot MediaStore trigger job does not — re-arm
            // both safety nets alongside the watcher.
            SafetyNetScheduler.ensureScheduled(context);
        }
    }
}
