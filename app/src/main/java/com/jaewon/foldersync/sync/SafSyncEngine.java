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
 * compared with the phone original. That is an end-to-end check of
 * the bytes the provider accepted — the same guarantee the REST
 * path got from Drive's server-reported md5Checksum. The ledger
 * guard on later passes re-checks existence + size (the content was
 * MD5-verified when the row was recorded), so read-back cost is
 * paid only for new uploads and name collisions.
 */
public final class SafSyncEngine {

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

    public Summary runOnce(SafDriveTree dest, Uri treeUri, Logger logger)
            throws Exception {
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

        // Guard 1: the ledger says this exact content was verified at
        // the destination before. In SAF mode the recorded "drive id"
        // is the destination document Uri. (Rows written by the REST
        // engine hold Drive file ids; they simply miss here and the
        // name guard below re-verifies and re-records them.)
        String recorded = ledger.findVerifiedDriveId(docUriStr, size, md5);
        if (recorded != null) {
            SafDriveTree.Child still = dest.stat(Uri.parse(recorded));
            if (still != null && !still.isDir() && still.size == size) {
                logger.log(Lang.get(R.string.log_already_synced, name));
                deleteLocal(docUri, name, logger);
                s.alreadySynced++;
                return;
            }
            // The destination copy vanished; fall through and upload again.
        }

        // Guard 2: destination-side lookup by name; a same-name file
        // only counts when its bytes read back with the same MD5.
        for (SafDriveTree.Child f : dest.findFilesByName(name)) {
            if (f.size == size && md5.equals(md5Of(dest, f.docUri))) {
                ledger.record(docUriStr, name, size, md5, f.docUri.toString());
                logger.log(Lang.get(R.string.log_already_synced, name));
                deleteLocal(docUri, name, logger);
                s.alreadySynced++;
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
        ledger.record(docUriStr, name, size, md5, created.toString());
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
