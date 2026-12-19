package com.jaewon.foldersync.sync;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import com.jaewon.foldersync.R;
import com.jaewon.foldersync.drive.DriveClient;

import java.io.InputStream;
import java.net.UnknownHostException;
import java.security.MessageDigest;
import java.util.List;

/**
 * One sync pass over the watched folder.
 *
 * Rules (never violated):
 *  1. A phone file is deleted only after its content is confirmed on
 *     Drive with identical size and MD5.
 *  2. Nothing is uploaded twice: the local ledger and a Drive-side
 *     name+MD5 lookup both guard every upload.
 *  3. Any failure leaves the phone file untouched and is logged.
 */
public final class SyncEngine {

    public interface Logger {
        void log(String line);
    }

    private final Context context;
    private final Ledger ledger;

    public SyncEngine(Context context) {
        this.context = context.getApplicationContext();
        this.ledger = new Ledger(context);
    }

    public static final class Summary {
        public int uploaded;
        public int alreadySynced;
        public int failed;
        public int seen;
        // v1.8: pending/trashed items skipped without counting as
        // failures (see the scan loop below).
        public int skipped;
    }

    public Summary runOnce(DriveClient drive, String destFolderId,
                           Uri treeUri, Logger logger) throws Exception {
        Summary s = new Summary();
        ContentResolver cr = context.getContentResolver();
        String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, rootDocId);

        try (Cursor c = cr.query(childrenUri, new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null)) {
            if (c == null) throw new IllegalStateException(Lang.get(R.string.err_cannot_read_folder));
            while (c.moveToNext()) {
                String docId = c.getString(0);
                String name = c.getString(1);
                long size = c.isNull(2) ? -1 : c.getLong(2);
                String mime = c.getString(3);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) continue;
                // v1.8: the documents provider surfaces MediaStore
                // items that are still pending (being written) or
                // trashed under a ".pending-" display-name prefix.
                // They are not real sync targets — the trashed
                // screenshot remnant ".pending-…_Wispr Flow.jpg" was
                // retried every pass and racked up 422 consecutive
                // failures. Skip silently: a pending file reappears
                // under its real name once the write finishes.
                if (name != null && name.startsWith(".pending-")) {
                    s.skipped++;
                    continue;
                }
                s.seen++;
                Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
                try {
                    processOne(drive, destFolderId, docUri, name, size, mime,
                            s, logger);
                } catch (DriveClient.AuthExpiredException e) {
                    // v1.4: auth failures (401 / auth-related 403) are
                    // pass-level, not per-file: propagate so the caller
                    // drops the cached token instead of retrying it for
                    // every remaining file. No file was deleted.
                    throw e;
                } catch (UnknownHostException e) {
                    // v1.5: DNS/connectivity is down — every remaining
                    // file would fail the same way. Propagate like an
                    // auth failure so the caller classifies the whole
                    // pass as ONE transient outage (logged once, with
                    // backoff) instead of one error line per file.
                    // HttpURLConnection throws this unwrapped, so a
                    // direct catch is exact. No file was deleted.
                    throw e;
                } catch (Exception e) {
                    // v1.8: an item that turns out to be pending or
                    // trashed in MediaStore (IS_PENDING / IS_TRASHED)
                    // without the ".pending-" name prefix cannot be
                    // opened by anyone but its owner — Android throws
                    // IllegalStateException("Only owner is able to
                    // interact with pending/trashed item …"). That is
                    // not a sync failure: count it as skipped so the
                    // consecutive-failure counter (and its alert)
                    // never rises for a file that is simply gone.
                    if (isPendingOrTrashed(e)) {
                        s.skipped++;
                        logger.log(Lang.get(R.string.log_skipped_pending, name));
                        continue;
                    }
                    s.failed++;
                    logger.log(Lang.get(R.string.log_failed_hold, name, shortMsg(e)));
                }
            }
        }
        return s;
    }

    private void processOne(DriveClient drive, String destFolderId, Uri docUri,
                            String name, long size, String mime,
                            Summary s, Logger logger) throws Exception {
        String docUriStr = docUri.toString();
        String md5 = md5Of(docUri);

        // Guard 1: local ledger says this exact content was verified before.
        String ledgerDriveId = ledger.findVerifiedDriveId(docUriStr, size, md5);
        if (ledgerDriveId != null) {
            DriveClient.DriveFile still = drive.getFile(ledgerDriveId);
            if (still != null && md5.equals(still.md5) && still.size == size) {
                logger.log(Lang.get(R.string.log_already_synced, name));
                deleteLocal(docUri, name, logger);
                s.alreadySynced++;
                return;
            }
            // The Drive copy vanished; fall through and upload again.
        }

        // Guard 2: Drive-side lookup by name inside the destination folder.
        List<DriveClient.DriveFile> sameName = drive.listByName(destFolderId, name);
        for (DriveClient.DriveFile f : sameName) {
            if (md5.equals(f.md5) && f.size == size) {
                ledger.record(docUriStr, name, size, md5, f.id);
                logger.log(Lang.get(R.string.log_already_synced, name));
                deleteLocal(docUri, name, logger);
                s.alreadySynced++;
                return;
            }
        }

        // Upload, then verify Drive's own MD5 before deleting anything.
        String newId;
        ContentResolver cr = context.getContentResolver();
        try (InputStream in = cr.openInputStream(docUri)) {
            if (in == null) throw new IllegalStateException(Lang.get(R.string.err_cannot_open_file));
            newId = drive.upload(destFolderId, name,
                    mime != null ? mime : "application/octet-stream", size, in);
        }
        DriveClient.DriveFile meta = drive.getFile(newId);
        if (meta == null || !md5.equals(meta.md5) || meta.size != size) {
            s.failed++;
            logger.log(Lang.get(R.string.log_verify_failed_kept, name));
            return;
        }
        ledger.record(docUriStr, name, size, md5, newId);
        s.uploaded++;
        logger.log(Lang.get(R.string.log_uploaded, name));
        deleteLocal(docUri, name, logger);
    }

    private void deleteLocal(Uri docUri, String name, Logger logger) {
        try {
            if (DocumentsContract.deleteDocument(
                    context.getContentResolver(), docUri)) {
                logger.log(Lang.get(R.string.log_deleted_from_phone, name));
            } else {
                logger.log(Lang.get(R.string.log_delete_failed_kept, name));
            }
        } catch (Exception e) {
            logger.log(Lang.get(R.string.log_delete_failed_kept_detail, name, shortMsg(e)));
        }
    }

    private String md5Of(Uri docUri) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        try (InputStream in = context.getContentResolver().openInputStream(docUri)) {
            if (in == null) throw new IllegalStateException(Lang.get(R.string.err_cannot_open_file));
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
        }
        byte[] digest = md.digest();
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    /**
     * v1.8: true when the failure chain is Android's refusal to open a
     * MediaStore item that is pending or trashed and owned by another
     * app ("Only owner is able to interact with pending/trashed
     * item"). Walks the cause chain like AppState.describe does.
     */
    private static boolean isPendingOrTrashed(Throwable e) {
        int guard = 0;
        for (Throwable t = e; t != null && guard++ < 10; t = t.getCause()) {
            String m = t.getMessage();
            if (m != null) {
                String low = m.toLowerCase(java.util.Locale.US);
                if (low.contains("pending/trashed")
                        || low.contains("only owner is able to interact")) {
                    return true;
                }
            }
            if (t.getCause() == t) break;
        }
        return false;
    }

    private static String shortMsg(Exception e) {
        // v1.4: reuse AppState.describe so per-file failures also carry
        // class + root cause instead of a bare (possibly null) message.
        String m = AppState.describe(e);
        return m.length() > 240 ? m.substring(0, 240) : m;
    }
}
