package com.jaewon.foldersync;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import com.jaewon.foldersync.drive.DriveClient;
import com.jaewon.foldersync.sync.AppState;
import com.jaewon.foldersync.sync.FolderNameResolver;
import com.jaewon.foldersync.sync.Lang;
import com.jaewon.foldersync.sync.PassGate;
import com.jaewon.foldersync.sync.ReceiveEngine;
import com.jaewon.foldersync.sync.SafDriveTree;
import com.jaewon.foldersync.sync.SafReceiveEngine;
import com.jaewon.foldersync.sync.SafSyncEngine;
import com.jaewon.updatechecker.UpdateChecker;
import com.jaewon.updatechecker.UpdateManifest;
import com.jaewon.foldersync.sync.SafetyNetScheduler;
import com.jaewon.foldersync.sync.SyncEngine;
import com.jaewon.foldersync.sync.WatcherService;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 설희 폴더싱크 — v2.0: 말글과 통일한 3탭 UI (보내기·받기·설정).
 *
 * 보내기 (폰 → 드라이브): 감시 폴더의 파일을 드라이브 폴더로 올리고,
 * 드라이브가 크기와 MD5 일치를 확인한 뒤에만 폰 파일을 지운다.
 * 받기 (드라이브 → 폰): ReceiveEngine의 규칙을 따른다 — 선언한 기기
 * 수만큼 수신 태그가 모일 때만 드라이브 파일을 정리한다.
 * 설정: 언어 설정이 맨 위에 있고, 그 아래에 기록 표시와 파일 기반
 * '로그 보내기' (설희 시리즈 공통 형식)가 있다. v2.2.4 이전에는
 * 이 탭 이름이 '로그'라 언어 설정을 찾기 어려웠다.
 */
public final class MainActivity extends Activity {

    private static final int REQ_TREE = 41;
    private static final int REQ_AUTH = 42;
    private static final int REQ_TREE_RECEIVE = 43;
    // v2.1: 드라이브 폴더도 시스템 선택기(SAF)로 고른다.
    private static final int REQ_TREE_SEND_DRIVE = 44;
    private static final int REQ_TREE_RECEIVE_DRIVE = 45;

    // 설희 시리즈 디자인 토큰 (2026-12-14 시안).
    private static final int PRIMARY = 0xFF6D28D9;
    private static final int DEEP = 0xFF4C1D95;
    private static final int LAVENDER_BG = 0xFFEDE9FE;
    private static final int APP_BG = 0xFFF6F4FB;
    private static final int TEXT = 0xFF211D33;
    private static final int MUTED = 0xFF6B6580;
    private static final int CARD_BORDER = 0xFFE3DCF5;

    private static final int ACTION_NONE = 0;
    private static final int ACTION_SYNC = 1;
    private static final int ACTION_RECEIVE = 2;

    // v2.3.5 (보드 136행 전 앱 로그 표준): 로그 보내기 3채널 — 공유 ·
    // 텔레그램 봇(@sulhee_log_bot) · 이메일.
    private static final String LOG_BOT_URL = "https://t.me/sulhee_log_bot";
    // v2.0.1: 드라이브 폴더 선택도 권한 확인을 거친 뒤 이어진다.
    private static final int ACTION_PICK_SEND_DRIVE = 3;
    private static final int ACTION_PICK_RECEIVE_DRIVE = 4;
    // v2.2: SAF 받기 — 다운로드는 토큰이 필요 없지만 수신 태그 채널이
    // Drive API라, 패스 전에 인증부터 거친다.
    private static final int ACTION_RECEIVE_SAF = 5;
    /** v2.2.6: same assumed token lifetime the background passes
     *  cache with (WatcherService / SafetyNetWorker), so a token
     *  obtained in the foreground is trusted for the same window. */
    private static final long TOKEN_TTL_MS = 50 * 60_000L;
    /** v2.2.14: same pre-expiry margin the background passes use
     *  when deciding a cached token is still good. */
    private static final long TOKEN_MARGIN_MS = 2 * 60_000L;
    /** v2.2.14: how long a manual SAF receive waits for the
     *  authorization Task to answer before proceeding token-less. */
    private static final long AUTH_WATCHDOG_MS = 20_000L;

    // v2.2.2: UI 언어 정책(Lang) — 수동 선택 > 시스템 로케일(ko) >
    // 영어. attachBaseContext에서 감싼 컨텍스트를 설치하므로 이
    // 액티비티의 getString은 항상 정책 언어로 해석된다.
    @Override
    protected void attachBaseContext(Context newBase) {
        Lang.init(newBase);
        super.attachBaseContext(Lang.wrap(newBase));
    }

    private AppState state;
    private TextView statusView;
    private LinearLayout releaseBanner;
    private TextView receiveStatusView;
    private Button watchToggle;
    private Button receiveToggle;
    private final View[] tabPages = new View[3];
    private final LinearLayout[] tabButtons = new LinearLayout[3];
    private final TextView[] tabLabels = new TextView[3];
    private int currentTab = 0;
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    // v2.2.16: live folder names resolved from current URI/ID (Board Row 104).
    private volatile FolderNameResolver.Resolved liveSendLocal;
    private volatile FolderNameResolver.Resolved liveSendDrive;
    private volatile FolderNameResolver.Resolved liveReceiveLocal;
    private volatile FolderNameResolver.Resolved liveReceiveDrive;
    private final java.util.concurrent.atomic.AtomicBoolean refreshingNames =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private boolean pendingAfterAuth;
    private int pendingAction = ACTION_NONE;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        state = new AppState(this);
        setContentView(buildUi());
        refresh();
        checkForUpdates(false);
        // v1.6: 감시가 켜져 있는데 서비스가 죽어 있는 경우(시스템 종료·최근 앱
        // 정리 등)를 앱 실행만으로 복구한다. start는 멱등 — 서비스가 살아 있으면
        // onCreate가 다시 불리지 않아 스케줄러가 중복되지 않는다.
        if (state.watching() && state.treeUri() != null) {
            WatcherService.start(this);
        }
        // v1.7: opening the app also re-affirms the WorkManager
        // safety net and the MediaStore trigger (self-guarding:
        // no-op unless a sync direction is active).
        SafetyNetScheduler.ensureScheduled(this);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{Manifest.permission.POST_NOTIFICATIONS}, 7);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        refreshFolderNamesAsync(false);
    }

    // ---------------- UI ----------------

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(APP_BG);

        root.addView(buildHeader());

        // v2.3.4: 상단 고정 공지/업데이트 배너 (말글 llReleaseBanner 패턴 통일, 모달 다이얼로그 없음).
        releaseBanner = new LinearLayout(this);
        releaseBanner.setOrientation(LinearLayout.VERTICAL);
        releaseBanner.setVisibility(View.GONE);
        LinearLayout.LayoutParams bannerLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        bannerLp.setMargins(dp(12), dp(8), dp(12), 0);
        releaseBanner.setLayoutParams(bannerLp);
        root.addView(releaseBanner);

        FrameLayout content = new FrameLayout(this);
        content.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        tabPages[0] = buildSendPage();
        tabPages[1] = buildReceivePage();
        tabPages[2] = buildLogPage();
        for (View page : tabPages) content.addView(page);
        root.addView(content);

        root.addView(buildTabBar());
        showTab(0);
        return root;
    }

    private View buildHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable grad = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{DEEP, PRIMARY});
        header.setBackground(grad);

        // 헤더 타일: 글자 플레이스홀더 대신 실제 앱 아이콘(A안)을 그대로 보여 준다.
        ImageView tile = new ImageView(this);
        tile.setImageResource(R.mipmap.ic_launcher);
        tile.setScaleType(ImageView.ScaleType.CENTER_CROP);
        tile.setContentDescription(getString(R.string.header_title));
        tile.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(12));
            }
        });
        tile.setClipToOutline(true);
        LinearLayout.LayoutParams tileLp = new LinearLayout.LayoutParams(dp(42), dp(42));
        tileLp.setMarginEnd(dp(12));
        tile.setLayoutParams(tileLp);
        header.addView(tile);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView name = new TextView(this);
        name.setText(R.string.header_title);
        name.setTextSize(19);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setTextColor(Color.WHITE);
        titles.addView(name);
        TextView sub = new TextView(this);
        sub.setText(getString(R.string.header_subtitle, versionName()));
        sub.setTextSize(12);
        sub.setTextColor(0xFFD9CCFF);
        titles.addView(sub);
        header.addView(titles);

        TextView badge = new TextView(this);
        badge.setText(R.string.header_badge);
        badge.setTextSize(11);
        badge.setTextColor(Color.WHITE);
        badge.setPadding(dp(10), dp(4), dp(10), dp(4));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(0x33FFFFFF);
        badgeBg.setCornerRadius(dp(999));
        badge.setBackground(badgeBg);
        header.addView(badge);
        return header;
    }

    private View buildTabBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackgroundColor(Color.WHITE);
        View divider = new View(this);
        divider.setBackgroundColor(CARD_BORDER);
        divider.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 1));
        bar.addView(divider);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(12), dp(8), dp(12), dp(10));
        String[] labels = {getString(R.string.tab_send),
                getString(R.string.tab_receive), getString(R.string.tab_settings)};
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            LinearLayout tab = new LinearLayout(this);
            tab.setGravity(Gravity.CENTER);
            tab.setPadding(dp(8), dp(7), dp(8), dp(7));
            tab.setLayoutParams(new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            TextView label = new TextView(this);
            label.setText(labels[i]);
            label.setTextSize(14);
            label.setGravity(Gravity.CENTER);
            tab.addView(label);
            tab.setOnClickListener(v -> showTab(idx));
            tabButtons[i] = tab;
            tabLabels[i] = label;
            row.addView(tab);
        }
        bar.addView(row);
        return bar;
    }

    private void showTab(int idx) {
        currentTab = idx;
        for (int i = 0; i < tabPages.length; i++) {
            tabPages[i].setVisibility(i == idx ? View.VISIBLE : View.GONE);
            if (i == idx) {
                GradientDrawable pill = new GradientDrawable();
                pill.setColor(LAVENDER_BG);
                pill.setCornerRadius(dp(999));
                tabButtons[i].setBackground(pill);
                tabLabels[i].setTextColor(PRIMARY);
                tabLabels[i].setTypeface(Typeface.DEFAULT_BOLD);
            } else {
                tabButtons[i].setBackground(null);
                tabLabels[i].setTextColor(MUTED);
                tabLabels[i].setTypeface(Typeface.DEFAULT);
            }
        }
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(16));
        bg.setStroke(1, CARD_BORDER);
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(12));
        card.setLayoutParams(lp);
        return card;
    }

    private TextView cardTitle(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(15);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(TEXT);
        t.setPadding(0, 0, 0, dp(8));
        return t;
    }

    private TextView bodyText(int sizeSp) {
        TextView t = new TextView(this);
        t.setTextSize(sizeSp);
        t.setTextColor(TEXT);
        t.setLineSpacing(0, 1.25f);
        return t;
    }

    private TextView noteText(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(12);
        t.setTextColor(MUTED);
        t.setPadding(0, dp(6), 0, 0);
        return t;
    }

    private Button primaryButton(String label, View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(15);
        b.setTextColor(Color.WHITE);
        b.setAllCaps(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(PRIMARY);
        bg.setCornerRadius(dp(999));
        b.setBackground(bg);
        b.setOnClickListener(onClick);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, dp(4));
        b.setLayoutParams(lp);
        return b;
    }

    private Button outlineButton(String label, View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(15);
        b.setTextColor(PRIMARY);
        b.setAllCaps(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(999));
        bg.setStroke(dp(1), PRIMARY);
        b.setBackground(bg);
        b.setOnClickListener(onClick);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, dp(4));
        b.setLayoutParams(lp);
        return b;
    }

    private ScrollView pageOf(LinearLayout col) {
        ScrollView scroll = new ScrollView(this);
        col.setPadding(dp(16), dp(16), dp(16), dp(16));
        scroll.addView(col);
        return scroll;
    }

    private View buildSendPage() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        LinearLayout statusCard = card();
        statusCard.addView(cardTitle(getString(R.string.send_card_title)));
        statusView = bodyText(14);
        statusCard.addView(statusView);
        if (SyncEngine.PRESERVE_LOCAL_ONLY) {
            statusCard.addView(noteText(getString(R.string.send_note_preserve_mode)));
        }
        col.addView(statusCard);

        LinearLayout actions = card();
        actions.addView(primaryButton(getString(R.string.btn_sync_now), v -> syncNow()));
        actions.addView(outlineButton(getString(R.string.btn_connect_check), v -> connect()));
        actions.addView(outlineButton(getString(R.string.btn_pick_watch_folder), v -> pickFolder()));
        actions.addView(outlineButton(getString(R.string.btn_pick_drive_folder),
                v -> pickDriveFolder(true)));
        actions.addView(outlineButton(getString(R.string.btn_refresh_folder_names),
                v -> refreshFolderNamesAsync(true)));
        watchToggle = outlineButton("", v -> toggleWatch());
        actions.addView(watchToggle);
        // v2.0.2: background ticks can be throttled while the app is
        // battery-optimized, but the app no longer requests the exemption
        // itself (that permission was removed). The button only opens the
        // system battery-optimization settings, where the user can exempt
        // the app manually; WorkManager's periodic pass is the safety net
        // either way.
        actions.addView(outlineButton(getString(R.string.btn_battery_settings),
                v -> openBatteryOptimizationSettings()));
        col.addView(actions);
        return pageOf(col);
    }

    private View buildReceivePage() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        LinearLayout statusCard = card();
        statusCard.addView(cardTitle(getString(R.string.receive_card_title)));
        receiveStatusView = bodyText(14);
        statusCard.addView(receiveStatusView);
        statusCard.addView(noteText(getString(R.string.receive_note_cleanup)));
        col.addView(statusCard);

        LinearLayout actions = card();
        actions.addView(primaryButton(getString(R.string.btn_receive_now), v -> receiveNow()));
        actions.addView(outlineButton(getString(R.string.btn_pick_receive_folder), v -> pickReceiveFolder()));
        actions.addView(outlineButton(getString(R.string.btn_pick_drive_folder),
                v -> pickDriveFolder(false)));
        actions.addView(outlineButton(getString(R.string.btn_refresh_folder_names),
                v -> refreshFolderNamesAsync(true)));
        actions.addView(outlineButton(getString(R.string.btn_device_count), v -> pickDeviceCount()));
        receiveToggle = outlineButton("", v -> toggleReceive());
        actions.addView(receiveToggle);
        actions.addView(noteText(getString(R.string.receive_note_same_folder)));
        actions.addView(noteText(getString(R.string.receive_note_saf)));
        col.addView(actions);
        return pageOf(col);
    }

    // v2.2.4: 세 번째 탭은 '설정' — 설정 카드를 맨 위에 두고 그
    // 아래에 로그를 둔다. 종전에는 탭 이름이 '로그'라 언어 설정이
    // 거기 있을 거라고 사용자가 생각하지 못했다 (재원씨 지적).
    private View buildLogPage() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        LinearLayout settingsCard = card();
        settingsCard.addView(cardTitle(getString(R.string.settings_card_title)));
        // v2.2.2: 언어 설정 — 시스템 기본값 / English / 한국어.
        settingsCard.addView(outlineButton(getString(R.string.btn_language),
                v -> pickLanguage()));
        settingsCard.addView(outlineButton(getString(R.string.btn_check_update),
                v -> checkForUpdates(true)));
        col.addView(settingsCard);

        // v2.3.5 (보드 136행): 설정 탭의 긴 로그 본문 표시를 제거하고
        // 백그라운드에만 저장한다. 화면에는 '로그 보내기' 버튼만 남긴다.
        LinearLayout actions = card();
        actions.addView(outlineButton(getString(R.string.btn_send_log), v -> shareLog()));
        col.addView(actions);
        return pageOf(col);
    }

    /**
     * v2.2.2: UI 언어 수동 선택. 항목 라벨은 어느 언어로 표시돼도
     * 고를 수 있게 두 언어를 함께 적는다. 선택하면 저장 즉시
     * Lang 정적 컨텍스트를 갈고 recreate()로 화면 전체를 새
     * 언어로 다시 그린다 (감시 서비스 알림 등은 다음 시작부터
     * 반영되고, 상태 요약은 v2.2.4부터 카운트로 저장돼 표시 시점에
     * 새 언어로 포맷된다).
     */
    private void pickLanguage() {
        String[] items = {"시스템 기본값 · System default", "English", "한국어"};
        String mode = state.langMode();
        int checked = Lang.MODE_KO.equals(mode) ? 2
                : Lang.MODE_EN.equals(mode) ? 1 : 0;
        new AlertDialog.Builder(this)
                .setTitle(R.string.lang_dialog_title)
                .setSingleChoiceItems(items, checked, (dialog, which) -> {
                    String next = which == 2 ? Lang.MODE_KO
                            : which == 1 ? Lang.MODE_EN : Lang.MODE_SYSTEM;
                    state.setLangMode(next);
                    Lang.init(this);
                    dialog.dismiss();
                    recreate();
                })
                .setNegativeButton(R.string.btn_cancel, null)
                .show();
    }

    private String versionName() {
        try {
            return getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    private void refresh() {
        if (statusView == null) return;
        String sendLocalFallback = state.treeLabel();
        String sendLocalDisplay = state.treeUri() == null
                ? getString(R.string.status_not_selected)
                : FolderNameResolver.format(this, liveSendLocal, sendLocalFallback);
        StringBuilder sb = new StringBuilder();
        sb.append(getString(R.string.status_watch_folder,
                sendLocalDisplay)).append('\n');
        // v2.1: SAF 트리가 지정돼 있으면 그 이름이 우선이다.
        // v2.2.16: live display name resolved by current URI/ID.
        boolean sendReady = state.sendDriveReady();
        String sendDriveFallback = state.sendSafMode()
                ? state.sendDriveTreeLabel() : state.sendDriveFolderName();
        String sendDriveDisplay = !sendReady
                ? getString(R.string.status_not_selected)
                : FolderNameResolver.format(this, liveSendDrive, sendDriveFallback);
        sb.append(getString(R.string.status_drive_folder,
                sendDriveDisplay)).append('\n');
        sb.append(getString(R.string.status_watch_state,
                getString(state.watching()
                        ? R.string.status_on : R.string.status_off))).append('\n');
        sb.append(getString(R.string.status_battery,
                getString(isBatteryExempt()
                        ? R.string.status_battery_exempt
                        : R.string.status_battery_applied))).append('\n');
        sb.append(getString(R.string.status_consecutive_failures,
                state.consecutiveFailures())).append('\n');
        sb.append(getString(R.string.status_last_result, state.lastSummary()));
        statusView.setText(sb.toString());
        watchToggle.setText(state.watching()
                ? R.string.btn_watch_off : R.string.btn_watch_on);

        String recvLocalFallback = state.receiveTreeLabel();
        String recvLocalDisplay = state.receiveTreeUri() == null
                ? getString(R.string.status_not_selected)
                : FolderNameResolver.format(this, liveReceiveLocal, recvLocalFallback);
        StringBuilder rb = new StringBuilder();
        rb.append(getString(R.string.status_receive_folder,
                recvLocalDisplay)).append('\n');
        boolean recvReady = state.receiveDriveReady();
        String recvDriveFallback = state.receiveSafMode()
                ? state.receiveDriveTreeLabel() : state.receiveDriveFolderName();
        String recvDriveDisplay = !recvReady
                ? getString(R.string.status_not_selected)
                : FolderNameResolver.format(this, liveReceiveDrive, recvDriveFallback);
        rb.append(getString(R.string.status_drive_folder,
                recvDriveDisplay)).append('\n');
        rb.append(getString(R.string.status_device_count,
                state.deviceCount())).append('\n');
        rb.append(getString(R.string.status_receive_state,
                getString(state.receiveEnabled()
                        ? R.string.status_on : R.string.status_off))).append('\n');
        rb.append(getString(R.string.status_last_result,
                state.lastReceiveSummary()));
        receiveStatusView.setText(rb.toString());
        receiveToggle.setText(state.receiveEnabled()
                ? R.string.btn_receive_off : R.string.btn_receive_on);

    }

    /**
     * v2.2.16: resolve all four folder display names live by their
     * current ID/URI (Board Row 104). Runs on the background executor,
     * never blocks the UI thread. When a name changed on Drive or
     * locally, updates the cached fallback label and records the
     * change in the log. Trashed/missing folders are surfaced clearly.
     */
    private void refreshFolderNamesAsync(boolean userInitiated) {
        if (!refreshingNames.compareAndSet(false, true)) return;
        final String sendLocalUri = state.treeUri();
        final String sendLocalOld = state.treeLabel();
        final boolean sendSaf = state.sendSafMode();
        final String sendDriveUri = state.sendDriveTreeUri();
        final String sendDriveId = state.sendDriveFolderId();
        final String sendDriveOld = sendSaf
                ? state.sendDriveTreeLabel() : state.sendDriveFolderName();

        final String recvLocalUri = state.receiveTreeUri();
        final String recvLocalOld = state.receiveTreeLabel();
        final boolean recvSaf = state.receiveSafMode();
        final String recvDriveUri = state.receiveDriveTreeUri();
        final String recvDriveId = state.receiveDriveFolderId();
        final String recvDriveOld = recvSaf
                ? state.receiveDriveTreeLabel() : state.receiveDriveFolderName();

        final String cachedToken = state.validAccessToken(TOKEN_MARGIN_MS);

        bg.execute(() -> {
            try {
                DriveClient drive = cachedToken != null ? new DriveClient(cachedToken) : null;

                FolderNameResolver.Resolved rSendLocal =
                        FolderNameResolver.resolveLocalTree(this, sendLocalUri, sendLocalOld);
                liveSendLocal = rSendLocal;
                applyResolvedName(rSendLocal, sendLocalOld,
                        getString(R.string.label_send_local),
                        state::setTreeLabel, userInitiated);

                FolderNameResolver.Resolved rSendDrive;
                if (sendSaf) {
                    rSendDrive = FolderNameResolver.resolveSafDriveTree(
                            this, sendDriveUri, sendDriveOld);
                    liveSendDrive = rSendDrive;
                    applyResolvedName(rSendDrive, sendDriveOld,
                            getString(R.string.label_send_drive),
                            state::setSendDriveTreeLabel, userInitiated);
                } else {
                    try {
                        rSendDrive = FolderNameResolver.resolveRestDriveFolder(
                                drive, sendDriveId, sendDriveOld);
                    } catch (DriveClient.AuthExpiredException e) {
                        state.clearCachedAccessTokenIfMatches(cachedToken);
                        rSendDrive = new FolderNameResolver.Resolved(
                                sendDriveOld, FolderNameResolver.Status.STALE_FALLBACK);
                    }
                    liveSendDrive = rSendDrive;
                    applyResolvedName(rSendDrive, sendDriveOld,
                            getString(R.string.label_send_drive),
                            state::setSendDriveFolderName, userInitiated);
                }

                FolderNameResolver.Resolved rRecvLocal =
                        FolderNameResolver.resolveLocalTree(this, recvLocalUri, recvLocalOld);
                liveReceiveLocal = rRecvLocal;
                applyResolvedName(rRecvLocal, recvLocalOld,
                        getString(R.string.label_receive_local),
                        state::setReceiveTreeLabel, userInitiated);

                FolderNameResolver.Resolved rRecvDrive;
                if (recvSaf) {
                    rRecvDrive = FolderNameResolver.resolveSafDriveTree(
                            this, recvDriveUri, recvDriveOld);
                    liveReceiveDrive = rRecvDrive;
                    applyResolvedName(rRecvDrive, recvDriveOld,
                            getString(R.string.label_receive_drive),
                            state::setReceiveDriveTreeLabel, userInitiated);
                } else {
                    try {
                        rRecvDrive = FolderNameResolver.resolveRestDriveFolder(
                                drive, recvDriveId, recvDriveOld);
                    } catch (DriveClient.AuthExpiredException e) {
                        state.clearCachedAccessTokenIfMatches(cachedToken);
                        rRecvDrive = new FolderNameResolver.Resolved(
                                recvDriveOld, FolderNameResolver.Status.STALE_FALLBACK);
                    }
                    liveReceiveDrive = rRecvDrive;
                    applyResolvedName(rRecvDrive, recvDriveOld,
                            getString(R.string.label_receive_drive),
                            state::setReceiveDriveFolderName, userInitiated);
                }
            } finally {
                refreshingNames.set(false);
                runOnUiThread(this::refresh);
            }
        });
    }

    private interface LabelSetter {
        void set(String value);
    }

    private void applyResolvedName(FolderNameResolver.Resolved r,
                                   String oldLabel, String role,
                                   LabelSetter setter, boolean logWarnings) {
        if (r == null || r.status == FolderNameResolver.Status.UNSET) return;
        if (r.isLive()) {
            if (!r.name.equals(oldLabel)) {
                setter.set(r.name);
                if (oldLabel != null && !oldLabel.isEmpty()) {
                    state.appendLog(getString(R.string.log_folder_renamed,
                            role, oldLabel, r.name));
                }
            }
        } else if (r.status == FolderNameResolver.Status.TRASHED && logWarnings) {
            state.appendLog(getString(R.string.log_folder_trashed,
                    role, r.name != null ? r.name : getString(R.string.status_folder_unknown)));
        } else if (r.status == FolderNameResolver.Status.NOT_FOUND && logWarnings) {
            state.appendLog(getString(R.string.log_folder_missing,
                    role, r.name != null ? r.name : getString(R.string.status_folder_unknown)));
        }
    }

    // ---------------- actions ----------------

    /**
     * v2.2.6: foreground authorizations feed the shared token
     * cache too. Before this, a successful manual connect threw
     * its token away — the 2026-12-17 log showed "구글 연결
     * 확인됨" at 19:49 and a background tag pass still dying on
     * an expired token at 20:02, because the background passes
     * never saw the token the user had just proved good.
     */
    private void cacheToken(String token) {
        if (token != null) {
            state.cacheAccessToken(token,
                    System.currentTimeMillis() + TOKEN_TTL_MS);
            state.setAuthNoticeShown(false);
        }
    }

    private void connect() {
        DriveAuth.authorize(this, new DriveAuth.Callback() {
            @Override public void onToken(String token) {
                cacheToken(token);
                toastLog(getString(R.string.msg_connected));
            }
            @Override public void onNeedsResolution(android.content.IntentSender sender) {
                startResolution(sender);
            }
            @Override public void onError(Exception e) {
                state.appendError(getString(R.string.err_connect_failed), e); refresh();
            }
        });
    }

    // ---------------- battery optimization (v2.0.2: settings guidance only) ----------------

    private boolean isBatteryExempt() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    // v2.0.2: the app must not ask for the battery exemption directly
    // (REQUEST_IGNORE_BATTERY_OPTIMIZATIONS was removed from the
    // manifest). Open the system battery-optimization settings list and
    // let the user flip the exemption there themselves. Reading the
    // current exemption state via isIgnoringBatteryOptimizations needs
    // no permission.
    private void openBatteryOptimizationSettings() {
        if (isBatteryExempt()) {
            toastLog(getString(R.string.msg_battery_already_exempt));
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            state.appendLog(getString(R.string.log_battery_settings_opened));
        } catch (Exception e) {
            state.appendError(getString(R.string.err_battery_settings_open), e);
        }
        refresh();
    }

    // v2.2.7: 선택기 시작 위치를 진입점마다 명시한다. EXTRA_INITIAL_URI
    // 없이 ACTION_OPEN_DOCUMENT_TREE만 띄우면 시스템 선택기(DocumentsUI)가
    // 마지막으로 머문 위치에서 열려서, 드라이브를 본 뒤에는 폰 폴더
    // 선택도 드라이브에서 열리고 그 반대도 생겼다 (재원씨 지적 — 버튼
    // 연결·결과 처리는 정상이었고 시작 위치 지정이 빠져 있던 것이 원인).
    // v2.2.10: 시작 위치를 진입점의 대상 루트로 완전히 고정한다. 2.2.7은
    // 저장된 폴더가 대상 제공자의 것이면 그 폴더에서 열었는데, 그것도
    // "이전 선택"이라 시작 위치가 선택 이력에 따라 달라진다 — 재원씨
    // 요구 확정본(2026-12-17)은 시작 위치가 이전 선택과 무관하게 언제나
    // 대상 쪽 기본 위치로 열려야 한다는 것이므로, 저장된 폴더는 시작
    // 위치 계산에 쓰지 않는다.
    private static final String AUTH_LOCAL_STORAGE =
            "com.android.externalstorage.documents";
    private static final String AUTH_GOOGLE_DRIVE =
            "com.google.android.apps.docs.storage";

    private Intent treePickerIntent(boolean drive) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        // v2.3.6: Google Drive SAF 시작 위치 힌트는 buildRootUri로 지정한다.
        // (로컬 피커는 기존 primary: 문서 URI 유지.)
        Uri initial = drive
                ? DocumentsContract.buildRootUri(AUTH_GOOGLE_DRIVE, "root")
                : DocumentsContract.buildDocumentUri(AUTH_LOCAL_STORAGE, "primary:");
        intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial);
        return intent;
    }

    private void pickFolder() {
        startActivityForResult(treePickerIntent(false), REQ_TREE);
    }

    private void pickReceiveFolder() {
        startActivityForResult(treePickerIntent(false), REQ_TREE_RECEIVE);
    }

    // ---------------- v2.0.1: 드라이브 폴더 선택 (보내기·받기 대칭) ----------------
    // 고정 폴더명을 기본값으로 박지 않는다 — 사용자가 목록에서 고르거나
    // 새 폴더를 만들어 지정한 뒤에만 그 이름이 화면에 표시된다.
    // 확정 규칙: 보내기 드라이브 폴더와 받기 드라이브 폴더는 같은
    // 폴더로 지정할 수 없다 — 선택 시점에 거부한다 (ID·이름 모두 대조).

    // v2.1: 드라이브 폴더 선택은 시스템 선택기(SAF)가 기본이다. 선택
    // 화면에서 구글 드라이브를 골라 폴더를 지정하면 DocumentsProvider
    // 중개로 그 폴더의 모든 파일(맥·웹에서 넣은 파일 포함)이 보이고,
    // OAuth 인증도 필요 없다. 아래 fetchDriveFolders 이하의 REST 목록
    // 방식은 SAF가 실기기에서 검증될 때까지 지우지 않고 남겨 둔다 —
    // REST 폴더 ID만 지정된 방향은 기존 REST 엔진이 그대로 돈다.
    private void pickDriveFolder(boolean forSend) {
        if (forSend) {
            // v2.3.1: 보내기(Upload)는 drive.file REST 폴더(루트/앱 소유 상위)로 단일화.
            authorizeThen(ACTION_PICK_SEND_DRIVE);
            return;
        }
        // 받기(Download)는 현행 SAF(SafReceiveEngine) 그대로 유지.
        // 일부 OS/제조사 DocumentsUI가 EXTRA_INITIAL_URI를 무시할 수 있어 짧은 안내 토스트 표시.
        Toast.makeText(this, R.string.toast_pick_drive_hint, Toast.LENGTH_SHORT).show();
        startActivityForResult(treePickerIntent(true), REQ_TREE_RECEIVE_DRIVE);
    }

    private void fetchDriveFolders(String token, boolean forSend) {
        bg.execute(() -> {
            try {
                DriveClient drive = new DriveClient(token);
                List<DriveClient.DriveFile> folders = new ArrayList<>();
                for (DriveClient.DriveFile f : drive.listFolders()) {
                    // 내부 수신 태그 폴더는 선택 대상이 아니다.
                    if (!ReceiveEngine.RECEIPTS_FOLDER_NAME.equals(f.name)) {
                        folders.add(f);
                    }
                }
                runOnUiThread(() -> showDriveFolderPicker(drive, folders, forSend));
            } catch (Exception e) {
                state.appendError(getString(R.string.err_drive_folder_list), e);
                runOnUiThread(this::refresh);
            }
        });
    }

    private void showDriveFolderPicker(DriveClient drive,
                                       List<DriveClient.DriveFile> folders,
                                       boolean forSend) {
        List<String> labels = new ArrayList<>();
        for (DriveClient.DriveFile f : folders) labels.add(f.name);
        labels.add(getString(R.string.picker_new_folder));
        new AlertDialog.Builder(this)
                .setTitle(forSend ? R.string.picker_title_send
                        : R.string.picker_title_receive)
                .setItems(labels.toArray(new String[0]), (dialog, which) -> {
                    if (which == folders.size()) {
                        promptNewDriveFolder(drive, folders, forSend);
                    } else {
                        DriveClient.DriveFile picked = folders.get(which);
                        applyDriveFolder(picked.id, picked.name, forSend);
                    }
                })
                .setNegativeButton(R.string.btn_cancel, null)
                .show();
    }

    private void promptNewDriveFolder(DriveClient drive,
                                      List<DriveClient.DriveFile> existingFolders,
                                      boolean forSend) {
        List<String> parentLabels = new ArrayList<>();
        parentLabels.add(getString(R.string.picker_parent_root));
        for (DriveClient.DriveFile f : existingFolders) parentLabels.add(f.name);
        new AlertDialog.Builder(this)
                .setTitle(R.string.picker_parent_title)
                .setItems(parentLabels.toArray(new String[0]), (d, which) -> {
                    String parentId = which == 0 ? null : existingFolders.get(which - 1).id;
                    showNewFolderNameDialog(drive, parentId, forSend);
                })
                .setNegativeButton(R.string.btn_cancel, null)
                .show();
    }

    private void showNewFolderNameDialog(DriveClient drive, String parentId, boolean forSend) {
        EditText input = new EditText(this);
        input.setHint(R.string.new_folder_hint);
        new AlertDialog.Builder(this)
                .setTitle(R.string.new_folder_title)
                .setView(input)
                .setPositiveButton(R.string.btn_create, (dialog, which) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) {
                        toastLog(getString(R.string.msg_folder_name_empty));
                        return;
                    }
                    if (driveFolderConflicts(null, name, forSend)) {
                        toastLog(getString(R.string.msg_drive_folder_conflict));
                        return;
                    }
                    bg.execute(() -> {
                        try {
                            String id = (parentId == null) ? drive.findFolder(name) : null;
                            if (id == null) id = drive.createFolder(name, parentId);
                            final String folderId = id;
                            runOnUiThread(() ->
                                    applyDriveFolder(folderId, name, forSend));
                        } catch (Exception e) {
                            state.appendError(
                                    getString(R.string.err_drive_folder_create), e);
                            runOnUiThread(this::refresh);
                        }
                    });
                })
                .setNegativeButton(R.string.btn_cancel, null)
                .show();
    }

    /**
     * v2.1: 시스템 선택기로 고른 드라이브 트리가 반대 방향과 같은
     * 폴더인가. URI·문서 ID 대조가 기본이고, 반대 방향이 아직 REST
     * 폴더 ID 방식이면 드라이브 제공자의 문서 ID가 곧 드라이브 파일
     * ID라는 점에 기대어 ID 대조를 한 번 더 시도한다 (최선 노력 —
     * 이름이 같으면 그것도 같은 폴더로 본다).
     */
    private boolean driveTreeConflicts(Uri treeUri, boolean forSend) {
        String otherTree = forSend
                ? state.receiveDriveTreeUri() : state.sendDriveTreeUri();
        if (otherTree != null) {
            if (treeUri.toString().equals(otherTree)) return true;
            try {
                String mine = DocumentsContract.getTreeDocumentId(treeUri);
                String theirs = DocumentsContract.getTreeDocumentId(
                        Uri.parse(otherTree));
                if (mine != null && mine.equals(theirs)) return true;
            } catch (Exception ignored) {
            }
        }
        String otherId = forSend
                ? state.receiveDriveFolderId() : state.sendDriveFolderId();
        String otherLabel = forSend
                ? (state.receiveSafMode()
                        ? state.receiveDriveTreeLabel()
                        : state.receiveDriveFolderName())
                : (state.sendSafMode()
                        ? state.sendDriveTreeLabel()
                        : state.sendDriveFolderName());
        try {
            String docId = DocumentsContract.getTreeDocumentId(treeUri);
            if (docId != null && docId.equals(otherId)) return true;
        } catch (Exception ignored) {
        }
        String myLabel = queryTreeName(treeUri);
        return myLabel != null && myLabel.equals(otherLabel);
    }

    /** 반대 방향에 이미 지정된 드라이브 폴더와 같은 폴더인가. */
    private boolean driveFolderConflicts(String id, String name, boolean forSend) {
        String otherId = forSend
                ? state.receiveDriveFolderId() : state.sendDriveFolderId();
        String otherName = forSend
                ? state.receiveDriveFolderName() : state.sendDriveFolderName();
        return (id != null && id.equals(otherId))
                || (name != null && name.equals(otherName));
    }

    private void applyDriveFolder(String id, String name, boolean forSend) {
        if (driveFolderConflicts(id, name, forSend)) {
            toastLog(getString(R.string.msg_drive_folder_conflict));
            return;
        }
        if (forSend) {
            state.setSendDriveFolderId(id);
            state.setSendDriveFolderName(name);
        } else {
            state.setReceiveDriveFolderId(id);
            state.setReceiveDriveFolderName(name);
        }
        // 안전망은 폴더가 갖춰진 방향만 도므로, 선택 직후 다시 건다.
        SafetyNetScheduler.ensureScheduled(this);
        if (forSend) {
            liveSendDrive = new FolderNameResolver.Resolved(name, FolderNameResolver.Status.LIVE);
        } else {
            liveReceiveDrive = new FolderNameResolver.Resolved(name, FolderNameResolver.Status.LIVE);
        }
        toastLog(getString(forSend ? R.string.msg_send_drive_folder_set
                : R.string.msg_receive_drive_folder_set, name));
        refreshFolderNamesAsync(false);
    }

    private void pickDeviceCount() {
        String[] items = new String[5];
        for (int i = 0; i < items.length; i++) {
            items[i] = getResources().getQuantityString(
                    R.plurals.device_count_item, i + 1, i + 1);
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.device_count_title)
                .setSingleChoiceItems(items, state.deviceCount() - 1,
                        (dialog, which) -> {
                            state.setDeviceCount(which + 1);
                            state.appendLog(getString(
                                    R.string.log_device_count_set, which + 1));
                            dialog.dismiss();
                            refresh();
                        })
                .setNegativeButton(R.string.btn_cancel, null)
                .show();
    }

    private void syncNow() {
        if (state.treeUri() == null) {
            toastLog(getString(R.string.msg_pick_watch_folder_first));
            return;
        }
        if (!state.sendDriveReady()) {
            toastLog(getString(R.string.msg_pick_send_drive_first));
            return;
        }
        // v2.3.1: 보내기(Upload)는 항상 REST(SyncEngine) 경로로 실행.
        authorizeThen(ACTION_SYNC);
    }

    private void receiveNow() {
        // v2.2.14: the press itself always leaves a log line, before
        // any guard, authorization or pass — up to 2.2.13 a press
        // could vanish without a trace when the auth Task never
        // answered (2026-12-24), which read as "the button is dead".
        state.appendLog(getString(R.string.log_manual_receive_pressed));
        refresh();
        if (state.receiveTreeUri() == null) {
            toastLog(getString(R.string.msg_pick_receive_folder_first));
            return;
        }
        if (!state.receiveDriveReady()) {
            toastLog(getString(R.string.msg_pick_receive_drive_first));
            return;
        }
        // v2.2: SAF 받기도 태그 채널용 토큰이 먼저 — 인증이 안 되면
        // 토큰 없이 받아만 오고 정리 판정은 다음 패스로 미룬다.
        if (state.receiveSafMode()) authorizeThen(ACTION_RECEIVE_SAF);
        else authorizeThen(ACTION_RECEIVE);
    }

    private void authorizeThen(int action) {
        // v2.2.14: SAF 받기는 백그라운드 패스와 같은 규칙 — 아직
        // 유효한 캐시 토큰이 있으면 인증을 새로 돌리지 않고 바로
        // 그 토큰으로 패스를 시작한다. 인증 왕복이 수동 받기의
        // 첫 관문일 이유가 없다 (다운로드는 원래 토큰 불필요).
        if (action == ACTION_RECEIVE_SAF) {
            String cached = state.validAccessToken(TOKEN_MARGIN_MS);
            if (cached != null) {
                runSafReceivePass(cached);
                return;
            }
        }
        // v2.3.3: cached valid token fast-path for Drive folder picker too.
        if (action == ACTION_PICK_SEND_DRIVE || action == ACTION_PICK_RECEIVE_DRIVE) {
            String cached = state.validAccessToken(TOKEN_MARGIN_MS);
            if (cached != null) {
                fetchDriveFolders(cached, action == ACTION_PICK_SEND_DRIVE);
                return;
            }
        }
        // v2.2.14: SAF 받기 한정 워치독. DriveAuth의 Task가 성공·
        // 실패 어느 쪽으로도 답하지 않는 경우가 있다 (2026-12-24
        // 실측: 버튼을 눌러도 로그 한 줄 없이 무반응). 20초가
        // 지나면 토큰 없이 받기를 진행하고 그 사실을 로그에
        // 남긴다 — 늦게 도착한 인증 결과는 토큰 캐시만 채우고
        // 패스를 중복 실행하지 않는다.
        final java.util.concurrent.atomic.AtomicBoolean fired =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final android.os.Handler watchdog = new android.os.Handler(
                android.os.Looper.getMainLooper());
        final Runnable noAnswer = () -> {
            if (fired.compareAndSet(false, true)) {
                state.appendLog(getString(R.string.log_auth_no_answer));
                runSafReceivePass(null);
            }
        };
        if (action == ACTION_RECEIVE_SAF) {
            watchdog.postDelayed(noAnswer, AUTH_WATCHDOG_MS);
        }
        try {
            DriveAuth.authorize(this, new DriveAuth.Callback() {
                @Override public void onToken(String token) {
                    if (!fired.compareAndSet(false, true)) {
                        // 워치독이 먼저 진행한 뒤의 늦은 답 — 토큰만
                        // 캐시에 넣어 다음 패스가 쓰게 한다.
                        cacheToken(token);
                        return;
                    }
                    watchdog.removeCallbacks(noAnswer);
                    cacheToken(token);
                    if (action == ACTION_SYNC) runPass(token);
                    else if (action == ACTION_RECEIVE_SAF) runSafReceivePass(token);
                    else if (action == ACTION_RECEIVE) runReceivePass(token);
                    else if (action == ACTION_PICK_SEND_DRIVE) fetchDriveFolders(token, true);
                    else if (action == ACTION_PICK_RECEIVE_DRIVE) fetchDriveFolders(token, false);
                    else {
                        state.appendLog("Unknown auth action: " + action);
                        Toast.makeText(MainActivity.this,
                                getString(R.string.err_connect_failed), Toast.LENGTH_SHORT).show();
                        refresh();
                    }
                }
                @Override public void onNeedsResolution(android.content.IntentSender sender) {
                    if (!fired.compareAndSet(false, true)) return;
                    watchdog.removeCallbacks(noAnswer);
                    pendingAfterAuth = true;
                    pendingAction = action;
                    startResolution(sender);
                }
                @Override public void onError(Exception e) {
                    if (!fired.compareAndSet(false, true)) return;
                    watchdog.removeCallbacks(noAnswer);
                    state.appendError(getString(R.string.err_connect_failed), e);
                    // v2.2: SAF 받기는 인증이 실패해도 다운로드 자체는
                    // 진행한다 (정리 판정만 다음 패스로 보류).
                    if (action == ACTION_RECEIVE_SAF) runSafReceivePass(null);
                    else {
                        if (action == ACTION_PICK_SEND_DRIVE || action == ACTION_PICK_RECEIVE_DRIVE) {
                            Toast.makeText(MainActivity.this,
                                    getString(R.string.err_connect_failed), Toast.LENGTH_SHORT).show();
                        }
                        refresh();
                    }
                }
            });
        } catch (Exception e) {
            // v2.2.14: authorize 자체가 동기적으로 던지는 경우도
            // 무반응으로 끝내지 않는다.
            if (fired.compareAndSet(false, true)) {
                watchdog.removeCallbacks(noAnswer);
                state.appendError(getString(R.string.err_connect_failed), e);
                if (action == ACTION_RECEIVE_SAF) runSafReceivePass(null);
                else {
                    if (action == ACTION_PICK_SEND_DRIVE || action == ACTION_PICK_RECEIVE_DRIVE) {
                        Toast.makeText(MainActivity.this,
                                getString(R.string.err_connect_failed), Toast.LENGTH_SHORT).show();
                    }
                    refresh();
                }
            }
        }
    }

    private void startResolution(android.content.IntentSender sender) {
        try {
            startIntentSenderForResult(sender, REQ_AUTH, null, 0, 0, 0);
        } catch (Exception e) {
            state.appendError(getString(R.string.err_cannot_open_resolution), e); refresh();
        }
    }

    private void toggleWatch() {
        if (!state.watching()) {
            if (state.treeUri() == null) {
                toastLog(getString(R.string.msg_pick_watch_folder_first));
                return;
            }
            if (!state.sendDriveReady()) {
                toastLog(getString(R.string.msg_pick_send_drive_first));
                return;
            }
            state.setWatching(true);
            WatcherService.start(this);
            // v1.7: arm the safety nets too — process death must not
            // silently stop sync while watching is on.
            SafetyNetScheduler.ensureScheduled(this);
            toastLog(getString(R.string.msg_watch_started));
        } else {
            state.setWatching(false);
            WatcherService.stop(this);
            // v1.7: "감시 끄기" retires the safety nets as well — unless
            // 받기 is still on, in which case the periodic net must
            // stay for the receive pass (v2.0).
            updateSafetyNet();
            toastLog(getString(R.string.msg_watch_stopped));
        }
        refresh();
    }

    private void toggleReceive() {
        if (!state.receiveEnabled()) {
            if (state.receiveTreeUri() == null) {
                toastLog(getString(R.string.msg_pick_receive_folder_first));
                return;
            }
            if (!state.receiveDriveReady()) {
                toastLog(getString(R.string.msg_pick_receive_drive_first));
                return;
            }
            state.setReceiveEnabled(true);
            SafetyNetScheduler.ensureScheduled(this);
            toastLog(getString(R.string.msg_receive_started));
        } else {
            state.setReceiveEnabled(false);
            updateSafetyNet();
            toastLog(getString(R.string.msg_receive_stopped));
        }
        refresh();
    }

    /** v2.2.15: both bits of a tree grant, verified at pick time. */
    private static boolean hasReadWriteGrant(int flags) {
        int need = Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        return (flags & need) == need;
    }

    /** Safety net follows whichever direction is still active. */
    private void updateSafetyNet() {
        SafetyNetScheduler.cancelAll(this);
        SafetyNetScheduler.ensureScheduled(this);
    }

    // ---------------- results ----------------

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if ((requestCode == REQ_TREE || requestCode == REQ_TREE_RECEIVE)
                && resultCode == RESULT_OK && data != null) {
            Uri treeUri = data.getData();
            if (treeUri == null) return;
            // 확정 규칙: 보내기 폴더와 받기 폴더는 같은 폴더로 지정할
            // 수 없다 — 선택 시점에 거부한다.
            String other = requestCode == REQ_TREE
                    ? state.receiveTreeUri() : state.treeUri();
            if (treeUri.toString().equals(other)) {
                toastLog(getString(R.string.msg_phone_folder_conflict));
                return;
            }
            int flags = data.getFlags()
                    & (Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            // v2.2.15: verify the grant actually carries both bits
            // before persisting it (Sulhwa source review,
            // 2026-12-24). A partial grant used to be saved as-is,
            // leaving a folder that looked configured but could
            // not be read or written when a pass reached it.
            if (!hasReadWriteGrant(flags)) {
                toastLog(getString(R.string.err_folder_perm_bits));
                return;
            }
            try {
                getContentResolver().takePersistableUriPermission(treeUri, flags);
            } catch (Exception e) {
                state.appendError(getString(R.string.err_folder_perm_save), e); refresh();
                return;
            }
            if (requestCode == REQ_TREE) {
                state.setTreeUri(treeUri.toString());
                state.setTreeLabel(queryTreeName(treeUri));
                liveSendLocal = new FolderNameResolver.Resolved(
                        state.treeLabel(), FolderNameResolver.Status.LIVE);
                toastLog(getString(R.string.msg_watch_folder_set, state.treeLabel()));
            } else {
                state.setReceiveTreeUri(treeUri.toString());
                state.setReceiveTreeLabel(queryTreeName(treeUri));
                liveReceiveLocal = new FolderNameResolver.Resolved(
                        state.receiveTreeLabel(), FolderNameResolver.Status.LIVE);
                toastLog(getString(R.string.msg_receive_folder_set,
                        state.receiveTreeLabel()));
            }
            refresh();
            refreshFolderNamesAsync(false);
        } else if ((requestCode == REQ_TREE_SEND_DRIVE
                        || requestCode == REQ_TREE_RECEIVE_DRIVE)
                && resultCode == RESULT_OK && data != null) {
            // v2.1: 시스템 선택기로 고른 드라이브 폴더.
            Uri treeUri = data.getData();
            if (treeUri == null) return;
            boolean forSend = requestCode == REQ_TREE_SEND_DRIVE;
            if (driveTreeConflicts(treeUri, forSend)) {
                toastLog(getString(R.string.msg_drive_folder_conflict));
                return;
            }
            int flags = data.getFlags()
                    & (Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            // v2.2.15: same grant verification as the local-tree
            // pick above — both bits, or the pick is refused.
            if (!hasReadWriteGrant(flags)) {
                toastLog(getString(R.string.err_folder_perm_bits));
                return;
            }
            try {
                getContentResolver().takePersistableUriPermission(treeUri, flags);
            } catch (Exception e) {
                state.appendError(getString(R.string.err_folder_perm_save), e); refresh();
                return;
            }
            String label = queryTreeName(treeUri);
            if (forSend) {
                state.setSendDriveTreeUri(treeUri.toString());
                state.setSendDriveTreeLabel(label);
            } else {
                state.setReceiveDriveTreeUri(treeUri.toString());
                state.setReceiveDriveTreeLabel(label);
            }
            SafetyNetScheduler.ensureScheduled(this);
            toastLog(getString(forSend ? R.string.msg_send_drive_folder_set
                    : R.string.msg_receive_drive_folder_set, label));
        } else if (requestCode == REQ_AUTH && data != null) {
            try {
                String token = DriveAuth
                        .resultFromIntent(this, data).getAccessToken();
                cacheToken(token);
                toastLog(getString(R.string.msg_auth_confirmed));
                if (pendingAfterAuth) {
                    pendingAfterAuth = false;
                    int action = pendingAction;
                    pendingAction = ACTION_NONE;
                    if (token != null) {
                        if (action == ACTION_SYNC) runPass(token);
                        else if (action == ACTION_RECEIVE) runReceivePass(token);
                        else if (action == ACTION_RECEIVE_SAF) {
                            runSafReceivePass(token);
                        }
                        else if (action == ACTION_PICK_SEND_DRIVE) {
                            fetchDriveFolders(token, true);
                        } else if (action == ACTION_PICK_RECEIVE_DRIVE) {
                            fetchDriveFolders(token, false);
                        }
                    }
                }
            } catch (Exception e) {
                pendingAfterAuth = false;
                pendingAction = ACTION_NONE;
                state.appendError(getString(R.string.err_auth_confirm_failed), e); refresh();
            }
        }
    }

    private String queryTreeName(Uri treeUri) {
        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(
                treeUri, DocumentsContract.getTreeDocumentId(treeUri));
        try (Cursor c = getContentResolver().query(docUri,
                new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                if (name != null) return name;
            }
        } catch (Exception ignored) {
        }
        return treeUri.getLastPathSegment();
    }

    // ---------------- sync passes ----------------

    private void runPass(String token) {
        Uri treeUri = Uri.parse(state.treeUri());
        bg.execute(() -> {
            // v1.7: share the process-wide pass slot with the watcher
            // and the safety net — overlapping scans are the known
            // duplicate-upload race, so a manual sync defers instead.
            // v2.2.14: a stale hold is stolen, and the steal is logged.
            PassGate.Handle gate = PassGate.tryEnter("manual");
            if (gate == null) {
                state.appendLog(getString(R.string.log_manual_sync_skipped));
                runOnUiThread(this::refresh);
                return;
            }
            logGateSteal(gate);
            try {
                DriveClient drive = new DriveClient(token);
                // v2.0.1: 목적지는 사용자가 고른 드라이브 폴더.
                String destId = state.sendDriveFolderId();
                SyncEngine engine = new SyncEngine(this);
                SyncEngine.Summary s = engine.runOnce(
                        drive, destId, treeUri, state::appendLog);
                state.setLastSummaryCounts(s.seen, s.uploaded, s.alreadySynced, s.failed);
                if (s.failed == 0) state.recordSuccess(); else state.recordFailure();
            } catch (Exception e) {
                state.appendError(getString(R.string.err_sync), e);
                if (e instanceof DriveClient.AuthExpiredException) {
                    // v2.2.8: compare-and-clear — never wipe a newer
                    // token cached by a concurrent refresh.
                    state.clearCachedAccessTokenIfMatches(token);
                }
                state.recordFailure();
            } finally {
                PassGate.exit(gate.token);
            }
            runOnUiThread(this::refresh);
            refreshFolderNamesAsync(false);
        });
    }

    private void runReceivePass(String token) {
        Uri treeUri = Uri.parse(state.receiveTreeUri());
        bg.execute(() -> {
            PassGate.Handle gate = PassGate.tryEnter("manual");
            if (gate == null) {
                state.appendLog(getString(R.string.log_manual_receive_skipped));
                runOnUiThread(this::refresh);
                return;
            }
            logGateSteal(gate);
            try {
                DriveClient drive = new DriveClient(token);
                ReceiveEngine engine = new ReceiveEngine(this);
                ReceiveEngine.Summary s = engine.runOnce(
                        drive, state.receiveDriveFolderId(),
                        treeUri, state::appendLog);
                state.setLastReceiveSummaryCounts(s.seen, s.received, s.alreadyHave, s.cleaned, s.failed);
                if (s.failed == 0) state.recordSuccess(); else state.recordFailure();
            } catch (Exception e) {
                state.appendError(getString(R.string.err_receive), e);
                if (e instanceof DriveClient.AuthExpiredException) {
                    // v2.2.8: compare-and-clear, as in the send pass.
                    state.clearCachedAccessTokenIfMatches(token);
                }
                state.recordFailure();
            } finally {
                PassGate.exit(gate.token);
            }
            runOnUiThread(this::refresh);
            refreshFolderNamesAsync(false);
        });
    }

    // ---------------- v2.1: SAF 패스 (토큰 없이 DocumentsContract로) ----------------

    private void runSafPass() {
        // v2.3.1: 보내기 SAF 경로 차단 — REST(SyncEngine)로 단일화됨.
        state.appendLog(getString(R.string.log_saf_send_disabled));
        runOnUiThread(this::refresh);
        if (true) return;
        Uri treeUri = Uri.parse(state.treeUri());
        Uri driveTreeUri = Uri.parse(state.sendDriveTreeUri());
        bg.execute(() -> {
            PassGate.Handle gate = PassGate.tryEnter("manual");
            if (gate == null) {
                state.appendLog(getString(R.string.log_manual_sync_skipped));
                runOnUiThread(this::refresh);
                return;
            }
            logGateSteal(gate);
            try {
                SafSyncEngine engine = new SafSyncEngine(this);
                SafSyncEngine.Summary s = engine.runOnce(
                        new SafDriveTree(this, driveTreeUri),
                        treeUri, state::appendLog);
                state.setLastSummaryCounts(s.seen, s.uploaded, s.alreadySynced, s.failed);
                if (s.failed == 0) state.recordSuccess(); else state.recordFailure();
            } catch (Exception e) {
                state.appendError(getString(R.string.err_sync), e);
                state.recordFailure();
            } finally {
                PassGate.exit(gate.token);
            }
            runOnUiThread(this::refresh);
            refreshFolderNamesAsync(false);
        });
    }

    private void runSafReceivePass(String token) {
        Uri treeUri = Uri.parse(state.receiveTreeUri());
        Uri driveTreeUri = Uri.parse(state.receiveDriveTreeUri());
        // v2.2: 토큰이 있으면 태그 채널(Drive API)까지, 없으면
        // 다운로드만 하고 정리 판정은 다음 패스로 미룬다.
        DriveClient drive = token != null ? new DriveClient(token) : null;
        bg.execute(() -> {
            PassGate.Handle gate = PassGate.tryEnter("manual");
            if (gate == null) {
                state.appendLog(getString(R.string.log_manual_receive_skipped));
                runOnUiThread(this::refresh);
                return;
            }
            logGateSteal(gate);
            try {
                SafReceiveEngine engine = new SafReceiveEngine(this);
                SafReceiveEngine.Summary s = engine.runOnce(
                        new SafDriveTree(this, driveTreeUri),
                        treeUri, drive, state::appendLog);
                if (s.tagAuthFailed) {
                    // v2.2.8: compare-and-clear — the background may
                    // have cached a newer token during this pass.
                    state.clearCachedAccessTokenIfMatches(token);
                }
                state.setLastReceiveSummaryCounts(s.seen, s.received, s.alreadyHave, s.cleaned, s.failed);
                if (s.failed == 0) state.recordSuccess(); else state.recordFailure();
            } catch (Exception e) {
                state.appendError(getString(R.string.err_receive), e);
                state.recordFailure();
            } finally {
                PassGate.exit(gate.token);
            }
            runOnUiThread(this::refresh);
        });
    }

    /** v2.2.14: a manual pass that had to steal the pass slot from
     *  a wedged predecessor says so in the log. */
    private void logGateSteal(PassGate.Handle gate) {
        if (gate.stolenHeldMinutes >= 0) {
            state.appendLog(getString(R.string.log_gate_stolen,
                    (int) gate.stolenHeldMinutes));
        }
    }

    private void toastLog(String line) {
        state.appendLog(line);
        refresh();
    }

    /**
     * v2.0: 설희 시리즈 공통 로그 형식 (2026-12-14 확정) — 파일로
     * 만들어 공유한다. 파일명 foldersync_log_YYYYMMDD_HHMM.txt,
     * 첫머리에 앱·기기 정보 헤더, 공유 제목 "[폴더싱크 로그]".
     * 받는 쪽은 텔레그램이 1순위 — 봇 토큰은 앱에 넣지 않고, 공유
     * 시트에서 사용자가 직접 골라 보내는 방식이다 (미설치 시 폴백).
     */
    private void shareLog() {
        bg.execute(() -> {
            File file;
            try {
                Date now = new Date();
                String stamp = new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US)
                        .format(now);
                File dir = new File(getCacheDir(), "logs");
                if (!dir.exists()) dir.mkdirs();
                file = new File(dir, "foldersync_log_" + stamp + ".txt");
                StringBuilder sb = new StringBuilder();
                sb.append(getString(R.string.logfile_header_title)).append('\n');
                sb.append(getString(R.string.logfile_app, versionName())).append('\n');
                sb.append(getString(R.string.logfile_device,
                        Build.MANUFACTURER, Build.MODEL)).append('\n');
                sb.append(getString(R.string.logfile_android,
                        Build.VERSION.RELEASE, Build.VERSION.SDK_INT)).append('\n');
                sb.append(getString(R.string.logfile_created, new SimpleDateFormat(
                        "yyyy-MM-dd HH:mm:ss", Locale.US).format(now))).append('\n');
                sb.append("----\n");
                String log = state.log();
                sb.append(log.isEmpty() ? getString(R.string.logfile_empty) : log);
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                state.appendError(getString(R.string.err_log_file_create), e);
                runOnUiThread(this::refresh);
                return;
            }
            final File shareFile = file;
            // v2.2.1: 공유 시트를 바로 띄우지 않고 안내를 먼저 띄운다.
            runOnUiThread(() -> showShareLogGuide(shareFile));
        });
    }

    /**
     * v2.2.1: 로그 보내기 안내 (2026-12-17 재원씨 확정). 처음 쓰는
     * 사람은 텔레그램 봇 대화가 목록에 없어 보낼 곳을 모른다는 지적에
     * 대한 보완 — [봇 열기]로 봇 대화를 열어 Start를 누르면 이후
     * 공유 목록에 봇이 뜬다는 안내와, GitHub 이슈로 보내는 경로를
     * 함께 넣었다. [공유하기]는 기존 공유 시트 그대로다.
     */
    private void showShareLogGuide(File shareFile) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.btn_send_log)
                .setMessage(R.string.guide_message)
                .setPositiveButton(R.string.btn_open_bot,
                        (dialog, which) -> openUrl(LOG_BOT_URL))
                .setNeutralButton(R.string.btn_email_log,
                        (dialog, which) -> emailLogFile(shareFile))
                .setNegativeButton(R.string.btn_share,
                        (dialog, which) -> shareLogFile(shareFile))
                .show();
    }

    /** v2.2.1: 안내 다이얼로그의 링크 열기. 실패해도 앱은 계속 쓴다. */
    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            state.appendError(getString(R.string.err_open_link, url), e);
            refresh();
        }
    }

    /** v2.2.1: 기존 공유 시트 실행 부분 (shareLog에서 분리). */
    private void shareLogFile(File shareFile) {
                try {
                    Uri uri = FileProvider.getUriForFile(
                            this, "com.jaewon.foldersync.fileprovider", shareFile);
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("text/plain");
                    send.putExtra(Intent.EXTRA_STREAM, uri);
                    send.setClipData(ClipData.newRawUri(null, uri));
                    send.putExtra(Intent.EXTRA_SUBJECT,
                            getString(R.string.share_subject));
                    // v2.2.1: 받는 곳(@sulhee_log_bot) 표기를 더했다 —
                    // 공유받은 쪽에서 어디로 보낼 로그인지 바로 알게.
                    send.putExtra(Intent.EXTRA_TEXT,
                            getString(R.string.share_text, shareFile.getName()));
                    // v2.1.1: EXTRA_TEXT 제거 테스트 종결 (2026-12-16
                    // 재원씨 실기기 확인) — EXTRA_TEXT가 없으면 뮤즈
                    // 공유에서 텍스트마저 오지 않아, 텍스트라도 도착하는
                    // 원래 방식(2.0.4)으로 복원했다. 뮤즈 앱 공유 수신
                    // 문제는 뮤즈 쪽 문제로 확정, 로그 수신 정본은
                    // 텔레그램 봇. EXTRA_STREAM·ClipData·읽기 권한·
                    // 텔레그램 명시 권한은 그대로.
                    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    Intent telegram = new Intent(send)
                            .setPackage("org.telegram.messenger");
                    Intent chooser = Intent.createChooser(send,
                            getString(R.string.share_chooser_title));
                    chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS,
                            new Intent[]{telegram});
                    chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    // v2.0.4 수정: EXTRA_INITIAL_INTENTS로 들어간 인텐트에는
                    // chooser의 FLAG_GRANT_READ_URI_PERMISSION 부여가 전파되지
                    // 않는다. 그래서 텔레그램이 FileProvider content URI를 열지
                    // 못해(권한 없음) 첨부를 조용히 버리고 텍스트만 보냈다
                    // (2.0.3 실기기 확인). 텔레그램 패키지에 읽기 권한을
                    // 명시적으로 부여해 이를 막는다.
                    try {
                        grantUriPermission("org.telegram.messenger", uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (Exception ignored) {
                        // 텔레그램 미설치 등 — 공유 시트 자체는 계속 띄운다.
                    }
                    startActivity(chooser);
                } catch (Exception e) {
                    state.appendError(getString(R.string.err_share_log), e);
                    refresh();
                }
    }

    /** v2.3.5 (보드 136행): 이메일로 로그 파일 첨부 전송. */
    private void emailLogFile(File shareFile) {
        try {
            Uri uri = FileProvider.getUriForFile(
                    this, "com.jaewon.foldersync.fileprovider", shareFile);
            Intent email = new Intent(Intent.ACTION_SEND);
            email.setType("message/rfc822");
            email.putExtra(Intent.EXTRA_STREAM, uri);
            email.setClipData(ClipData.newRawUri(null, uri));
            email.putExtra(Intent.EXTRA_SUBJECT,
                    getString(R.string.share_subject));
            email.putExtra(Intent.EXTRA_TEXT,
                    getString(R.string.share_text, shareFile.getName()));
            email.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser = Intent.createChooser(email,
                    getString(R.string.btn_email_log));
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(chooser);
        } catch (Exception e) {
            try {
                Intent fallback = new Intent(Intent.ACTION_SENDTO,
                        Uri.parse("mailto:"));
                fallback.putExtra(Intent.EXTRA_SUBJECT,
                        getString(R.string.share_subject));
                fallback.putExtra(Intent.EXTRA_TEXT,
                        getString(R.string.share_text, shareFile.getName()));
                startActivity(fallback);
            } catch (Exception e2) {
                state.appendError(getString(R.string.err_share_log), e2);
                refresh();
            }
        }
    }

    // ---------------- v2.3.0: UpdateChecker (launch 24h + manual) ----------------

    private int versionCode() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    private void checkForUpdates(boolean manual) {
        UpdateChecker.Callback cb = (decision, error) -> runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            if (error != null) {
                if (manual) {
                    Toast.makeText(this, getString(R.string.update_check_failed), Toast.LENGTH_SHORT).show();
                }
                return;
            }
            if (decision == null || !decision.shouldShow) {
                if (manual) {
                    Toast.makeText(this, getString(R.string.update_up_to_date), Toast.LENGTH_SHORT).show();
                }
                return;
            }
            boolean isKo = Lang.MODE_KO.equals(state.langMode())
                    || (Lang.MODE_SYSTEM.equals(state.langMode())
                    && java.util.Locale.getDefault().getLanguage().startsWith("ko"));
            String title = getString(decision.isUrgent()
                    ? R.string.update_dialog_title_urgent
                    : R.string.update_dialog_title_normal);
            StringBuilder msg = new StringBuilder();
            String t = decision.title(isKo);
            if (!t.isEmpty()) msg.append(t).append("\n\n");
            String sm = decision.summary(isKo);
            if (!sm.isEmpty()) msg.append(sm);
            if (decision.escalatedToUrgent) {
                msg.append("\n\n").append(getString(R.string.update_urgent_note));
            }
            showReleaseBanner(decision, title, msg.toString());
        });

        if (manual) {
            UpdateChecker.checkNow(this, UpdateChecker.FOLDERSYNC_MANIFEST_URL,
                    UpdateChecker.PLATFORM_ANDROID, versionName(), versionCode(), cb);
        } else {
            UpdateChecker.checkOnLaunchIfDue(this, UpdateChecker.FOLDERSYNC_MANIFEST_URL,
                    UpdateChecker.PLATFORM_ANDROID, versionName(), versionCode(), cb);
        }
    }

    private void hideReleaseBanner() {
        if (releaseBanner != null) {
            releaseBanner.setVisibility(View.GONE);
            releaseBanner.removeAllViews();
        }
    }

    private void showReleaseBanner(UpdateManifest.UpdateDecision decision,
                                   String headerLabel, String bodyText) {
        if (releaseBanner == null) return;
        releaseBanner.removeAllViews();
        boolean urgent = decision.isUrgent();

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(urgent ? 0xFFFDF2F2 : 0xFFF2EEFA);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), urgent ? 0xFFC62828 : PRIMARY);
        releaseBanner.setBackground(bg);
        releaseBanner.setPadding(dp(14), dp(12), dp(14), dp(12));

        TextView titleView = new TextView(this);
        titleView.setText(headerLabel);
        titleView.setTextSize(13);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setTextColor(urgent ? 0xFFB71C1C : DEEP);
        releaseBanner.addView(titleView);

        TextView bodyView = new TextView(this);
        bodyView.setText(bodyText);
        bodyView.setTextSize(12.5f);
        bodyView.setTextColor(0xFF2B2438);
        bodyView.setPadding(0, dp(4), 0, dp(8));
        releaseBanner.addView(bodyView);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.END);

        if (decision.isNotice()) {
            String noticeLink = !decision.notesUrl.isEmpty()
                    ? decision.notesUrl : decision.downloadUrl;
            if (!noticeLink.isEmpty()) {
                btnRow.addView(bannerButton(getString(R.string.update_btn_view_notice),
                        urgent ? 0xFFB71C1C : PRIMARY, true, v -> {
                            UpdateChecker.markSeen(this, decision.noticeId, decision.platformBuild);
                            hideReleaseBanner();
                            openUrl(noticeLink);
                        }));
            }
        } else {
            if (!decision.downloadUrl.isEmpty()) {
                btnRow.addView(bannerButton(getString(R.string.update_btn_update_now),
                        urgent ? 0xFFB71C1C : PRIMARY, true, v -> {
                            UpdateChecker.markSeen(this, decision.noticeId, decision.platformBuild);
                            hideReleaseBanner();
                            openUrl(decision.downloadUrl);
                        }));
            }
            if (!decision.notesUrl.isEmpty()) {
                btnRow.addView(bannerButton(getString(R.string.update_btn_changelog),
                        urgent ? 0xFFB71C1C : DEEP, false, v -> openUrl(decision.notesUrl)));
            }
        }

        btnRow.addView(bannerButton(getString(R.string.update_btn_dismiss),
                0xFF5A5268, false, v -> {
                    UpdateChecker.markSeen(this, decision.noticeId, decision.platformBuild);
                    hideReleaseBanner();
                }));

        releaseBanner.addView(btnRow);
        releaseBanner.setVisibility(View.VISIBLE);
    }

    private TextView bannerButton(String label, int color, boolean filled,
                                  View.OnClickListener onClick) {
        TextView btn = new TextView(this);
        btn.setText(label);
        btn.setTextSize(12);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setPadding(dp(10), dp(6), dp(10), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(8));
        if (filled) {
            bg.setColor(color);
            btn.setTextColor(Color.WHITE);
        } else {
            bg.setColor(Color.TRANSPARENT);
            bg.setStroke(dp(1), color);
            btn.setTextColor(color);
        }
        btn.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(6), 0, 0, 0);
        btn.setLayoutParams(lp);
        btn.setOnClickListener(onClick);
        return btn;
    }
}
