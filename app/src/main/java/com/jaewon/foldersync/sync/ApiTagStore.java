package com.jaewon.foldersync.sync;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * v2.2: the SAF receive engine's receipt-tag channel, moved from
 * SAF files inside the picked folder to the Drive REST API.
 *
 * Why: the tags themselves were never the problem — TagKeys
 * matching and the delete rule verified correct on real devices.
 * The channel was. Tags written through SAF are only visible to
 * the other phone after ITS Google Drive app syncs its provider
 * cache, which can lag indefinitely (2026-12-17: both phones had
 * tagged every file, yet each pass still read "수신 1/2" until the
 * user manually refreshed the Drive app; the next pass then
 * cleaned everything). Tag files are created by this app, so they
 * sit squarely inside the drive.file scope: the REST API reads and
 * writes them against live server state, with no provider cache
 * in between.
 *
 * Storage: an app-dedicated folder named
 * {@link ReceiveEngine#RECEIPTS_FOLDER_NAME} at the Drive root —
 * NOT inside the picked receive folder, which the user picked from
 * the web/Mac and which drive.file cannot create files in. The
 * folder is find-or-created; when two devices created it before
 * seeing each other's copy, BOTH folders are indexed and their
 * tags merged (the same multi-folder rule the SAF path applied
 * to same-named receipts folders). The REST receive engine keeps
 * its own tags in a folder of the same name; its files
 * (`<driveFileId>.txt`, plain device-id lines) never parse as
 * {@link TagKeys} format and the filename filter never selects
 * them, so the two channels share the folder without interfering.
 *
 * Tag identity stays {@link TagKeys} (name + size + MD5). The
 * "name" fed to TagKeys is scoped with the receive folder's
 * display name (`folder|file`): receipts must mean "received from
 * THIS folder", and the display name is the only folder identity
 * every device observes identically — SAF tree URIs and docIds
 * are provider-local (the 2.1.3 defect) and can never key shared
 * state. A folder rename simply re-scopes: tags accumulate afresh
 * under the new name within one pass per device. Two different
 * folders that share a display name still share a scope; harmless,
 * because a tag only ever credits byte-identical content (the
 * MD5 is part of the key).
 *
 * v2.2.9: counting is owner-bound (see {@link #readTags}) and the
 * device identity itself is install-independent (see
 * AppState.deviceId) — the 2026-12-17 incident, where a file one
 * phone had never received was cleaned on the strength of tags
 * left under two identities of the other phone, is the defect
 * these two changes close.
 *
 * This class is deliberately free of Android and DriveClient
 * imports — all I/O goes through {@link Backend} — so the
 * matching/merge logic can be exercised on a plain JVM with an
 * in-memory backend (two simulated devices, duplicate folders).
 */
final class ApiTagStore {

    /** The backend rejected the access token (401 / auth 403). */
    static final class AuthException extends Exception {
        AuthException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** One tag file visible in one of the tag folders. */
    static final class Entry {
        final String folderId;
        final String fileId;
        final String name;
        Entry(String folderId, String fileId, String name) {
            this.folderId = folderId;
            this.fileId = fileId;
            this.name = name;
        }
    }

    /** Minimal Drive surface the tag channel needs. */
    interface Backend {
        /** Ids of ALL folders named like the tag folder (may be empty). */
        List<String> findTagFolders() throws Exception;
        /** Creates the tag folder; returns its id. */
        String createTagFolder() throws Exception;
        /** Files (id + name) directly inside one tag folder. */
        List<Entry> listTagFiles(String folderId) throws Exception;
        /** Full text content of one file. */
        String downloadText(String fileId) throws Exception;
        /** Creates a file with this content; returns its id. */
        String uploadText(String folderId, String name, String content)
                throws Exception;
        void deleteFile(String fileId) throws Exception;
    }

    private final Backend backend;
    private final List<String> folderIds = new ArrayList<>();
    private final List<Entry> index = new ArrayList<>();

    private ApiTagStore(Backend backend) {
        this.backend = backend;
    }

    /**
     * Resolves the tag folders (find-or-create) and indexes every
     * tag file in every one of them. Any backend failure propagates:
     * the caller treats it as "channel down for this pass" and
     * defers every tag-based cleanup decision.
     */
    static ApiTagStore open(Backend backend) throws Exception {
        ApiTagStore store = new ApiTagStore(backend);
        store.folderIds.addAll(backend.findTagFolders());
        if (store.folderIds.isEmpty()) {
            store.folderIds.add(backend.createTagFolder());
        }
        for (String folderId : store.folderIds) {
            store.index.addAll(backend.listTagFiles(folderId));
        }
        return store;
    }

    /** How many same-named tag folders were merged (diagnostics). */
    int folderCount() {
        return folderIds.size();
    }

    /**
     * deviceId → md5 from the receipt tags for this file version.
     *
     * v2.2.9 — owner-bound counting. Up to 2.2.8 this merged EVERY
     * device line found in a matching tag file's body, so in
     * principle one file could vouch for several "devices" and the
     * count rested on file contents rather than on who wrote the
     * file. Now a tag file counts ONLY for the device named in its
     * filename (`<keyBase>__<deviceId>.txt`), and only when the
     * header names exactly this file version (name + size + MD5)
     * AND the owner's own device line carries this version's MD5.
     * A file whose body credits other devices, or whose owner's
     * line disagrees, counts for nobody. A tag file that cannot be
     * read simply does not count its device yet — it must never
     * fail the read for everyone else.
     */
    Map<String, String> readTags(String keyBase, String scopedName,
                                 long size, String md5) {
        Map<String, String> out = new LinkedHashMap<>();
        if (md5 == null || md5.isEmpty()) return out; // no identity, no credit
        for (Entry e : index) {
            String owner = TagKeys.ownerOf(e.name, keyBase);
            if (owner == null) continue;
            TagKeys.Parsed p;
            try {
                p = TagKeys.parse(backend.downloadText(e.fileId));
            } catch (Exception unreadable) {
                continue;
            }
            if (!TagKeys.matchesFile(p, scopedName, size, md5)) continue;
            if (md5.equals(p.devices.get(owner))) {
                out.put(owner, md5);
            }
        }
        return out;
    }

    /**
     * Writes ONLY this device's tag file for the file version. Any
     * earlier copy of this device's file (in any tag folder) is
     * deleted first, so a rewrite never leaves duplicates behind;
     * other devices' files are never touched.
     */
    void writeMyTag(String keyBase, String scopedName, long size,
                    String md5, String deviceId) throws Exception {
        writeMyTag(keyBase, scopedName, size, md5, deviceId, null);
    }

    /**
     * v2.2.9: as above, plus self-migration — when this device
     * previously tagged under a legacy identity (the per-install
     * UUID used up to 2.2.8, see AppState.deviceId), its tag file
     * for this key under that identity is deleted in the same
     * write. One physical device must never hold two countable
     * identities for the same file: up to 2.2.8 a reinstall (new
     * UUID, old tags left on Drive) let a single phone satisfy a
     * two-device cleanup on its own (2026-12-17: files one phone
     * had never received were cleaned because the OTHER phone's
     * two installs both counted). Only this device's own legacy
     * file is touched — the legacy name is this device's former
     * name for the same key, never another device's.
     */
    void writeMyTag(String keyBase, String scopedName, long size,
                    String md5, String deviceId, String legacyDeviceId)
            throws Exception {
        String fileName = TagKeys.tagFileName(keyBase, deviceId);
        String legacyName = legacyDeviceId == null ? null
                : TagKeys.tagFileName(keyBase, legacyDeviceId);
        List<Entry> stale = new ArrayList<>();
        for (Entry e : index) {
            if (fileName.equals(e.name) || e.name.equals(legacyName)) {
                stale.add(e);
            }
        }
        for (Entry e : stale) {
            backend.deleteFile(e.fileId);
            index.remove(e);
        }
        String content = TagKeys.buildContent(scopedName, size, md5, deviceId);
        String primary = folderIds.get(0);
        String newId = backend.uploadText(primary, fileName, content);
        index.add(new Entry(primary, newId, fileName));
    }

    /**
     * Removes every API tag whose header names this scoped file
     * (any version — the original is gone, so its old versions'
     * tags are dead). Only new-format tags are eligible: the REST
     * engine's plain-line tag files and unreadable files are left
     * exactly as they are. Best-effort per file: one failed delete
     * leaves that tag as an orphan, never blocks the sweep.
     */
    void deleteTagsFor(String scopedName) {
        List<Entry> snapshot = new ArrayList<>(index);
        for (Entry e : snapshot) {
            if (!e.name.endsWith(".txt")) continue;
            TagKeys.Parsed p;
            try {
                p = TagKeys.parse(backend.downloadText(e.fileId));
            } catch (Exception unreadable) {
                continue;
            }
            if (p == null || !p.newFormat) continue;
            if (!scopedName.equals(p.name)) continue;
            try {
                backend.deleteFile(e.fileId);
                index.remove(e);
            } catch (Exception ignored) {
                // Orphan tag; it can only credit these exact bytes
                // (name+size+MD5 key) if the file ever reappears.
            }
        }
    }
}
