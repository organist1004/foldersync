package com.jaewon.foldersync.sync;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import com.jaewon.foldersync.R;

import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.List;

/**
 * v2.1: one 보내기 pass (phone → Drive) whose destination is a Drive
 * folder picked with the system picker, written through
 * DocumentsContract instead of the Drive REST API. The mirror of
 * {@link SyncEngine}; the REST engine stays in place until this one
 * is verified on a real device.
 *
 * The core contract is unchanged and enforced exactly as before:
 *  1. A phone file is deleted only after its content is confirmed
 *     at the destination with identical size and MD5.
 *  2. Nothing is uploaded twice: the local ledger and a
 *     destination-side name+MD5 lookup both guard every upload.
 *  3. Any failure leaves the phone file untouched and is logged.
 *
 * How MD5 verification works without the REST API: DocumentsContract
 * metadata carries no checksum, so after writing, the file is read
 * back through the provider and its MD5 is computed locally and
 * compared with the phone original.
 *
 * v2.2.12 — why that alone is no longer enough to delete: a provider
 * (the Drive app) can satisfy the read-back from bytes it still
 * holds locally and has NOT committed to the server. On 2026-12-20
 * exactly that happened on a real device: the log said "Uploaded",
 * the phone original was deleted, and the file never existed on
 * Drive. So an upload (or a destination-side name match) now only
 * records a PENDING ledger row and leaves the phone original in
 * place. A later pass re-queries the destination, re-checks size
 * AND MD5 by read-back, and only then promotes the row to verified
 * and deletes the phone original. The verified-ledger guard (Guard
 * 1) still re-checks existence + size on every pass, so a promoted
 * row whose destination copy later vanishes falls back to a fresh
 * upload instead of a blind delete.
 */
@Deprecated
public final class SafSyncEngine {

    /** v2.2.17 Stage 1 emergency lock: never delete phone originals. */
    public static final boolean PRESERVE_LOCAL_ONLY = false;

    public interface Logger {
        void log(String line);
    }

    private final Context context;
    private final Ledger ledger;

    public SafSyncEngine(Context context) {
        this.context = context.getApplicationContext();
        this.ledger = new Ledger(context);
    }

    public static final class Summary {
        public int uploaded;
        public int alreadySynced;
        public int failed;
        public int seen;
        public int skipped;
    }

    /** @deprecated v2.3.1: 보내기(Upload)는 SyncEngine REST 경로로 단일화되어 실행이 차단됩니다. */
    @Deprecated
    public Summary runOnce(SafDriveTree dest, Uri treeUri, Logger logger)
            throws Exception {
        Summary s = new Summary();
        if (logger != null) {
            logger.log(Lang.get(R.string.log_saf_send_disabled));
        }
        if (true) return s;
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
                // Same pending/trashed guard as SyncEngine (v1.8).
                if (name != null && name.startsWith(".pending-")) {
                    s.skipped++;
                    continue;
                }
                s.seen++;
                Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
                try {
                    processOne(dest, docUri, name, size, mime, s, logger);
                } catch (Exception e) {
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

    private void processOne(SafDriveTree dest, Uri docUri, String name,
                            long size, String mime,
                            Summary s, Logger logger) throws Exception {
        String docUriStr = docUri.toString();
        String md5 = md5Of(docUri);

        // Guard 0 (v2.2.12): an earlier pass uploaded this content
        // and its read-back matched, but the phone original was
        // deliberately kept — the read-back may have been served
        // from the provider's local, not-yet-committed bytes. Only
        // this fresh re-check in a later pass (existence + size +
        // MD5 read-back) promotes the row to verified and lets the
        // original be deleted.
        String pending = ledger.findPendingDriveId(docUriStr, size, md5);
        if (pending != null) {
            long uploadedAt = ledger.getUploadedAt(docUriStr, size, md5, Ledger.STATE_PENDING);
            if (!UploadSafetyPolicy.isCooldownSatisfied(
                    uploadedAt, System.currentTimeMillis(),
                    UploadSafetyPolicy.DEFAULT_CONFIRM_COOLDOWN_MS)) {
                logger.log(Lang.get(R.string.log_confirm_cooldown_wait, name));
                s.alreadySynced++;
                return;
            }
            Uri pendingUri = Uri.parse(pending);
            SafDriveTree.Child pendingStat = dest.stat(pendingUri);
            if (pendingStat != null && !pendingStat.isDir()
                    && pendingStat.size == size
                    && md5.equals(md5Of(dest, pendingUri))) {
                ledger.markVerified(docUriStr, size, md5);
                logger.log(Lang.get(R.string.log_confirmed_synced, name));
                deleteLocal(docUri, name, logger);
                s.alreadySynced++;
                return;
            }
            if (pendingStat != null) {
                // The destination copy exists but no longer matches
                // this content. Keep the phone original and the
                // pending row; a later pass retries the confirmation.
                s.failed++;
                logger.log(Lang.get(R.string.log_confirm_failed_kept, name));
                return;
            }
            // The destination copy is gone entirely (never
            // committed): drop the stale pending row and fall through
            // to the guards / a fresh upload.
            ledger.remove(docUriStr, size, md5);
        }

        // Guard 1: the ledger says this exact content was verified at
        // the destination before. In SAF mode the recorded "drive id"
        // is the destination document Uri. (Rows written by the REST
        // engine hold Drive file ids; they simply miss here and the
        // name guard below re-verifies and re-records them.)
        String recorded = ledger.findVerifiedDriveId(docUriStr, size, md5);
        if (recorded != null) {
            Uri recordedUri = Uri.parse(recorded);
            SafDriveTree.Child still = dest.stat(recordedUri);
            if (still != null && !still.isDir() && still.size == size
                    && md5.equals(md5Of(dest, recordedUri))) {
                logger.log(Lang.get(R.string.log_already_synced, name));
                deleteLocal(docUri, name, logger);
                s.alreadySynced++;
                return;
            }
            // The destination copy vanished; fall through and upload again.
        }

        // Guard 2: destination-side lookup by name; a same-name file
        // only counts when its bytes read back with the same MD5.
        // v2.2.12: a match here is recorded as PENDING, not verified
        // — the read-back can come from provider-local bytes, so the
        // phone original is deleted only when Guard 0 re-confirms
        // the copy in a later pass.
        for (SafDriveTree.Child f : dest.findFilesByName(name)) {
            if (f.size == size && md5.equals(md5Of(dest, f.docUri))) {
                ledger.recordPending(docUriStr, name, size, md5, f.docUri.toString());
                logger.log(Lang.get(R.string.log_found_pending_confirm, name));
                return;
            }
        }

        // Upload: create at the destination, stream the bytes, then
        // verify by reading the created file back (size + MD5).
        Uri created = dest.createFile(name,
                mime != null ? mime : "application/octet-stream");
        SafDriveTree.Child createdStat = dest.stat(created);
        if (createdStat == null || !name.equals(createdStat.name)) {
            // Providers may rename on collision; a renamed copy is
            // not the file the contract verified — remove it and
            // leave the phone original untouched.
            try { dest.delete(created); } catch (Exception ignored) {}
            s.failed++;
            logger.log(Lang.get(R.string.log_verify_failed_renamed, name));
            return;
        }
        long written = 0;
        boolean streamCompleted = false;
        try {
            try (InputStream in = context.getContentResolver().openInputStream(docUri);
                 OutputStream out = dest.openOutput(created)) {
                if (in == null) throw new IllegalStateException(Lang.get(R.string.err_cannot_open_file));
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    written += n;
                }
                out.flush();
            }
            streamCompleted = true;
        } catch (Throwable t) {
            if (!streamCompleted) {
                // Only remove the incomplete file just created in this upload attempt.
                try { dest.delete(created); } catch (Exception ignored) {}
            }
            if (t instanceof Exception) throw (Exception) t;
            throw new RuntimeException(t);
        }
        String[] back = md5AndSize(dest, created);
        long backSize = Long.parseLong(back[1]);
        if (written != size || backSize != size || !md5.equals(back[0])) {
            // Our own just-created, unverified copy: remove it so a
            // corrupt duplicate cannot shadow the next pass's lookup.
            try { dest.delete(created); } catch (Exception ignored) {}
            s.failed++;
            logger.log(Lang.get(R.string.log_verify_failed_kept, name));
            return;
        }
        // v2.2.12: the read-back above proves the provider accepted
        // the bytes, not that they reached the server. Record the
        // upload as PENDING and keep the phone original; Guard 0 of
        // a later pass re-confirms the copy at the destination and
        // only then deletes the original.
        ledger.recordPending(docUriStr, name, size, md5, created.toString());
        s.uploaded++;
        logger.log(Lang.get(R.string.log_uploaded_pending_confirm, name));
    }

    private void deleteLocal(Uri docUri, String name, Logger logger) {
        if (PRESERVE_LOCAL_ONLY) {
            logger.log(Lang.get(R.string.log_preserve_local_kept, name));
            return;
        }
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
        return md5AndSize(docUri)[0];
    }

    private String md5Of(SafDriveTree dest, Uri docUri) throws Exception {
        return md5AndSize(dest, docUri)[0];
    }

    /** Returns {md5hex, byteCount} for a phone-tree document. */
    private String[] md5AndSize(Uri docUri) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        long total = 0;
        try (InputStream in = context.getContentResolver().openInputStream(docUri)) {
            if (in == null) throw new IllegalStateException(Lang.get(R.string.err_cannot_open_file));
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
                total += n;
            }
        }
        return new String[]{hex(md.digest()), Long.toString(total)};
    }

    /** Returns {md5hex, byteCount} for a destination document. */
    private String[] md5AndSize(SafDriveTree dest, Uri docUri) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        long total = 0;
        try (InputStream in = dest.openInput(docUri)) {
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
                total += n;
            }
        }
        return new String[]{hex(md.digest()), Long.toString(total)};
    }

    private static String hex(byte[] digest) {
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    /** Same pending/trashed detection as SyncEngine (v1.8). */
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
        String m = AppState.describe(e);
        return m.length() > 240 ? m.substring(0, 240) : m;
    }
}
