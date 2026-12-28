package com.jaewon.foldersync.sync;

/**
 * Pure-Java safety rules for upload verification, confirmation cooldowns,
 * orphan cleanup, and 2-stage quarantine deletion (v2.3.0 Stage 2).
 *
 * Kept free of Android imports so every rule can be unit-tested on a plain JVM.
 */
public final class UploadSafetyPolicy {

    /** Minimum elapsed time between upload and SAF re-confirmation (10 minutes). */
    public static final long DEFAULT_CONFIRM_COOLDOWN_MS = 10L * 60L * 1000L;

    /** Minimum quarantine retention before final permanent deletion (7 days). */
    public static final long DEFAULT_QUARANTINE_GRACE_MS = 7L * 24L * 60L * 60L * 1000L;

    private UploadSafetyPolicy() {}

    /**
     * Authoritative remote verification check against server-reported metadata.
     * Rejects trashed files, negative/zero mismatches, missing MD5, or hash mismatches.
     */
    public static boolean verifyRemoteMeta(long expectedSize, String expectedMd5,
                                           long remoteSize, String remoteMd5,
                                           boolean remoteTrashed) {
        if (remoteTrashed) return false;
        if (expectedSize < 0 || remoteSize != expectedSize) return false;
        if (expectedMd5 == null || expectedMd5.isEmpty()) return false;
        if (remoteMd5 == null || remoteMd5.isEmpty()) return false;
        return expectedMd5.equalsIgnoreCase(remoteMd5);
    }

    /**
     * True when enough time has elapsed since uploadedAtMs to run a confirmation pass.
     * Rejects missing/zero timestamps and future-skewed timestamps smaller than cooldown.
     */
    public static boolean isCooldownSatisfied(long uploadedAtMs, long nowMs, long cooldownMs) {
        if (uploadedAtMs <= 0L) return false;
        if (cooldownMs <= 0L) return true;
        return (nowMs - uploadedAtMs) >= cooldownMs;
    }

    /**
     * True when a quarantined local copy has stayed past the grace period
     * and may be permanently removed.
     */
    public static boolean isQuarantineExpired(long quarantinedAtMs, long nowMs, long graceMs) {
        if (quarantinedAtMs <= 0L) return false;
        if (graceMs <= 0L) return true;
        return (nowMs - quarantinedAtMs) >= graceMs;
    }

    /**
     * Narrow guard for auto-deleting a remote file after a failed upload:
     * only allows removal when THIS upload attempt created the file AND
     * either streaming did not complete OR server reports 0-byte / MD5 mismatch.
     */
    public static boolean canCleanupCreatedRemote(boolean createdInThisSession,
                                                  boolean streamCompleted,
                                                  long expectedSize,
                                                  long remoteSize,
                                                  String expectedMd5,
                                                  String remoteMd5) {
        if (!createdInThisSession) return false;
        if (!streamCompleted) return true;
        if (remoteSize == 0L && expectedSize > 0L) return true;
        if (remoteSize != expectedSize) return true;
        if (expectedMd5 != null && !expectedMd5.isEmpty()
                && (remoteMd5 == null || !expectedMd5.equalsIgnoreCase(remoteMd5))) {
            return true;
        }
        return false;
    }

    /**
     * True when a Ledger drive_id holds a legacy SAF document Uri
     * (e.g. "content://...") instead of a Drive REST fileId.
     */
    public static boolean isLegacySafDriveId(String driveId) {
        return driveId != null && driveId.startsWith("content://");
    }

    /**
     * True when an existing file in the new app-owned REST folder already matches
     * the local file's (size, md5), so migration should update Ledger without re-uploading.
     */
    public static boolean isMigrationMatch(long localSize, String localMd5,
                                           long remoteSize, String remoteMd5,
                                           boolean remoteTrashed) {
        return verifyRemoteMeta(localSize, localMd5, remoteSize, remoteMd5, remoteTrashed);
    }
}
