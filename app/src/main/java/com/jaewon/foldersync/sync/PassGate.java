package com.jaewon.foldersync.sync;

import android.os.SystemClock;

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
 *
 * v2.2.14: the gate now remembers WHO holds it and since when, and a
 * hold older than {@link #STALE_MS} can be STOLEN. Up to 2.2.13 the
 * gate was a bare AtomicBoolean: one pass thread blocked forever
 * (a ContentResolver call into a wedged Drive DocumentsProvider has
 * no timeout — see ProviderIo) held the boolean for the rest of the
 * process lifetime, and every later pass in every component skipped
 * silently at the gate. On 2026-12-24 a receive pass wedged this
 * way after its tag-channel 401 retry; for over 25 minutes no auto
 * pass ran and nothing was logged anywhere. A stolen gate is safe
 * for the same reason a skip is safe: passes re-scan everything,
 * and the token check in {@link #exit} stops the wedged thread —
 * if it ever returns — from releasing the new holder's slot.
 */
public final class PassGate {

    /**
     * A pass holding the slot longer than this is wedged, not slow:
     * the worst healthy pass (120 s listing-freshness budget, a few
     * 120 s-bounded HTTP calls, downloads) finishes well inside it,
     * and WorkManager itself gives up on a worker after ~10 min.
     */
    private static final long STALE_MS = 10 * 60_000L;

    private static final Object LOCK = new Object();
    /** Token of the current holder; 0 means the slot is free. */
    private static long currentToken;
    private static long nextToken;
    private static long enteredAtMs;
    private static String owner;

    private PassGate() {}

    /** Proof of ownership returned by a successful {@link #tryEnter}. */
    public static final class Handle {
        public final long token;
        /** Minutes the previous hold had lasted when this enter
         *  stole the slot from it; -1 when no steal happened. */
        public final long stolenHeldMinutes;
        private Handle(long token, long stolenHeldMinutes) {
            this.token = token;
            this.stolenHeldMinutes = stolenHeldMinutes;
        }
    }

    /**
     * Try to take the single pass slot for {@code newOwner}.
     * Returns a Handle when this caller now owns the slot — either
     * because it was free or because the previous hold was stale
     * and has been stolen — or null when a live pass holds it.
     */
    public static Handle tryEnter(String newOwner) {
        synchronized (LOCK) {
            long now = SystemClock.elapsedRealtime();
            long stolen = -1;
            if (currentToken != 0) {
                long heldMs = now - enteredAtMs;
                if (heldMs < STALE_MS) return null;
                stolen = heldMs / 60_000L;
            }
            currentToken = ++nextToken;
            enteredAtMs = now;
            owner = newOwner;
            return new Handle(currentToken, stolen);
        }
    }

    /** Who holds the slot now (null when free) — for skip logs. */
    public static String currentOwner() {
        synchronized (LOCK) {
            return owner;
        }
    }

    /** Minutes the current hold has lasted (0 when free). */
    public static long heldMinutes() {
        synchronized (LOCK) {
            if (currentToken == 0) return 0;
            return (SystemClock.elapsedRealtime() - enteredAtMs) / 60_000L;
        }
    }

    /**
     * Release the slot. Only the holder's own token releases it: a
     * thread whose gate was stolen and that finally returns must not
     * free the new holder's slot.
     */
    public static void exit(long token) {
        synchronized (LOCK) {
            if (token != 0 && token == currentToken) {
                currentToken = 0;
                owner = null;
            }
        }
    }
}
