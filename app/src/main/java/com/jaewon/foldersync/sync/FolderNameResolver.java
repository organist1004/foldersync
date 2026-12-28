package com.jaewon.foldersync.sync;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import com.jaewon.foldersync.R;
import com.jaewon.foldersync.drive.DriveClient;

/**
 * v2.2.16: live folder display-name resolver (Board Row 104).
 *
 * Never trusts a selection-time cached label as authoritative:
 *  - Local SAF folders (ACTION_OPEN_DOCUMENT_TREE) are re-queried via
 *    DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId).
 *  - SAF Drive trees are re-queried via SafDriveTree.rootName() with
 *    ProviderIo timeout protection.
 *  - REST Drive folders are re-queried via DriveClient.getFileMeta()
 *    (files.get?fields=id,name,trashed).
 *
 * On transient failure (offline, timeout, missing token), falls back
 * to the last verified name and marks Status.STALE_FALLBACK so the UI
 * stays honest. When Drive reports trashed=true or HTTP 404 (or a SAF
 * root cursor is empty), marks Status.TRASHED or Status.NOT_FOUND.
 */
public final class FolderNameResolver {

    public enum Status {
        UNSET,
        LIVE,
        STALE_FALLBACK,
        TRASHED,
        NOT_FOUND
    }

    public static final class Resolved {
        public final String name;
        public final Status status;

        public Resolved(String name, Status status) {
            this.name = name;
            this.status = status;
        }

        public boolean isLive() {
            return status == Status.LIVE && name != null && !name.isEmpty();
        }
    }

    /** Short timeout for UI-driven folder name queries so onResume
     *  never stalls behind a slow provider. */
    private static final long NAME_QUERY_TIMEOUT_MS = 8_000L;

    private FolderNameResolver() {}

    /** Resolve a local SAF tree URI's current display name. */
    public static Resolved resolveLocalTree(Context context, String treeUriStr,
                                            String fallbackLabel) {
        if (treeUriStr == null || treeUriStr.isEmpty()) {
            return new Resolved(null, Status.UNSET);
        }
        return resolveSafUri(context, treeUriStr, fallbackLabel, "localTreeName");
    }

    /** Resolve a SAF Google Drive tree URI's current display name. */
    public static Resolved resolveSafDriveTree(Context context, String treeUriStr,
                                               String fallbackLabel) {
        if (treeUriStr == null || treeUriStr.isEmpty()) {
            return new Resolved(null, Status.UNSET);
        }
        return resolveSafUri(context, treeUriStr, fallbackLabel, "driveTreeName");
    }

    private static Resolved resolveSafUri(Context context, String treeUriStr,
                                          String fallbackLabel, String what) {
        try {
            Uri treeUri = Uri.parse(treeUriStr);
            String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
            Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId);
            String[] result = ProviderIo.withTimeout(what, NAME_QUERY_TIMEOUT_MS, () -> {
                try (Cursor c = context.getContentResolver().query(
                        docUri,
                        new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                        null, null, null)) {
                    if (c == null) return new String[]{"MISSING", null};
                    if (!c.moveToFirst()) return new String[]{"MISSING", null};
                    return new String[]{"OK", c.getString(0)};
                }
            });
            if ("MISSING".equals(result[0])) {
                return new Resolved(fallbackLabel, Status.NOT_FOUND);
            }
            String live = result[1];
            if (live != null && !live.isEmpty()) {
                return new Resolved(live, Status.LIVE);
            }
            return new Resolved(fallbackLabel, Status.STALE_FALLBACK);
        } catch (Exception e) {
            return new Resolved(fallbackLabel, Status.STALE_FALLBACK);
        }
    }

    /**
     * Resolve a REST Drive folder's current name and trashed status
     * via GET /drive/v3/files/{folderId}?fields=id,name,trashed.
     *
     * Propagates AuthExpiredException so callers can drop a dead token
     * cleanly. Non-auth transient errors fall back to the last verified
     * name with Status.STALE_FALLBACK.
     */
    public static Resolved resolveRestDriveFolder(DriveClient drive,
                                                  String folderId,
                                                  String fallbackName)
            throws DriveClient.AuthExpiredException {
        if (folderId == null || folderId.isEmpty()) {
            return new Resolved(null, Status.UNSET);
        }
        if (drive == null) {
            return new Resolved(fallbackName, Status.STALE_FALLBACK);
        }
        try {
            DriveClient.DriveFile meta = drive.getFileMeta(folderId);
            if (meta == null) {
                return new Resolved(fallbackName, Status.NOT_FOUND);
            }
            String live = (meta.name != null && !meta.name.isEmpty())
                    ? meta.name : fallbackName;
            if (meta.trashed) {
                return new Resolved(live, Status.TRASHED);
            }
            if (meta.name != null && !meta.name.isEmpty()) {
                return new Resolved(meta.name, Status.LIVE);
            }
            return new Resolved(fallbackName, Status.STALE_FALLBACK);
        } catch (DriveClient.AuthExpiredException e) {
            throw e;
        } catch (Exception e) {
            return new Resolved(fallbackName, Status.STALE_FALLBACK);
        }
    }

    /** Format a resolved folder name for status-card display. */
    public static String format(Context context, Resolved r, String fallbackLabel) {
        String notSelected = context.getString(R.string.status_not_selected);
        if (r == null) {
            return fallbackLabel == null || fallbackLabel.isEmpty()
                    ? notSelected : fallbackLabel;
        }
        if (r.status == Status.UNSET) return notSelected;
        String display = (r.name != null && !r.name.isEmpty())
                ? r.name
                : (fallbackLabel != null && !fallbackLabel.isEmpty()
                        ? fallbackLabel : context.getString(R.string.status_folder_unknown));
        switch (r.status) {
            case TRASHED:
                return context.getString(R.string.status_folder_trashed, display);
            case NOT_FOUND:
                return context.getString(R.string.status_folder_missing, display);
            case STALE_FALLBACK:
                return context.getString(R.string.status_folder_cached, display);
            case LIVE:
            default:
                return display;
        }
    }
}
