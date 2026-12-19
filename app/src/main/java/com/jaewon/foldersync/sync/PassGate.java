package com.jaewon.foldersync.sync;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * v1.7: process-wide gate so only one sync pass runs at a time, no
 * matter which component started it — watcher ticks, the WorkManager
 * safety net, a media-trigger pass, or a manual "sync now".
 *
 * Before v1.7 only WatcherService guarded its own ticks. A safety-net
 * pass overlapping a watcher tick could scan the same file in both
 * passes and race the ledger (the duplicate-upload failure mode the
 * v1.6 notes already suspected from a scan/ledger race). Skipping a
 * pass is always safe: every pass re-scans the whole watched folder,
 * so nothing is lost — the next trigger picks the file up.
 */
public final class PassGate {

    private static final AtomicBoolean BUSY = new AtomicBoolean(false);

    private PassGate() {}

    /** True when this caller now owns the single pass slot. */
    public static boolean tryEnter() {
        return BUSY.compareAndSet(false, true);
    }

    public static void exit() {
        BUSY.set(false);
    }
}
