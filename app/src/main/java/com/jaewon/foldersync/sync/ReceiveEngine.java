package com.jaewon.foldersync.sync;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.webkit.MimeTypeMap;

import com.jaewon.foldersync.R;
import com.jaewon.foldersync.drive.DriveClient;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * v2.0: one receive pass (Drive → phone), the mirror of SyncEngine.
 *
 * Rules (2026-12-12 확정):
 *  1. Files arrive from the Drive folder the user picked in the
 *     받기 탭 (v2.0.1 — no fixed folder name; the selection is
 *     stored in AppState and passed in as a folder id). The user
 *     picks the phone folder too.
 *  2. After a verified download (size, plus MD5 when Drive reports
 *     one) this device leaves a receipt tag — its install ID — in a
 *     small tag file kept in {@link #RECEIPTS_FOLDER_NAME}.
 *  3. A Drive file is deleted only when tags from N distinct devices
 *     (the user-declared device count) are present.
 *  4. Retention (changed in v2.2.9): up to 2.2.8 a file older than
 *     {@link #RETENTION_DAYS} days was deleted from Drive regardless
 *     of tags. Removed: a file that has not been verifiably received
 *     by every declared device must never be a cleanup target, no
 *     matter how old it is — an old, incompletely received file is
 *     logged as held and kept. Rule 3 is the only deletion path.
 *  5. Any failure leaves both copies untouched and is logged.
 */
public final class ReceiveEngine {

    public interface Logger {
        void log(String line);
    }

    public static final String RECEIPTS_FOLDER_NAME = ".foldersync-receipts";
    public static final int RETENTION_DAYS = 30;
    private static final long RETENTION_MS = RETENTION_DAYS * 24L * 3600L * 1000L;

    private final Context context;
    private final AppState state;

    public ReceiveEngine(Context context) {
        this.context = context.getApplicationContext();
        this.state = new AppState(context);
    }

    public static final class Summary {
        public int received;
        public int alreadyHave;
        public int cleaned;
        public int failed;
        public int seen;
    }

    public Summary runOnce(DriveClient drive, String receiveFolderId,
                           Uri treeUri, Logger logger)
            throws Exception {
        Summary s = new Summary();
        // v2.2.16: refresh live Drive folder name before pass (best-effort).
        try {
            DriveClient.DriveFile meta = drive.getFileMeta(receiveFolderId);
            if (meta != null && meta.name != null && !meta.name.isEmpty()
                    && !meta.name.equals(state.receiveDriveFolderName())) {
                state.setReceiveDriveFolderName(meta.name);
            }
        } catch (DriveClient.AuthExpiredException e) {
            throw e;
        } catch (Exception ignored) {
        }
        String receiptsId = drive.ensureFolder(RECEIPTS_FOLDER_NAME);
        int want = Math.max(1, state.deviceCount());
        String myId = state.deviceId();
        long now = System.currentTimeMillis();

        List<DriveClient.DriveFile> files = drive.listChildren(receiveFolderId);
        Map<String, LocalDoc> local = listLocal(treeUri);
        for (DriveClient.DriveFile f : files) {
            s.seen++;
            try {
                // v2.2.9: retention no longer deletes (see the
                // class doc, rule 4). Age is only remembered so the
                // incomplete-receipt branch can log the file as
                // held instead of cleaned.
                boolean pastRetention = f.createdTimeMs > 0
                        && now - f.createdTimeMs > RETENTION_MS;
                boolean downloaded = ensureLocal(drive, treeUri, local, f, s, logger);
                if (!downloaded) continue; // failure already counted/logged

                // Rule 2: leave this device's receipt tag.
                // v2.2.9: drop this device's legacy (pre-2.2.9
                // per-install UUID) line first — one physical
                // device must never count as two (see
                // AppState.deviceId).
                Set<String> tags = readTags(drive, receiptsId, f.id);
                String legacyId = state.legacyDeviceId();
                boolean legacyDropped = legacyId != null
                        && tags.remove(legacyId);
                boolean tagChanged = tags.add(myId);
                if (tagChanged || legacyDropped) {
                    writeTags(drive, receiptsId, f.id, tags);
                }
                if (tags.size() >= want) {
                    // Rule 3: every declared device has a verified copy.
                    drive.deleteFile(f.id);
                    deleteTags(drive, receiptsId, f.id);
                    s.cleaned++;
                    logger.log(Lang.get(R.string.log_received_cleaned,
                            f.name, tags.size(), want));
                } else if (pastRetention) {
                    logger.log(Lang.get(R.string.log_retention_held,
                            RETENTION_DAYS, f.name, tags.size(), want));
                } else if (tagChanged) {
                    logger.log(Lang.get(R.string.log_received,
                            f.name, tags.size(), want));
                }
            } catch (DriveClient.AuthExpiredException | java.net.UnknownHostException e) {
                // Pass-level failures: caller handles token/network.
                throw e;
            } catch (Exception e) {
                s.failed++;
                logger.log(Lang.get(R.string.log_receive_failed_hold, f.name, shortMsg(e)));
            }
        }
        return s;
    }

    /**
     * Makes sure a verified local copy exists. Returns false when the
     * file could not be obtained/verified (already counted + logged).
     */
    private boolean ensureLocal(DriveClient drive, Uri treeUri,
                                Map<String, LocalDoc> local,
                                DriveClient.DriveFile f,
                                Summary s, Logger logger) throws Exception {
        ContentResolver cr = context.getContentResolver();
        LocalDoc existing = local.get(f.name);
        if (existing != null && existing.size == f.size) {
            // Same size is not enough when Drive knows the MD5.
            if (f.md5 == null || f.md5.equals(md5Of(existing.docUri))) {
                s.alreadyHave++;
                return true;
            }
        }
        if (existing != null) {
            // Stale or corrupt copy: replace it wholesale.
            DocumentsContract.deleteDocument(cr, existing.docUri);
            local.remove(f.name);
        }
        String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
        Uri parentUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, rootDocId);
        Uri docUri = DocumentsContract.createDocument(
                cr, parentUri, mimeOf(f.name), f.name);
        if (docUri == null) throw new IllegalStateException(Lang.get(R.string.err_cannot_create_file));
        long written;
        try (OutputStream out = cr.openOutputStream(docUri, "w")) {
            if (out == null) throw new IllegalStateException(Lang.get(R.string.err_cannot_open_file));
            written = drive.downloadTo(f.id, out);
        }
        if (written != f.size) {
            DocumentsContract.deleteDocument(cr, docUri);
            s.failed++;
            logger.log(Lang.get(R.string.log_receive_size_mismatch, f.name));
            return false;
        }
        if (f.md5 != null && !f.md5.equals(md5Of(docUri))) {
            DocumentsContract.deleteDocument(cr, docUri);
            s.failed++;
            logger.log(Lang.get(R.string.log_verify_failed_deleted, f.name));
            return false;
        }
        local.put(f.name, new LocalDoc(docUri, f.size));
        s.received++;
        return true;
    }

    // ---------- receipt tags (small text files on Drive) ----------

    private Set<String> readTags(DriveClient drive, String receiptsId,
                                 String fileId) throws Exception {
        Set<String> out = new LinkedHashSet<>();
        List<DriveClient.DriveFile> found = drive.listByName(receiptsId, tagName(fileId));
        if (found.isEmpty()) return out;
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        drive.downloadTo(found.get(0).id, bos);
        for (String line : bos.toString("UTF-8").split("\n")) {
            String t = line.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private void writeTags(DriveClient drive, String receiptsId, String fileId,
                           Set<String> tags) throws Exception {
        deleteTags(drive, receiptsId, fileId);
        StringBuilder sb = new StringBuilder();
        for (String t : tags) sb.append(t).append('\n');
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        drive.upload(receiptsId, tagName(fileId), "text/plain",
                bytes.length, new ByteArrayInputStream(bytes));
    }

    private void deleteTags(DriveClient drive, String receiptsId, String fileId)
            throws Exception {
        for (DriveClient.DriveFile t : drive.listByName(receiptsId, tagName(fileId))) {
            drive.deleteFile(t.id);
        }
    }

    private static String tagName(String fileId) {
        return fileId + ".txt";
    }

    // ---------- local folder (SAF, DocumentsContract — SyncEngine와 같은 방식) ----------

    private static final class LocalDoc {
        final Uri docUri;
        final long size;
        LocalDoc(Uri docUri, long size) {
            this.docUri = docUri;
            this.size = size;
        }
    }

    private Map<String, LocalDoc> listLocal(Uri treeUri) throws Exception {
        Map<String, LocalDoc> out = new LinkedHashMap<>();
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
                if (name == null
                        || DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    continue;
                }
                out.put(name, new LocalDoc(
                        DocumentsContract.buildDocumentUriUsingTree(treeUri, docId),
                        size));
            }
        }
        return out;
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

    private static String mimeOf(String name) {
        String ext = null;
        int dot = name.lastIndexOf('.');
        if (dot > 0 && dot < name.length() - 1) {
            ext = name.substring(dot + 1).toLowerCase(java.util.Locale.US);
        }
        String mime = ext == null ? null
                : MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        return mime != null ? mime : "application/octet-stream";
    }

    private static String shortMsg(Exception e) {
        String m = AppState.describe(e);
        return m.length() > 240 ? m.substring(0, 240) : m;
    }
}
