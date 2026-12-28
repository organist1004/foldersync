package com.jaewon.foldersync.sync;

import android.content.Context;
import android.content.SharedPreferences;

import com.jaewon.foldersync.R;

/** Small persistent state: watched folder, destination folder, flags, log. */
public final class AppState {

    private static final String PREFS = "state";
    // v1.4: enlarged from 4000 so dated, detailed error lines survive
    // long enough to diagnose background failures.
    private static final int LOG_MAX = 16000;

    private final SharedPreferences sp;
    /** v2.2.5: kept so the summary setters can hand transfer
     *  counts to SyncNotifier (see setLastSummaryCounts). */
    private final Context appContext;

    public AppState(Context context) {
        this.appContext = context.getApplicationContext();
        this.sp = this.appContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public String treeUri() { return sp.getString("tree_uri", null); }
    public void setTreeUri(String uri) { sp.edit().putString("tree_uri", uri).apply(); }

    public String treeLabel() { return sp.getString("tree_label", null); }
    public void setTreeLabel(String label) {
        sp.edit().putString("tree_label", label).apply();
    }

    public boolean watching() { return sp.getBoolean("watching", false); }
    public void setWatching(boolean w) { sp.edit().putBoolean("watching", w).apply(); }

    // ---- v2.0: 받기 (Drive → 폰) 상태 ----
    // 받기 폴더는 보내기 감시 폴더와 같은 폴더로 지정할 수 없다
    // (업로드→삭제→재다운로드 무한 반복 방지, 2026-12-12 확정 규칙).

    public String receiveTreeUri() { return sp.getString("receive_tree_uri", null); }
    public void setReceiveTreeUri(String uri) {
        sp.edit().putString("receive_tree_uri", uri).apply();
    }

    public String receiveTreeLabel() { return sp.getString("receive_tree_label", null); }
    public void setReceiveTreeLabel(String label) {
        sp.edit().putString("receive_tree_label", label).apply();
    }

    public boolean receiveEnabled() { return sp.getBoolean("receive_enabled", false); }
    public void setReceiveEnabled(boolean on) {
        sp.edit().putBoolean("receive_enabled", on).apply();
    }

    /**
     * 사용자가 선언한 동기화 기기 수 N — 수신 태그가 N개 모이면 정리.
     * v2.2.9: 기본값 1 → 2. 설치 직후·데이터 초기화 직후처럼 선언이
     * 없는 상태에서는 "지우지 않는 쪽"이 기본이어야 한다 — 기본값 1
     * 이면 폰 한 대의 자기 태그만으로 정리가 발동할 수 있다.
     */
    public int deviceCount() { return sp.getInt("device_count", 2); }
    public void setDeviceCount(int n) { sp.edit().putInt("device_count", n).apply(); }

    /**
     * 기기 ID (수신 태그용). v2.2.9부터 설치 단위가 아니라 기기
     * 단위다: ANDROID_ID는 같은 기기·같은 사용자·같은 서명 키에서는
     * 앱을 지웠다 다시 깔아도 유지되므로, 재설치가 새 "기기"를
     * 만들어 내지 않는다. ~2.2.8의 설치 단위 UUID는 재설치·데이터
     * 초기화 때마다 새로 생겼고 옛 태그는 드라이브에 남았다 —
     * 한 폰이 두 기기로 세어져, 다른 폰이 받지 않은 파일까지
     * 정리된 2026-12-17 사고의 근본 원인. ANDROID_ID를 읽을 수
     * 없는 경우에만 기존처럼 영속 UUID로 폴백한다.
     */
    public String deviceId() {
        String androidId = null;
        try {
            androidId = android.provider.Settings.Secure.getString(
                    appContext.getContentResolver(),
                    android.provider.Settings.Secure.ANDROID_ID);
        } catch (Exception ignored) {
            // Fall through to the persisted UUID.
        }
        if (androidId != null && !androidId.isEmpty()
                && !"9774d56d682e549c".equals(androidId)) {
            return "a-" + androidId;
        }
        String id = sp.getString("device_id", null);
        if (id == null) {
            id = java.util.UUID.randomUUID().toString();
            sp.edit().putString("device_id", id).apply();
        }
        return id;
    }

    /**
     * v2.2.9: 이 기기가 ~2.2.8에서 쓰던 설치 단위 UUID. 태그를 쓸
     * 때 자기 옛 신분의 태그를 함께 거둬, 한 기기가 두 신분으로
     * 세어지지 않게 한다 (ApiTagStore.writeMyTag). 현재 ID와
     * 같거나 저장된 UUID가 없으면 null.
     */
    public String legacyDeviceId() {
        String stored = sp.getString("device_id", null);
        if (stored == null) return null;
        return stored.equals(deviceId()) ? null : stored;
    }

    // v2.2.4: 요약을 완성된 문자열로 저장하면 패스가 돈 시점의 언어로
    // 굳어, 언어를 바꿔도 다음 패스까지 옛 문구가 화면에 남는다
    // (재원씨 지적, 2026-12-17). 카운트만 저장하고 읽을 때 현재
    // 언어로 포맷한다. 구버전의 문자열 저장분은 카운트가 없을 때만
    // 폴백으로 읽는다 (다음 패스에서 카운트로 덮인다).
    public String lastReceiveSummary() {
        int[] c = parseCounts(sp.getString("last_receive_summary_counts", null));
        if (c != null && c.length == 5) {
            return Lang.get(R.string.summary_receive, c[0], c[1], c[2], c[3], c[4]);
        }
        return sp.getString("last_receive_summary",
                Lang.get(R.string.default_no_receive_yet));
    }
    public void setLastReceiveSummaryCounts(int seen, int received,
            int alreadyHave, int cleaned, int failed) {
        sp.edit()
                .putString("last_receive_summary_counts",
                        seen + "," + received + "," + alreadyHave + ","
                                + cleaned + "," + failed)
                .remove("last_receive_summary")
                .apply();
        // v2.2.5: every receive pass finalizes its counts here
        // exactly once — the one place the transfer notification
        // hangs (see SyncNotifier). received == 0 posts nothing.
        if (received > 0) {
            try {
                SyncNotifier.notifyReceived(appContext, received);
            } catch (Throwable ignored) {
                // A notification must never break pass bookkeeping.
            }
        }
    }

    private static int[] parseCounts(String raw) {
        if (raw == null) return null;
        try {
            String[] parts = raw.split(",");
            int[] out = new int[parts.length];
            for (int i = 0; i < parts.length; i++) {
                out[i] = Integer.parseInt(parts[i].trim());
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    // ---- v2.0.1: 드라이브 폴더 선택 (보내기 목적지 / 받기 원본) ----
    // 고정 폴더명을 기본값으로 박지 않는다 — 사용자가 직접 고른 뒤에만
    // 이름이 화면에 표시된다. 보내기와 받기는 같은 드라이브 폴더를
    // 동시에 지정할 수 없다 (선택 시점에 거부, MainActivity 담당).

    public String sendDriveFolderId() {
        return sp.getString("send_drive_folder_id", null);
    }
    public void setSendDriveFolderId(String id) {
        sp.edit().putString("send_drive_folder_id", id).apply();
    }

    public String sendDriveFolderName() {
        return sp.getString("send_drive_folder_name", null);
    }
    public void setSendDriveFolderName(String name) {
        sp.edit().putString("send_drive_folder_name", name).apply();
    }

    public String receiveDriveFolderId() {
        return sp.getString("receive_drive_folder_id", null);
    }
    public void setReceiveDriveFolderId(String id) {
        sp.edit().putString("receive_drive_folder_id", id).apply();
    }

    public String receiveDriveFolderName() {
        return sp.getString("receive_drive_folder_name", null);
    }
    public void setReceiveDriveFolderName(String name) {
        sp.edit().putString("receive_drive_folder_name", name).apply();
    }

    // ---- v2.1: 드라이브 폴더를 시스템 선택기(SAF)로 고른 트리 ----
    // drive.file 스코프의 REST 목록은 앱이 만든 파일만 보여서, 맥·웹에서
    // 넣은 파일은 받기가 영영 못 봤다 (2026-12-16 실기기 확정). 시스템
    // 선택기로 고른 드라이브 트리는 DocumentsProvider가 중개하므로
    // 누가 넣은 파일이든 전부 보인다. SAF 트리가 지정된 방향은 SAF
    // 엔진이 돌고, REST 폴더 ID만 있는 방향은 기존 REST 경로가 그대로
    // 돈다 — REST 경로는 SAF가 실기기에서 검증될 때까지 지우지 않는다.

    /** @deprecated v2.3.1: Send is REST-only. Retained only for migration reference. */
    @Deprecated
    public String sendDriveTreeUri() {
        return sp.getString("send_drive_tree_uri", null);
    }
    /** @deprecated v2.3.1: Send is REST-only. Retained only for migration reference. */
    @Deprecated
    public void setSendDriveTreeUri(String uri) {
        sp.edit().putString("send_drive_tree_uri", uri).apply();
    }

    public String sendDriveTreeLabel() {
        return sp.getString("send_drive_tree_label", null);
    }
    public void setSendDriveTreeLabel(String label) {
        sp.edit().putString("send_drive_tree_label", label).apply();
    }

    public String receiveDriveTreeUri() {
        return sp.getString("receive_drive_tree_uri", null);
    }
    public void setReceiveDriveTreeUri(String uri) {
        sp.edit().putString("receive_drive_tree_uri", uri).apply();
    }

    public String receiveDriveTreeLabel() {
        return sp.getString("receive_drive_tree_label", null);
    }
    public void setReceiveDriveTreeLabel(String label) {
        sp.edit().putString("receive_drive_tree_label", label).apply();
    }

    /** @deprecated v2.3.1: 보내기 경로가 REST로 단일화되어 항상 false를 반환합니다. */
    @Deprecated
    public boolean sendSafMode() { return false; }

    /** 받기 드라이브 원본이 SAF 모드인가 (REST보다 우선). */
    public boolean receiveSafMode() { return receiveDriveTreeUri() != null; }

    /** 보내기 드라이브 목적지가 어느 방식으로든 지정됐는가. */
    public boolean sendDriveReady() {
        return sendSafMode() || sendDriveFolderId() != null;
    }

    /** 받기 드라이브 원본이 어느 방식으로든 지정됐는가. */
    public boolean receiveDriveReady() {
        return receiveSafMode() || receiveDriveFolderId() != null;
    }

    // ---- Drive access-token cache ----
    // Background passes reuse one token instead of calling authorize()
    // every minute; a fresh authorize in the background keeps landing on
    // hasResolution, which only the foreground UI can complete.

    public String cachedAccessToken() {
        return sp.getString("access_token", null);
    }

    public long cachedAccessTokenExpiryMs() {
        return sp.getLong("access_token_expiry_ms", 0L);
    }

    /** The cached token when it exists and outlives the margin, else null. */
    public String validAccessToken(long marginMs) {
        String token = cachedAccessToken();
        if (token == null) return null;
        long left = cachedAccessTokenExpiryMs() - System.currentTimeMillis();
        return left > marginMs ? token : null;
    }

    public void cacheAccessToken(String token, long expiryMs) {
        sp.edit().putString("access_token", token)
                .putLong("access_token_expiry_ms", expiryMs)
                .apply();
    }

    public void clearCachedAccessToken() {
        sp.edit().remove("access_token")
                .remove("access_token_expiry_ms")
                .apply();
    }

    /**
     * v2.2.8: process-wide monitor for the token-refresh path.
     * Both background authorizeOnWorker implementations hold it
     * across the check → authorize → cache sequence (with a cache
     * re-check inside), so a foreground connect and a background
     * pass can never run two authorizations over each other, and a
     * token cached meanwhile is picked up instead of re-authorized.
     * Only worker threads ever hold it (authorizeOnWorker is
     * worker-thread-only by contract), so the main thread never
     * blocks on it.
     */
    public static final Object TOKEN_LOCK = new Object();

    /**
     * v2.2.8: drop the cache only when it still holds the token
     * that actually failed. The unconditional clear raced a
     * concurrent refresh: a pass failing with an old token could
     * wipe the fresh token a foreground connect (or another pass's
     * recovery) had cached a moment earlier, forcing a needless
     * re-authorization — and, when that re-authorization landed on
     * hasResolution, a spurious "open the app" state. Returns true
     * when the cache was cleared.
     */
    public boolean clearCachedAccessTokenIfMatches(String failedToken) {
        if (failedToken == null) return false;
        synchronized (TOKEN_LOCK) {
            if (!failedToken.equals(cachedAccessToken())) return false;
            clearCachedAccessToken();
            return true;
        }
    }

    /** One-shot flag: the "open the app once" auth notice was shown. */
    public boolean authNoticeShown() {
        return sp.getBoolean("auth_notice_shown", false);
    }

    public void setAuthNoticeShown(boolean shown) {
        sp.edit().putBoolean("auth_notice_shown", shown).apply();
    }

    // ---- v1.4: consecutive background failure tracking ----
    // After N consecutive failures, WatcherService raises ONE
    // notification (failure_alert_shown guards repeats); a successful
    // pass resets both the counter and the flag.

    public int consecutiveFailures() {
        return sp.getInt("consecutive_failures", 0);
    }

    /** Increments and returns the new consecutive-failure count. */
    public int recordFailure() {
        int next = consecutiveFailures() + 1;
        sp.edit().putInt("consecutive_failures", next).apply();
        return next;
    }

    public void recordSuccess() {
        sp.edit().putInt("consecutive_failures", 0)
                .putBoolean("failure_alert_shown", false)
                .apply();
    }

    // ---- v1.5: transient network outage tracking ----
    // A DNS/connectivity outage is not an app failure: WatcherService
    // logs it once per outage, retries with exponential backoff, and
    // never feeds it into the consecutive-failure alert counter above.

    public int transientFailures() {
        return sp.getInt("transient_failures", 0);
    }

    /** Increments and returns the current outage streak length. */
    public int recordTransientFailure() {
        int next = transientFailures() + 1;
        sp.edit().putInt("transient_failures", next).apply();
        return next;
    }

    /** Whether the current outage already produced its one log line. */
    public boolean transientOutageLogged() {
        return sp.getBoolean("transient_outage_logged", false);
    }

    public void setTransientOutageLogged(boolean logged) {
        sp.edit().putBoolean("transient_outage_logged", logged).apply();
    }

    /**
     * Ends the outage streak. Returns true when that outage had been
     * logged, so the caller can note the recovery exactly once.
     */
    public boolean clearTransientStreak() {
        boolean logged = transientOutageLogged();
        sp.edit().putInt("transient_failures", 0)
                .putBoolean("transient_outage_logged", false)
                .apply();
        return logged;
    }

    public boolean failureAlertShown() {
        return sp.getBoolean("failure_alert_shown", false);
    }

    public void setFailureAlertShown(boolean shown) {
        sp.edit().putBoolean("failure_alert_shown", shown).apply();
    }

    // v2.2.4: 받기와 같은 규칙 — 카운트만 저장하고 현재 언어로 포맷.
    public String lastSummary() {
        int[] c = parseCounts(sp.getString("last_summary_counts", null));
        if (c != null && c.length == 4) {
            return Lang.get(R.string.summary_send, c[0], c[1], c[2], c[3]);
        }
        return sp.getString("last_summary",
                Lang.get(R.string.default_no_sync_yet));
    }

    // ---- v2.2.2: UI language (Lang 정책의 저장소) ----
    // "system" | "en" | "ko" — 해석 규칙은 Lang이 담당하고,
    // 여기에는 사용자의 수동 선택만 저장한다.

    public String langMode() { return sp.getString("lang_mode", Lang.MODE_SYSTEM); }
    public void setLangMode(String mode) {
        sp.edit().putString("lang_mode", mode).apply();
    }
    public void setLastSummaryCounts(int seen, int uploaded,
            int alreadySynced, int failed) {
        sp.edit()
                .putString("last_summary_counts",
                        seen + "," + uploaded + "," + alreadySynced + "," + failed)
                .remove("last_summary")
                .apply();
        // v2.2.5: every send pass finalizes its counts here
        // exactly once — the one place the transfer notification
        // hangs (see SyncNotifier). uploaded == 0 posts nothing.
        if (uploaded > 0) {
            try {
                SyncNotifier.notifySent(appContext, uploaded);
            } catch (Throwable ignored) {
                // A notification must never break pass bookkeeping.
            }
        }
    }

    public void appendLog(String line) {
        // v1.4: include the date so multi-day background logs can be
        // correlated ("[HH:mm]" alone made overnight failures ambiguous).
        String stamp = android.text.format.DateFormat
                .format("MM-dd HH:mm", new java.util.Date()).toString();
        String cur = sp.getString("log", "");
        String next = cur + "[" + stamp + "] " + line + "\n";
        if (next.length() > LOG_MAX) {
            next = next.substring(next.length() - LOG_MAX);
        }
        sp.edit().putString("log", next).apply();
    }

    /**
     * v1.4: log an error with enough detail to identify the cause —
     * never a bare "null" message. Includes the exception class, its
     * message, the root cause (class + message) when the chain differs,
     * and the top stack frame of the outermost exception.
     */
    public void appendError(String prefix, Throwable e) {
        appendLog(prefix + ": " + describe(e));
    }

    /** Human-readable, single-line description of a throwable chain. */
    public static String describe(Throwable e) {
        if (e == null) return "(no exception)";
        StringBuilder sb = new StringBuilder();
        sb.append(e.getClass().getSimpleName());
        String msg = e.getMessage();
        sb.append(": ").append(msg != null ? msg : "(no message)");
        // Root cause, if different from the outermost exception.
        Throwable root = e;
        int guard = 0;
        while (root.getCause() != null && root.getCause() != root && guard++ < 10) {
            root = root.getCause();
        }
        if (root != e) {
            sb.append(" <- caused by ").append(root.getClass().getSimpleName());
            String rm = root.getMessage();
            sb.append(": ").append(rm != null ? rm : "(no message)");
        }
        // Top stack frame of the outermost exception, for locating the throw site.
        StackTraceElement[] st = e.getStackTrace();
        if (st != null && st.length > 0) {
            sb.append(" @ ").append(st[0].getClassName())
              .append('.').append(st[0].getMethodName())
              .append(':').append(st[0].getLineNumber());
        }
        String out = sb.toString().replace('\n', ' ').replace('\r', ' ');
        return out.length() > 600 ? out.substring(0, 600) : out;
    }

    public String log() { return sp.getString("log", ""); }
    public void clearLog() { sp.edit().remove("log").apply(); }
}
