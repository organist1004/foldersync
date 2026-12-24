package com.jaewon.foldersync.sync;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.tasks.Tasks;
import com.jaewon.foldersync.DriveAuth;
import com.jaewon.foldersync.MainActivity;
import com.jaewon.foldersync.R;
import com.jaewon.foldersync.drive.DriveClient;

import java.util.concurrent.TimeUnit;

/**
 * v1.7: the safety-net pass, run by WorkManager (periodic schedule
 * and media-trigger one-offs; see SafetyNetScheduler).
 *
 * Why this exists: when Android kills the app process under memory
 * pressure — Uber Driver and navigation are heavy while driving —
 * WatcherService and its folder watcher die with it, and nothing
 * restarts them until the user opens the app. WorkManager work is
 * persisted by the system, so it wakes the app even from a dead
 * process and the backlog syncs.
 *
 * The pass itself deliberately mirrors WatcherService.tick/runPass
 * semantics — same cached-token rules (same TTL and margin), same
 * one-shot re-authorization on a 401, same failure/transient
 * bookkeeping in AppState — and it runs the very same SyncEngine,
 * so the core contract is enforced by exactly one implementation:
 * a file is deleted only after Drive confirms identical size+MD5,
 * and the ledger + Drive-side lookup guard every upload.
 *
 * doWork runs on a WorkManager background thread, so the blocking
 * Tasks.await authorization is safe here for the same reason the
 * v1.5 watcher fix works: nothing in this path touches the main
 * thread (DriveAuth's listener-free authorizeTask is used).
 */
public final class SafetyNetWorker extends Worker {

    // Must match WatcherService's cache semantics so both components
    // honour the same token lifetime in the shared AppState cache.
    private static final long TOKEN_MARGIN_MS = 2 * 60_000L;
    private static final long TOKEN_TTL_MS = 50 * 60_000L;
    // Same channel id WatcherService creates for auth alerts.
    private static final String AUTH_CHANNEL = "auth_alert";
    private static final int AUTH_NOTIF_ID = 1002;

    /** Set by authorizeOnWorker: the auth attempt died on the network. */
    private boolean authWasTransient;

    public SafetyNetWorker(Context context, WorkerParameters params) {
        super(context, params);
        // v2.2.2: 언어 정책(Lang) 정적 조회를 이 실행의 정책
        // 언어로 갈아 둔다 (워커는 실행마다 새로 만들어진다).
        Lang.init(context);
    }

    @Override
    public Result doWork() {
        Context context = getApplicationContext();
        AppState state = new AppState(context);
        // v2.0: the net now covers both directions independently —
        // 보내기 runs only while watching, 받기 only while receive
        // is enabled with a folder chosen.
        // v2.0.1: both directions also need their user-picked Drive
        // folder — there is no fixed-name default any more.
        // v2.1: the Drive folder may be a SAF tree or a REST folder id.
        boolean needSend = state.watching() && state.treeUri() != null
                && state.sendDriveReady();
        boolean needReceive = state.receiveEnabled()
                && state.receiveTreeUri() != null
                && state.receiveDriveReady();
        if (!needSend && !needReceive) {
            // Both directions were turned off after this work was
            // scheduled; a quiet no-op is the correct outcome.
            return Result.success();
        }
        PassGate.Handle gate = PassGate.tryEnter("safetynet");
        if (gate == null) {
            // A watcher tick or a manual sync is already passing over
            // the folder; it sees the same files, so nothing is lost.
            // v2.2.14: but the skip is LOGGED now — up to 2.2.13 this
            // silent return is why a wedged gate looked exactly like
            // "the auto passes just stopped" (2026-12-24).
            try {
                state.appendLog(Lang.get(R.string.log_safetynet_gate_skipped,
                        String.valueOf(PassGate.currentOwner()),
                        (int) PassGate.heldMinutes()));
            } catch (Throwable ignored) {
                // Logging itself must never crash the worker.
            }
            return Result.success();
        }
        try {
            if (gate.stolenHeldMinutes >= 0) {
                state.appendLog(Lang.get(R.string.log_gate_stolen,
                        (int) gate.stolenHeldMinutes));
            }
            Result result = Result.success();
            if (needSend) {
                // v2.1: SAF destinations skip authorization entirely.
                result = state.sendSafMode()
                        ? runSafPass(state, Uri.parse(state.treeUri()))
                        : runWithAuth(state, Uri.parse(state.treeUri()));
            }
            if (needReceive) {
                Result receiveResult = runReceiveWithAuth(state);
                if (receiveResult instanceof Result.Retry) {
                    result = receiveResult;
                }
            }
            return result;
        } catch (Throwable t) {
            // Never let an unexpected throw escape the worker: record
            // it like the watcher does and let the next period retry.
            try {
                if (WatcherService.isTransientNetwork(t)) {
                    noteTransientFailure(state, t);
                    return Result.retry();
                }
                state.appendError(Lang.get(R.string.err_safetynet_sync), t);
                state.recordFailure();
            } catch (Throwable ignored) {
                // Logging itself must never crash the worker.
            }
            return Result.failure();
        } finally {
            PassGate.exit(gate.token);
        }
    }

    private Result runWithAuth(AppState state, Uri treeUri) {
        String cached = state.validAccessToken(TOKEN_MARGIN_MS);
        if (cached != null) {
            return runPass(state, treeUri, cached, false);
        }
        String token = authorizeOnWorker(state);
        if (token == null) {
            // authorizeOnWorker already logged/notified the reason.
            // A transient network death is worth a WorkManager retry;
            // anything else (resolution needed, hard error) just
            // waits for the next scheduled period.
            return authWasTransient ? Result.retry() : Result.success();
        }
        return runPass(state, treeUri, token, false);
    }

    /**
     * Blocking authorization on this worker thread — the same pattern
     * (and the same outcomes) as WatcherService.authorizeOnWorker.
     * Returns a fresh cached token, or null when background
     * authorization cannot complete.
     */
    private String authorizeOnWorker(AppState state) {
      synchronized (AppState.TOKEN_LOCK) {
        // v2.2.8: re-check under the lock — a foreground connect or
        // another pass's recovery may have cached a fresh token
        // since this caller's unlocked check; use it instead of
        // running a second, overlapping authorization.
        String recheck = state.validAccessToken(TOKEN_MARGIN_MS);
        if (recheck != null) return recheck;
        authWasTransient = false;
        final AuthorizationResult result;
        try {
            result = Tasks.await(DriveAuth.authorizeTask(getApplicationContext()),
                    90, TimeUnit.SECONDS);
        } catch (Exception e) {
            if (WatcherService.isTransientNetwork(e)) {
                authWasTransient = true;
                noteTransientFailure(state, e);
            } else {
                state.appendError(Lang.get(R.string.err_connect_failed), e);
                state.recordFailure();
            }
            return null;
        }
        if (result == null) {
            state.appendError(Lang.get(R.string.err_connect_failed),
                    new IllegalStateException(Lang.get(R.string.err_auth_result_empty)));
            state.recordFailure();
            return null;
        }
        if (result.hasResolution()) {
            // Consent needs the UI; log + notify once per transition,
            // exactly as the watcher does (shared AppState flag).
            if (!state.authNoticeShown()) {
                state.setAuthNoticeShown(true);
                state.appendLog(Lang.get(R.string.log_auth_needed));
                showAuthNotification();
            }
            return null;
        }
        String token = result.getAccessToken();
        if (token == null) {
            state.appendError(Lang.get(R.string.err_connect_failed),
                    new IllegalStateException(Lang.get(R.string.err_token_empty)));
            state.recordFailure();
            return null;
        }
        state.cacheAccessToken(token,
                System.currentTimeMillis() + TOKEN_TTL_MS);
        state.setAuthNoticeShown(false);
        return token;
      }
    }

    private void showAuthNotification() {
        Context context = getApplicationContext();
        NotificationManager nm =
                context.getSystemService(NotificationManager.class);
        if (nm == null) return;
        // Idempotent: normally created already by WatcherService, but
        // the worker must not depend on the service having run first.
        nm.createNotificationChannel(new NotificationChannel(
                AUTH_CHANNEL, Lang.get(R.string.channel_auth), NotificationManager.IMPORTANCE_DEFAULT));
        Intent open = new Intent(context, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent tap = PendingIntent.getActivity(context, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification notif = new Notification.Builder(context, AUTH_CHANNEL)
                .setContentTitle(Lang.get(R.string.app_name))
                .setContentText(Lang.get(R.string.notif_auth_text))
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build();
        nm.notify(AUTH_NOTIF_ID, notif);
    }

    private Result runPass(AppState state, Uri treeUri, String token,
                           boolean authRetried) {
        try {
            DriveClient drive = new DriveClient(token);
            // v2.0.1: destination is the user-picked Drive folder.
            String destId = state.sendDriveFolderId();
            SyncEngine engine = new SyncEngine(getApplicationContext());
            SyncEngine.Summary s = engine.runOnce(drive, destId, treeUri,
                    state::appendLog);
            // Same bookkeeping as the watcher: reaching Drive ends a
            // transient outage streak (with its one recovery line).
            if (state.clearTransientStreak()) {
                state.appendLog(Lang.get(R.string.log_network_back));
            }
            if (s.seen > 0) {
                state.setLastSummaryCounts(s.seen, s.uploaded, s.alreadySynced, s.failed);
            }
            if (s.failed == 0) {
                state.recordSuccess();
            } else {
                state.recordFailure();
            }
            return Result.success();
        } catch (DriveClient.AuthExpiredException e) {
            // Same one-shot recovery as the watcher: drop the cache,
            // re-authorize on this thread, retry the pass once.
            // v2.2.8: compare-and-clear, as in the watcher.
            state.clearCachedAccessTokenIfMatches(token);
            if (!authRetried) {
                String fresh = authorizeOnWorker(state);
                if (fresh != null) {
                    state.appendLog(Lang.get(R.string.log_auth_refreshed));
                    return runPass(state, treeUri, fresh, true);
                }
                return authWasTransient ? Result.retry() : Result.success();
            }
            state.appendError(Lang.get(R.string.err_auth_expired), e);
            state.recordFailure();
            return Result.success();
        } catch (Exception e) {
            if (WatcherService.isTransientNetwork(e)) {
                noteTransientFailure(state, e);
                // WorkManager's backoff paces the retry; the periodic
                // schedule remains as the outer guarantee.
                return Result.retry();
            }
            state.appendError(Lang.get(R.string.err_sync), e);
            state.recordFailure();
            return Result.success();
        }
    }

    // ---------- v2.1: SAF passes (no authorization involved) ----------

    private Result runSafPass(AppState state, Uri treeUri) {
        try {
            SafSyncEngine engine = new SafSyncEngine(getApplicationContext());
            SafSyncEngine.Summary s = engine.runOnce(
                    new SafDriveTree(getApplicationContext(),
                            Uri.parse(state.sendDriveTreeUri())),
                    treeUri, state::appendLog);
            if (state.clearTransientStreak()) {
                state.appendLog(Lang.get(R.string.log_network_back));
            }
            if (s.seen > 0) {
                state.setLastSummaryCounts(s.seen, s.uploaded, s.alreadySynced, s.failed);
            }
            if (s.failed == 0) {
                state.recordSuccess();
            } else {
                state.recordFailure();
            }
            return Result.success();
        } catch (Exception e) {
            if (WatcherService.isTransientNetwork(e)) {
                noteTransientFailure(state, e);
                return Result.retry();
            }
            state.appendError(Lang.get(R.string.err_sync), e);
            state.recordFailure();
            return Result.success();
        }
    }

    private Result runSafReceivePass(AppState state) {
        return runSafReceivePass(state, false);
    }

    private Result runSafReceivePass(AppState state, boolean authRetried) {
        try {
            // v2.2: downloads run over SAF with no token, but the
            // receipt-tag channel is the Drive REST API now, so the
            // pass first secures a token with the same rules the
            // REST passes use (valid cache, else one background
            // authorization). When no token can be had — resolution
            // pending, transient outage — the pass still downloads;
            // only the tag-based cleanup decisions defer to the
            // next pass (the engine is told drive == null).
            String token = state.validAccessToken(TOKEN_MARGIN_MS);
            if (token == null) {
                token = authorizeOnWorker(state);
            }
            DriveClient drive = token != null ? new DriveClient(token) : null;
            SafReceiveEngine engine =
                    new SafReceiveEngine(getApplicationContext());
            SafReceiveEngine.Summary s = engine.runOnce(
                    new SafDriveTree(getApplicationContext(),
                            Uri.parse(state.receiveDriveTreeUri())),
                    Uri.parse(state.receiveTreeUri()), drive, state::appendLog);
            if (s.tagAuthFailed) {
                // The token the tag channel was handed is dead.
                // v2.2.8: compare-and-clear — a foreground connect
                // during the pass may have cached a newer token.
                state.clearCachedAccessTokenIfMatches(token);
                if (!authRetried) {
                    // v2.2.6: the same one-shot in-pass recovery
                    // the REST passes have always had — re-authorize
                    // on this thread and run the pass once more,
                    // instead of parking cleanup until the next
                    // period on a single rejection. Expiry is the
                    // routine case (tokens live about an hour and
                    // the cache can hold an aged one); it must heal
                    // inside the pass, not be logged and deferred.
                    String fresh = authorizeOnWorker(state);
                    if (fresh != null) {
                        state.appendLog(Lang.get(R.string.log_auth_refreshed));
                        return runSafReceivePass(state, true);
                    }
                    return authWasTransient ? Result.retry() : Result.success();
                }
                // A token issued seconds ago was rejected too:
                // not a routine expiry — the grant itself needs
                // the user (consent revoked, account change).
                // Surface it once per transition, on the same
                // channel/flag the resolution path uses.
                if (!state.authNoticeShown()) {
                    state.setAuthNoticeShown(true);
                    state.appendLog(Lang.get(R.string.log_auth_needed));
                    showAuthNotification();
                }
            }
            if (state.clearTransientStreak()) {
                state.appendLog(Lang.get(R.string.log_network_back));
            }
            state.setLastReceiveSummaryCounts(s.seen, s.received, s.alreadyHave, s.cleaned, s.failed);
            if (s.failed == 0) {
                state.recordSuccess();
            } else {
                state.recordFailure();
            }
            return Result.success();
        } catch (Exception e) {
            if (WatcherService.isTransientNetwork(e)) {
                noteTransientFailure(state, e);
                return Result.retry();
            }
            state.appendError(Lang.get(R.string.err_receive), e);
            state.recordFailure();
            return Result.success();
        }
    }

    // ---------- v2.0: receive pass (Drive → phone) ----------

    private Result runReceiveWithAuth(AppState state) {
        // v2.1: a SAF source needs no token.
        if (state.receiveSafMode()) {
            return runSafReceivePass(state);
        }
        String cached = state.validAccessToken(TOKEN_MARGIN_MS);
        if (cached != null) {
            return runReceivePass(state, cached, false);
        }
        String token = authorizeOnWorker(state);
        if (token == null) {
            return authWasTransient ? Result.retry() : Result.success();
        }
        return runReceivePass(state, token, false);
    }

    private Result runReceivePass(AppState state, String token,
                                  boolean authRetried) {
        try {
            DriveClient drive = new DriveClient(token);
            ReceiveEngine engine = new ReceiveEngine(getApplicationContext());
            ReceiveEngine.Summary s = engine.runOnce(drive,
                    state.receiveDriveFolderId(),
                    Uri.parse(state.receiveTreeUri()), state::appendLog);
            if (state.clearTransientStreak()) {
                state.appendLog(Lang.get(R.string.log_network_back));
            }
            state.setLastReceiveSummaryCounts(s.seen, s.received, s.alreadyHave, s.cleaned, s.failed);
            if (s.failed == 0) {
                state.recordSuccess();
            } else {
                state.recordFailure();
            }
            return Result.success();
        } catch (DriveClient.AuthExpiredException e) {
            // v2.2.8: compare-and-clear, as in runPass above.
            state.clearCachedAccessTokenIfMatches(token);
            if (!authRetried) {
                String fresh = authorizeOnWorker(state);
                if (fresh != null) {
                    state.appendLog(Lang.get(R.string.log_auth_refreshed));
                    return runReceivePass(state, fresh, true);
                }
                return authWasTransient ? Result.retry() : Result.success();
            }
            state.appendError(Lang.get(R.string.err_auth_expired), e);
            state.recordFailure();
            return Result.success();
        } catch (Exception e) {
            if (WatcherService.isTransientNetwork(e)) {
                noteTransientFailure(state, e);
                return Result.retry();
            }
            state.appendError(Lang.get(R.string.err_receive), e);
            state.recordFailure();
            return Result.success();
        }
    }

    /**
     * One log line per outage (shared AppState streak), as the
     * watcher does. Unlike the watcher there is no in-process backoff
     * field to maintain — WorkManager backoff replaces it.
     */
    private void noteTransientFailure(AppState state, Throwable e) {
        int streak = state.recordTransientFailure();
        if (streak == 1) {
            state.setTransientOutageLogged(true);
            state.appendError(
                    Lang.get(R.string.err_transient_network), e);
        }
    }
}
