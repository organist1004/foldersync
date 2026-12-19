package com.jaewon.foldersync.sync;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import com.jaewon.foldersync.R;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * v2.1: a Drive folder the user picked with the system document
 * picker (ACTION_OPEN_DOCUMENT_TREE), accessed purely through
 * DocumentsContract.
 *
 * Why this exists: the REST path runs on the drive.file scope, whose
 * visibility is per-file and limited to files this app created —
 * files the user drops into the same Drive folder from a Mac or the
 * web never appear in REST listings, so 받기 silently saw an empty
 * folder (confirmed on a real device, 2026-12-16). A tree granted
 * through the system picker is mediated by the provider (Google
 * Drive's DocumentsProvider included), so EVERY file in the picked
 * folder is visible and writable regardless of who created it, and
 * no OAuth token or scope is involved at all.
 *
 * Only root-level children are handled, mirroring the REST engines'
 * flat-folder model.
 */
public final class SafDriveTree {

    public static final class Child {
        public final Uri docUri;
        public final String docId;
        public final String name;
        public final String mime;
        /** -1 when the provider does not report a size. */
        public final long size;
        /** COLUMN_LAST_MODIFIED, 0 when the provider does not report it. */
        public final long lastModifiedMs;

        Child(Uri docUri, String docId, String name, String mime,
              long size, long lastModifiedMs) {
            this.docUri = docUri;
            this.docId = docId;
            this.name = name;
            this.mime = mime;
            this.size = size;
            this.lastModifiedMs = lastModifiedMs;
        }

        public boolean isDir() {
            return DocumentsContract.Document.MIME_TYPE_DIR.equals(mime);
        }
    }

    private static final String[] PROJECTION = {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
    };

    private final Context context;
    private final Uri treeUri;
    private final String rootDocId;

    public SafDriveTree(Context context, Uri treeUri) {
        this.context = context.getApplicationContext();
        this.treeUri = treeUri;
        this.rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
    }

    public Uri treeUri() { return treeUri; }

    /**
     * v2.2: the root folder's display name, or null when the
     * provider does not answer. This is the one folder identity
     * every device observes identically (tree URIs and docIds are
     * provider-local), so the API receipt tags scope their key
     * with it — see ApiTagStore.
     */
    public String rootName() {
        Uri rootUri = DocumentsContract.buildDocumentUriUsingTree(
                treeUri, rootDocId);
        try (Cursor c = cr().query(rootUri,
                new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {
        }
        return null;
    }

    public String rootDocId() { return rootDocId; }

    private ContentResolver cr() { return context.getContentResolver(); }

    /** All root-level children (files and directories). */
    public List<Child> listChildren() throws Exception {
        return listChildrenOf(rootDocId);
    }

    /** Children of an arbitrary directory inside this tree. */
    public List<Child> listChildrenOf(String parentDocId) throws Exception {
        List<Child> out = new ArrayList<>();
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, parentDocId);
        try (Cursor c = cr().query(childrenUri, PROJECTION, null, null, null)) {
            if (c == null) throw new IllegalStateException(Lang.get(R.string.err_cannot_read_folder));
            while (c.moveToNext()) {
                out.add(readRow(c));
            }
        }
        return out;
    }

    private Child readRow(Cursor c) {
        String docId = c.getString(0);
        return new Child(
                DocumentsContract.buildDocumentUriUsingTree(treeUri, docId),
                docId,
                c.getString(1),
                c.getString(2),
                c.isNull(3) ? -1 : c.getLong(3),
                c.isNull(4) ? 0 : c.getLong(4));
    }

    /** Root-level non-directory children with this exact name. */
    public List<Child> findFilesByName(String name) throws Exception {
        List<Child> out = new ArrayList<>();
        for (Child ch : listChildren()) {
            if (!ch.isDir() && name.equals(ch.name)) out.add(ch);
        }
        return out;
    }

    /** Root-level directory child with this exact name, or null. */
    public Child findChildDir(String name) throws Exception {
        for (Child ch : listChildren()) {
            if (ch.isDir() && name.equals(ch.name)) return ch;
        }
        return null;
    }

    /**
     * ALL root-level directory children with this exact name. Drive
     * allows duplicate folder names, and two devices that each
     * created the folder before the other's copy appeared in a
     * listing end up with two distinct folders of the same name —
     * callers that keep shared state in such a folder (receipt tags)
     * must read across every copy, not just the first match.
     */
    public List<Child> findChildDirs(String name) throws Exception {
        List<Child> out = new ArrayList<>();
        for (Child ch : listChildren()) {
            if (ch.isDir() && name.equals(ch.name)) out.add(ch);
        }
        return out;
    }

    /** Find-or-create a root-level directory; returns its Child. */
    public Child ensureChildDir(String name) throws Exception {
        Child existing = findChildDir(name);
        if (existing != null) return existing;
        Uri parentUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, rootDocId);
        Uri created = DocumentsContract.createDocument(
                cr(), parentUri,
                DocumentsContract.Document.MIME_TYPE_DIR, name);
        if (created == null) {
            throw new IllegalStateException(Lang.get(R.string.err_cannot_create_folder_arg, name));
        }
        Child stat = stat(created);
        if (stat == null) {
            throw new IllegalStateException(Lang.get(R.string.err_cannot_verify_created_folder, name));
        }
        return stat;
    }

    /** Children of a directory Child (receipts folder listing). */
    public List<Child> listChildrenOf(Child dir) throws Exception {
        return listChildrenOf(dir.docId);
    }

    /** Create a file directly under a directory Child. */
    public Uri createFileIn(Child dir, String name, String mime)
            throws Exception {
        Uri parentUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, dir.docId);
        Uri created = DocumentsContract.createDocument(
                cr(), parentUri, mime, name);
        if (created == null) {
            throw new IllegalStateException(Lang.get(R.string.err_cannot_create_file_arg, name));
        }
        return created;
    }

    /** Create a root-level file; returns its document Uri. */
    public Uri createFile(String name, String mime) throws Exception {
        Uri parentUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, rootDocId);
        Uri created = DocumentsContract.createDocument(
                cr(), parentUri, mime, name);
        if (created == null) {
            throw new IllegalStateException(Lang.get(R.string.err_cannot_create_file_arg, name));
        }
        return created;
    }

    /** Metadata for one document, or null when it no longer exists. */
    public Child stat(Uri docUri) {
        try (Cursor c = cr().query(docUri, PROJECTION, null, null, null)) {
            if (c == null || !c.moveToFirst()) return null;
            return readRow(c);
        } catch (Exception e) {
            return null;
        }
    }

    public boolean delete(Uri docUri) throws Exception {
        return DocumentsContract.deleteDocument(cr(), docUri);
    }

    public InputStream openInput(Uri docUri) throws Exception {
        InputStream in = cr().openInputStream(docUri);
        if (in == null) throw new IllegalStateException(Lang.get(R.string.err_cannot_open_file));
        return in;
    }

    public OutputStream openOutput(Uri docUri) throws Exception {
        OutputStream out = cr().openOutputStream(docUri, "w");
        if (out == null) throw new IllegalStateException(Lang.get(R.string.err_cannot_open_file));
        return out;
    }
}
