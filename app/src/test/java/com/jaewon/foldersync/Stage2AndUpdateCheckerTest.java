package com.jaewon.foldersync;

import com.jaewon.foldersync.sync.UploadSafetyPolicy;
import com.jaewon.updatechecker.UpdateManifest;

import java.time.Instant;

/**
 * Plain-JVM test suite for v2.3.0 Stage 2 safety policy and UpdateChecker v1 rules.
 * Run without JUnit: javac + java com.jaewon.foldersync.Stage2AndUpdateCheckerTest
 */
public final class Stage2AndUpdateCheckerTest {

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) {
        testUploadSafetyPolicy();
        testUpdateManifestParsingAndRules();
        testRestMigrationAndSafetyGuards();
        System.out.println("ALL Stage2AndUpdateCheckerTest PASSED");
    }

    private static void testUploadSafetyPolicy() {
        check(UploadSafetyPolicy.verifyRemoteMeta(100, "abc", 100, "ABC", false),
                "matching size+md5 non-trashed should pass");
        check(!UploadSafetyPolicy.verifyRemoteMeta(100, "abc", 0, "abc", false),
                "0-byte remote copy must fail");
        check(!UploadSafetyPolicy.verifyRemoteMeta(100, "abc", 100, "def", false),
                "md5 mismatch must fail");
        check(!UploadSafetyPolicy.verifyRemoteMeta(100, "abc", 100, "abc", true),
                "trashed remote copy must fail");

        long now = 1_000_000_000L;
        check(!UploadSafetyPolicy.isCooldownSatisfied(0L, now, 600_000L),
                "missing uploaded_at must not satisfy cooldown");
        check(!UploadSafetyPolicy.isCooldownSatisfied(now - 60_000L, now, 600_000L),
                "1 min elapsed must wait for 10 min cooldown");
        check(UploadSafetyPolicy.isCooldownSatisfied(now - 600_000L, now, 600_000L),
                "10 min elapsed must satisfy cooldown");

        long sevenDaysMs = 7L * 24L * 60L * 60L * 1000L;
        long sixDays23hMs = (6L * 24L + 23L) * 60L * 60L * 1000L;
        check(UploadSafetyPolicy.DEFAULT_QUARANTINE_GRACE_MS == sevenDaysMs,
                "default quarantine grace must be 7 days");
        check(!UploadSafetyPolicy.isQuarantineExpired(
                        now - sixDays23hMs, now, UploadSafetyPolicy.DEFAULT_QUARANTINE_GRACE_MS),
                "quarantine at 6d 23h must not purge");
        check(UploadSafetyPolicy.isQuarantineExpired(
                        now - sevenDaysMs, now, UploadSafetyPolicy.DEFAULT_QUARANTINE_GRACE_MS),
                "quarantine at 7 days may purge");

        check(!UploadSafetyPolicy.canCleanupCreatedRemote(false, false, 100, 0, "abc", null),
                "must never auto-delete file not created in this session");
        check(UploadSafetyPolicy.canCleanupCreatedRemote(true, false, 100, 0, "abc", null),
                "incomplete upload created in this session may be cleaned up");
        check(UploadSafetyPolicy.canCleanupCreatedRemote(true, true, 100, 0, "abc", "abc"),
                "0-byte remote copy created in this session may be cleaned up");
        check(!UploadSafetyPolicy.canCleanupCreatedRemote(true, true, 100, 100, "abc", "abc"),
                "verified remote copy must NOT be cleaned up");
    }

    private static void testUpdateManifestParsingAndRules() {
        String json = "{"
                + "\"notice_id\":\"2026-12-27-v2.3.0\","
                + "\"type\":\"release\","
                + "\"expires_at\":\"2027-01-31T00:00:00Z\","
                + "\"severity\":\"normal\","
                + "\"title_ko\":\"마중배웅 2.3.0\","
                + "\"title_en\":\"FolderSync 2.3.0\","
                + "\"summary_ko\":\"보안 및 업로드 검증 강화\","
                + "\"summary_en\":\"Upload verification upgrade\","
                + "\"notes_url\":\"https://organist.kr/foldersync/\","
                + "\"platforms\":{\"android\":{"
                + "\"latest_version\":\"2.3.0\","
                + "\"latest_build\":37,"
                + "\"min_safe_version\":\"2.2.17\","
                + "\"download_url\":\"https://organist.kr/downloads/foldersync.apk\","
                + "\"sha256\":\"deadbeef\""
                + "}}}";

        UpdateManifest m = UpdateManifest.parseJson(json);
        Instant beforeExpiry = Instant.parse("2026-12-28T00:00:00Z");
        Instant afterExpiry = Instant.parse("2027-02-01T00:00:00Z");

        // Normal update shown
        UpdateManifest.UpdateDecision d1 = m.evaluate("android", "2.2.17", 36, false, beforeExpiry);
        check(d1.shouldShow && !d1.isUrgent() && !d1.escalatedToUrgent, "2.2.17 should show normal update");
        check("마중배웅 2.3.0".equals(d1.title(true)), "Korean title check");
        check("FolderSync 2.3.0".equals(d1.title(false)), "English title check");

        // Rule 1: already seen suppressed
        UpdateManifest.UpdateDecision dSeen = m.evaluate("android", "2.2.17", 36, true, beforeExpiry);
        check(!dSeen.shouldShow && "already_seen".equals(dSeen.reason), "seen notice must suppress");

        // Rule 2: current >= latest suppressed immediately
        UpdateManifest.UpdateDecision dCur = m.evaluate("android", "2.3.0", 37, false, beforeExpiry);
        check(!dCur.shouldShow && "up_to_date".equals(dCur.reason), "2.3.0+37 must suppress");

        // Rule 3: expired auto-hides
        UpdateManifest.UpdateDecision dExp = m.evaluate("android", "2.2.17", 36, false, afterExpiry);
        check(!dExp.shouldShow && "expired".equals(dExp.reason), "expired notice must hide");

        // Rule 4: below min_safe_version escalates to urgent
        UpdateManifest.UpdateDecision dUrg = m.evaluate("android", "2.2.16", 35, false, beforeExpiry);
        check(dUrg.shouldShow && dUrg.isUrgent() && dUrg.escalatedToUrgent,
                "2.2.16 < min_safe_version 2.2.17 must escalate to urgent");
    }

    private static void testRestMigrationAndSafetyGuards() {
        check(UploadSafetyPolicy.isLegacySafDriveId("content://com.google.android.apps.docs/document/123"),
                "content:// drive_id must be flagged as legacy SAF");
        check(!UploadSafetyPolicy.isLegacySafDriveId("1abcDEF_driveFileId"),
                "REST fileId must not be flagged as legacy SAF");
        check(UploadSafetyPolicy.isMigrationMatch(512, "deadbeef", 512, "DEADBEEF", false),
                "matching (size, md5) non-trashed in new REST folder must skip duplicate upload");
        check(!UploadSafetyPolicy.isMigrationMatch(512, "deadbeef", 0, "deadbeef", false),
                "0-byte file in new REST folder must not satisfy migration match");
        check(!UploadSafetyPolicy.isMigrationMatch(512, "deadbeef", 512, "deadbeef", true),
                "trashed file in new REST folder must not satisfy migration match");
        check(!com.jaewon.foldersync.sync.SyncEngine.PRESERVE_LOCAL_ONLY,
                "SyncEngine.PRESERVE_LOCAL_ONLY must be false after 2026-12-28 Jaewon approval");
        check(com.jaewon.foldersync.sync.SyncEngine.ENABLE_QUARANTINE_DELETE,
                "2-stage 7-day quarantine delete must stay enabled");
        check(com.jaewon.foldersync.sync.SafSyncEngine.PRESERVE_LOCAL_ONLY,
                "Deprecated SafSyncEngine hard lock must remain true");
    }
}
