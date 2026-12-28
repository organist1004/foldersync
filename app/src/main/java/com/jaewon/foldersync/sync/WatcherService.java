package com.jaewon.foldersync.sync;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.IBinder;

import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.tasks.Tasks;
import com.jaewon.foldersync.DriveAuth;
import com.jaewon.foldersync.MainActivity;
import com.jaewon.foldersync.R;
import com.jaewon.foldersync.drive.DriveClient;

import java.net.UnknownHostException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Foreground watcher: every minute, one quiet sync pass.
 * Passes never overlap; any failure just waits for the next pass.
 */
public final class WatcherService extends Service {

    private static final String CHANNEL = "watcher";
    private static final String AUTH_CHANNEL = "auth_alert";
    private static final String FAIL_CHANNEL = "sync_fail_alert";
    private static final int NOTIF_ID = 1001;
    private static final int AUTH_NOTIF_ID = 1002;
    private static final int FAIL_NOTIF_ID = 1003;
    /** v1.4: notify once after this many consecutive background failures. */
    static final int FAILURE_ALERT_THRESHOLD = 10;
    /** Stop trusting a cached token this long before its assumed expiry. */
    private static final long TOKEN_MARGIN_MS = 2 * 60_000L;
    /** AuthorizationResult carries no expiry; assume 3000s from issue. */
    private static final long TOKEN_TTL_MS = 50 * 60_000L;

    private ScheduledExecutorService scheduler;
    private final AtomicBoolean running = new AtomicBoolean(false);
    /** v1.5: while a transient network outage backs off, ticks skip. */
    private volatile long backoffUntilMs = 0L;

    // v2.2.2: 언어 정책(Lang) — 서비스 컨텍스트도 감싸서 알림
    // 문자열이 정책 언어로 해석되게 하고, 정적 조회도 갈아 둔다.
    @Override
    protected void attachBaseContext(Context newBase) {
        Lang.init(newBase);
        super.attachBaseContext(Lang.wrap(newBase));
    }

    public static void start(Context context) {
        context.startForegroundService(
                new Intent(context, WatcherService.class));
    }

    public static void stop(Context context) {
        context.stopService(new Intent(context, WatcherService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL, getString(R.string.channel_watcher), NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel(
                AUTH_CHANNEL, getString(R.string.channel_auth), NotificationManager.IMPORTANCE_DEFAULT));
        nm.createNotificationChannel(new NotificationChannel(
                FAIL_CHANNEL, getString(R.string.channel_fail), NotificationManager.IMPORTANCE_DEFAULT));
        Notification notif = new Notification.Builder(this, CHANNEL)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.notif_watching))
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .build();
        startForeground(NOTIF_ID, notif);

        scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.scheduleWithFixedDelay(this::tickSafely, 5, 60, TimeUnit.SECONDS);
        // v1.7: whenever the watcher (re)starts, also re-affirm the
        // WorkManager safety net and the MediaStore trigger, so a
        // process death is covered even if the app is never opened.
        SafetyNetScheduler.ensureScheduled(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (scheduler != null) scheduler.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private void tickSafely() {
        // v1.7: PassGate extends the no-overlap rule process-wide —
        // if a safety-net or manual pass is already scanning the
        // folder, this tick skips (the other pass sees the same
        // files, so nothing is lost).
        // v2.2.14: a stale hold is stolen instead (PassGate), and
        // the steal is logged — a wedged pass must never again
        // silence every component without a trace.
        PassGate.Handle gate = PassGate.tryEnter("watcher");
        if (gate == null) return;
        if (!running.compareAndSet(false, true)) {
            PassGate.exit(gate.token);
            return;
        }
        try {
            if (gate.stolenHeldMinutes >= 0) {
                new AppState(this).appendLog(Lang.get(
                        R.string.log_gate_stolen,
                        (int) gate.stolenHeldMinutes));
            }
            tick();
        } catch (Throwable t) {
            // Next pass retries; nothing is deleted on failure paths.
            // v1.4: do not swallow silently — record class + cause so
            // an unexpected throw is diagnosable from the in-app log.
            // v1.5: a DNS/connectivity outage is transient, not a tick
            // failure — route it to the outage bookkeeping instead.
            try {
                AppState st = new AppState(this);
                if (isTransientNetwork(t)) {
                    noteTransientFailure(st, t);
                } else {
                    st.appendError(Lang.get(R.string.err_watcher_tick), t);
                    noteFailure(st);
                }
            } catch (Throwable ignored) {
                // Logging itself must never crash the watcher.
            }
        } finally {
            running.set(false);
            PassGate.exit(gate.token);
        }
    }

    /** v1.5: true when the failure chain contains a DNS resolution
     *  failure — the signature of a transient connectivity outage. */
    static boolean isTransientNetwork(Throwable t) {
        int guard = 0;
        while (t != null && guard++ < 12) {
            if (t instanceof UnknownHostException) return true;
            t = t.getCause();
        }
        return false;
    }

    /**
     * v1.5: record one transient outage failure. Only the first
     * failure of an outage is logged; later ones just extend the
     * exponential backoff (2, 4, 8, 16, then 30 minutes max) during
     * which ticks skip silently. Outages deliberately do NOT feed
     * noteFailure: no network is not an app malfunction, and a Wi-Fi
     * drop must not march toward the 10-failure user alert.
     */
    private void noteTransientFailure(AppState state, Throwable e) {
        int streak = state.recordTransientFailure();
        if (streak == 1) {
            state.setTransientOutageLogged(true);
            state.appendError(
                    Lang.get(R.string.err_transient_network), e);
        }
        long delay = Math.min(120_000L << Math.min(streak - 1, 4),
                30 * 60_000L);
        backoffUntilMs = System.currentTimeMillis() + delay;
    }

    /** v1.4: count a background failure; alert once at the threshold. */
    private void noteFailure(AppState state) {
        int n = state.recordFailure();
        if (n >= FAILURE_ALERT_THRESHOLD && !state.failureAlertShown()) {
            state.setFailureAlertShown(true);
            state.appendLog(Lang.get(R.string.log_failure_alert_sent, n));
            showFailureNotification(n);
        }
    }

    private void showFailureNotification(int count) {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent tap = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification notif = new Notification.Builder(this, FAIL_CHANNEL)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.notif_failure_text, count))
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build();
        getSystemService(NotificationManager.class)
                .notify(FAIL_NOTIF_ID, notif);
    }

    private void tick() {
        AppState state = new AppState(this);
        String treeStr = state.treeUri();
        if (treeStr == null || !state.watching()) return;
        // v1.5: during a transient-outage backoff, ticks skip quietly.
        if (System.currentTimeMillis() < backoffUntilMs) return;
        Uri treeUri = Uri.parse(treeStr);
        // v2.1: a SAF-picked Drive destination needs no OAuth token —
        // the provider mediates access with the persisted tree grant.
        // v2.3.1: 보내기(Upload)는 REST(SyncEngine)로 단일화 — SAF 보내기 분기 비활성.
        if (false) {
            runSafPass(state, treeUri);
            return;
        }
        // v2.0.1: no pass until the user picks the 보내기 Drive folder.
        if (state.sendDriveFolderId() == null) return;

        // Re-authorizing every minute is what kept failing: in the
        // background the call lands on hasResolution, which only the
        // foreground UI can complete. A still-valid cached token skips
        // authorization entirely.
        String cached = state.validAccessToken(TOKEN_MARGIN_MS);
        if (cached != null) {
            runPass(state, treeUri, cached, false);
            return;
        }

        String token = authorizeOnWorker(state);
        if (token != null) {
            runPass(state, treeUri, token, false);
        }
    }

    /**
     * v1.5: blocking authorization, called ONLY from watcher worker
     * threads (the scheduler thread, or runPass executing on it).
     *
     * This replaces the v1.3/v1.4 callback flow, whose root defect
     * was threading: DriveAuth.authorize registered its Task
     * listeners without an executor, so Play services delivered
     * onToken on the MAIN thread, and the sync pass it launched ran
     * HttpURLConnection there — NetworkOnMainThreadException on every
     * re-authorization pass (roughly hourly, whenever the cached
     * token expired or was cleared). Tasks.await returns on THIS
     * thread, so the token refresh and every Drive call it feeds are
     * guaranteed to run on the worker thread that requested them.
     *
     * Returns a fresh cached token, or null when background
     * authorization cannot complete (resolution needed, error,
     * timeout); those outcomes are logged/notified here exactly as
     * the old callbacks did.
     */
    private String authorizeOnWorker(AppState state) {
      synchronized (AppState.TOKEN_LOCK) {
        // v2.2.8: re-check under the lock — a foreground connect or
        // another pass's recovery may have cached a fresh token
        // since this caller's unlocked check; use it instead of
        // running a second, overlapping authorization.
        String recheck = state.validAccessToken(TOKEN_MARGIN_MS);
        if (recheck != null) return recheck;
        final AuthorizationResult result;
        try {
            result = Tasks.await(DriveAuth.authorizeTask(this),
                    90, TimeUnit.SECONDS);
        } catch (Exception e) {
            if (isTransientNetwork(e)) {
                noteTransientFailure(state, e);
            } else {
                state.appendError(Lang.get(R.string.err_connect_failed), e);
                noteFailure(state);
            }
            return null;
        }
        if (result == null) {
            state.appendError(Lang.get(R.string.err_connect_failed),
                    new IllegalStateException(Lang.get(R.string.err_auth_result_empty)));
            noteFailure(state);
            return null;
        }
        if (result.hasResolution()) {
            // Consent needs the UI; the background cannot show it.
            // Log + notify once per transition into this state,
            // not on every tick while it persists.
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
            noteFailure(state);
            return null;
        }
        state.cacheAccessToken(token,
                System.currentTimeMillis() + TOKEN_TTL_MS);
        state.setAuthNoticeShown(false);
        return token;
      }
    }

    private void showAuthNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent tap = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification notif = new Notification.Builder(this, AUTH_CHANNEL)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.notif_auth_text))
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build();
        getSystemService(NotificationManager.class)
                .notify(AUTH_NOTIF_ID, notif);
    }

    /**
     * v2.1: SAF destination pass — same bookkeeping as runPass, but
     * there is no token to expire: provider failures classify as
     * transient (network) or plain failures exactly as in runPass's
     * generic catch.
     */
    private void runSafPass(AppState state, Uri treeUri) {
        try {
            SafSyncEngine engine = new SafSyncEngine(this);
            SafSyncEngine.Summary s = engine.runOnce(
                    new SafDriveTree(this,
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
                noteFailure(state);
            }
        } catch (Exception e) {
            if (isTransientNetwork(e)) {
                noteTransientFailure(state, e);
                return;
            }
            state.appendError(Lang.get(R.string.err_sync), e);
            noteFailure(state);
        }
    }

    private void runPass(AppState state, Uri treeUri, String token,
                         boolean authRetried) {
        try {
            DriveClient drive = new DriveClient(token);
            // v2.0.1: destination is the user-picked Drive folder.
            String destId = state.sendDriveFolderId();
            SyncEngine engine = new SyncEngine(this);
            SyncEngine.Summary s = engine.runOnce(drive, destId, treeUri,
                    state::appendLog);
            // Reaching Drive at all ends any transient outage streak;
            // if that outage had been logged, note the recovery once.
            if (state.clearTransientStreak()) {
                state.appendLog(Lang.get(R.string.log_network_back));
            }
            if (s.seen > 0) {
                state.setLastSummaryCounts(s.seen, s.uploaded, s.alreadySynced, s.failed);
            }
            if (s.failed == 0) {
                // Clean pass: reset the consecutive-failure counter
                // (and re-arm the one-shot failure alert).
                state.recordSuccess();
            } else {
                noteFailure(state);
            }
        } catch (DriveClient.AuthExpiredException e) {
            // Dead token (401, or auth-related 403 in v1.4): drop the
            // cache. v1.5: instead of deferring re-authorization to
            // the next tick (v1.4 behaviour, whose re-auth pass then
            // died on the main thread), refresh the token right here
            // on this worker thread and retry the pass exactly once.
            // v2.2.8: compare-and-clear — never wipe a newer token a
            // concurrent refresh cached in the meantime.
            state.clearCachedAccessTokenIfMatches(token);
            if (!authRetried) {
                String fresh = authorizeOnWorker(state);
                if (fresh != null) {
                    state.appendLog(Lang.get(R.string.log_auth_refreshed));
                    runPass(state, treeUri, fresh, true);
                }
                // When fresh == null, authorizeOnWorker already
                // logged and notified the reason; nothing more to do.
                return;
            }
            state.appendError(Lang.get(R.string.err_auth_expired), e);
            noteFailure(state);
        } catch (Exception e) {
            // v1.5: a DNS/connectivity failure is a transient outage,
            // not a sync error — one log line per outage, with
            // backoff, and no march toward the failure alert.
            if (isTransientNetwork(e)) {
                noteTransientFailure(state, e);
                return;
            }
            // v1.4: never reduce this to "동기화 오류: null" again —
            // appendError records class, message, root cause and site.
            state.appendError(Lang.get(R.string.err_sync), e);
            noteFailure(state);
        }
    }
}
