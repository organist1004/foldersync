package com.jaewon.foldersync.sync;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.webkit.MimeTypeMap;

import com.jaewon.foldersync.R;
import com.jaewon.foldersync.drive.DriveClient;

import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * v2.1: one 받기 pass (Drive → phone) whose source is a Drive folder
 * picked with the system picker, read through DocumentsContract
 * instead of the Drive REST API. The mirror of {@link ReceiveEngine};
 * the REST engine stays in place until this one is verified on a
 * real device.
 *
 * The 2026-12-12 rules carry over, adapted to what a documents
 * provider can see:
 *  1. Files arrive from the picked Drive tree — including files put
 *     there from a Mac or the web, which the drive.file REST listing
 *     could never see (the reason this engine exists).
 *  2. Receipt tags (v2.2: see {@link ApiTagStore}). After a verified
 *     download (size checked against the provider, MD5 computed over
 *     the downloaded bytes) this device leaves a receipt tag keyed
 *     by {@link TagKeys} (name + size + MD5 — facts every device
 *     observes identically; the 2.1.3 docId key could never match
 *     across devices because SAF docIds are provider-local).
 *
 *     Up to 2.1.3 the tag FILES also travelled through SAF, inside
 *     a `.foldersync-receipts` folder in the picked tree. That
 *     channel was the last defect: a tag written by one phone only
 *     became visible to the other after the other phone's Google
 *     Drive app refreshed its provider cache, which could lag
 *     forever (2026-12-17: both phones had tagged everything, yet
 *     every pass read "수신 1/2" until the user manually refreshed
 *     the Drive app; the next pass then cleaned all six originals).
 *     Since 2.2 the tags move over the Drive REST API instead —
 *     they are files this app creates, squarely inside the
 *     drive.file scope, read and written against live server state
 *     ({@link ApiTagStore} / {@link DriveTagBackend}). The tag key
 *     additionally scopes the file name with the picked folder's
 *     display name, the only folder identity all devices share.
 *     Pre-2.2 SAF tags are NOT migrated; they are orphans, swept
 *     by {@link #deleteTags} when their original is cleaned up.
 *  3. A source file is deleted only when tags from N distinct
 *     devices (the user-declared count) are present AND every tag
 *     that carries an MD5 agrees on it — if the file changed on
 *     Drive between two devices' downloads, the MD5s differ and
 *     cleanup waits until all devices hold the same bytes.
 *     v2.2.9 hardened what "a tag from a device" means: counting
 *     is owner-bound in {@link ApiTagStore} (a tag file vouches
 *     only for the device named in its filename, and only with
 *     that device's own MD5 line), and the device identity is
 *     install-independent (AppState.deviceId), so one physical
 *     phone can never pose as two devices. A delete
 *     the provider refuses (deleteDocument returns false) is logged
 *     as a cleanup failure and retried on the next pass — it is
 *     never counted as cleaned.
 *  4. Retention (changed in v2.2.9): up to 2.2.8 a file whose
 *     last-modified time was older than {@link #RETENTION_DAYS}
 *     days was deleted regardless of tags. That "safety valve"
 *     could delete a file no device had ever received, which is
 *     precisely what the receipt rules exist to prevent — on
 *     2026-12-17 the user classified any such deletion as a bug,
 *     so retention no longer deletes anything. An old file with
 *     an incomplete receipt count is downloaded, tagged, logged
 *     as held, and kept; rule 3 is the only deletion path.
 *  5. Any failure leaves both copies untouched and is logged. In
 *     particular (v2.2), when the tag channel is unavailable — no
 *     token, an API error, a dead token — the downloads still
 *     happen, but every tag-based cleanup decision for the pass is
 *     DEFERRED to the next pass; a cleanup is never decided on
 *     tag data that could not be read or written.
 *
 * Change detection: the REST engine compared the local copy against
 * Drive's server MD5. There is no server MD5 here, so this device
 * records (size, lastModified, MD5) of every verified download in
 * local prefs; a source file whose size or lastModified no longer
 * matches the record is downloaded again and this device's tag is
 * refreshed to the new MD5. Since v2.2.9 the "already have" fast
 * path also re-hashes the local copy against the recorded MD5 —
 * a tag is never asserted on a record alone.
 *
 * Listing freshness (v2.2.13): the listing this detection runs on
 * comes from the Drive provider's on-device cache, which refreshes
 * asynchronously — see {@link SafDriveTree}. Up to 2.2.12 a pass
 * consumed the stale snapshot as-is, so a file newly uploaded from
 * another client could stay invisible for pass after pass until
 * the Drive app was manually refreshed (2026-12-23). The tree now
 * waits out the provider's loading state before this engine sees
 * the listing; when the wait budget still runs out mid-load, the
 * pass proceeds on the cached listing and logs that it did.
 * v2.2.15: the tree additionally opens every pass with an
 * unconditional refresh request (a stale cache that never reports
 * loading otherwise never heals), and every pass now ends with a
 * one-line summary — seen / new / already-have / cleaned / failed
 * plus the listing state — so an empty pass and a stuck pass no
 * longer look identical in the log.
 */
public final class SafReceiveEngine {

    public interface Logger {
        void log(String line);
    }

    public static final String RECEIPTS_FOLDER_NAME =
            ReceiveEngine.RECEIPTS_FOLDER_NAME;
    public static final int RETENTION_DAYS = ReceiveEngine.RETENTION_DAYS;
    private static final long RETENTION_MS =
            RETENTION_DAYS * 24L * 3600L * 1000L;
    private static final String PREFS = "saf_receive";

    private final Context context;
    private final AppState state;
    private final SharedPreferences records;

    public SafReceiveEngine(Context context) {
        this.context = context.getApplicationContext();
        this.state = new AppState(context);
        this.records = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static final class Summary {
        public int received;
        public int alreadyHave;
        public int cleaned;
        public int failed;
        public int seen;
        /** v2.2: the tag channel died on an auth rejection mid-pass;
         *  the caller should drop its cached token so the next pass
         *  re-authorizes. Cleanup decisions were deferred, never
         *  guessed. */
        public boolean tagAuthFailed;
    }

    /**
     * @param drive a Drive client for the receipt-tag channel, or
     *              null when no token could be obtained — downloads
     *              still run, tag-based cleanup is deferred whole.
     */
    public Summary runOnce(SafDriveTree src, Uri treeUri,
                           DriveClient drive, Logger logger)
            throws Exception {
        Summary s = new Summary();
        // v2.2.14: the pass announces itself before ANY provider or
        // network call. Up to 2.2.13 the first possible log line sat
        // behind three provider queries and the tag-channel open, so
        // a pass that wedged there (2026-12-24) left no trace at
        // all — "the button does nothing" was indistinguishable
        // from "the pass never started".
        logger.log(Lang.get(R.string.log_receive_pass_started));
        // Pre-2.2 SAF receipt tags may sit in ANY folder named
        // .foldersync-receipts inside the picked tree (Drive allows
        // duplicate names). They are no longer read or written —
        // only indexed so the orphan sweep can remove a file's tags
        // when its original is cleaned up. The folder is NOT created
        // any more: tags live on the API now.
        List<SafDriveTree.Child> receiptsDirs =
                src.findChildDirs(RECEIPTS_FOLDER_NAME);
        List<SafDriveTree.Child> safTagFiles =
                indexTagFiles(src, receiptsDirs);
        int want = Math.max(1, state.deviceCount());
        String myId = state.deviceId();
        long now = System.currentTimeMillis();
        String folderName = src.rootName();
        // v2.2.15: the folder name scopes every receipt-tag key
        // (scopedName below). rootName() answers null on ANY
        // provider failure, and the bare-name fallback then scopes
        // this pass differently from a pass that read the name —
        // the two scopes never share tags, so one transient failure
        // could strand this device's receipts in the wrong scope
        // (Sulhwa source review, 2026-12-24). Remember the last
        // name actually read for this tree and fall back to it;
        // only a tree whose name was never read uses the bare file
        // name, on every device identically. A successful read
        // always replaces the cache, so a genuine rename is picked
        // up on the next healthy pass.
        String folderNameKey = "rootName:" + treeUri;
        if (folderName != null && !folderName.isEmpty()) {
            records.edit().putString(folderNameKey, folderName).apply();
            // v2.2.16: keep UI fallback label aligned with the live name.
            if (!folderName.equals(state.receiveDriveTreeLabel())) {
                state.setReceiveDriveTreeLabel(folderName);
            }
        } else {
            String cachedName = records.getString(folderNameKey, null);
            if (cachedName != null && !cachedName.isEmpty()) {
                folderName = cachedName;
                logger.log(Lang.get(R.string.log_folder_name_cached));
            }
        }

        // v2.2: open the API tag channel. Any failure here defers
        // every tag-based decision for the whole pass (rule 5) —
        // the failure is logged once, never dressed up as success.
        ApiTagStore store = null;
        boolean channelDownLogged = false;
        if (drive != null) {
            try {
                store = ApiTagStore.open(new DriveTagBackend(drive));
            } catch (ApiTagStore.AuthException e) {
                s.tagAuthFailed = true;
                // v2.2.6: keep the Drive error detail (status +
                // body) in the line — the bare "expired" wording
                // hid which rejection actually happened.
                logger.log(Lang.get(R.string.log_tag_deferred_auth,
                        shortMsg(e)));
                channelDownLogged = true;
            } catch (Exception e) {
                logger.log(Lang.get(R.string.log_tag_deferred_error,
                        shortMsg(e)));
                channelDownLogged = true;
            }
        }

        List<SafDriveTree.Child> files = src.listChildren();
        // v2.2.13: surface what the freshness wait did — a pass
        // that decided on a still-loading (cached) listing is the
        // one place "new file not seen yet" can legitimately come
        // from now, and the log must say so when it happens.
        if (src.lastListingWaitMs() > 0) {
            long waitedSec = (src.lastListingWaitMs() + 999) / 1000;
            if (src.lastListingStillLoading()) {
                logger.log(Lang.get(R.string.log_listing_still_loading,
                        waitedSec));
            } else {
                logger.log(Lang.get(R.string.log_listing_refreshed,
                        waitedSec));
            }
        }
        // v2.2.15: the tree's unconditional refresh round also
        // proves freshness — say so when it changed the listing,
        // and fix the listing state the end-of-pass summary will
        // report (refreshed / cached / still loading).
        if (src.listingWasRefreshed() && src.lastRefreshWaitMs() > 0
                && src.lastListingWaitMs() == 0) {
            logger.log(Lang.get(R.string.log_listing_refresh_round,
                    (src.lastRefreshWaitMs() + 999) / 1000));
        }
        final String listingState;
        if (src.lastListingStillLoading()) {
            listingState = Lang.get(R.string.log_listing_state_stale);
        } else if (src.listingWasRefreshed()
                || src.lastListingWaitMs() > 0) {
            listingState = Lang.get(R.string.log_listing_state_refreshed);
        } else {
            listingState = Lang.get(R.string.log_listing_state_cached);
        }
        Map<String, LocalDoc> local = listLocal(treeUri);
        for (SafDriveTree.Child f : files) {
            if (f.isDir()) continue; // includes the receipts folder itself
            s.seen++;
            String scoped = scopedName(folderName, f.name);
            try {
                // v2.2.9: the pre-2.2.9 retention rule deleted a
                // file older than RETENTION_DAYS here, tags or no
                // tags. That is exactly the outcome the receipt
                // rules exist to prevent — a file NO device may
                // have received disappearing on age alone — so
                // retention no longer deletes. Age only changes
                // the log line when the receipt count is still
                // incomplete (below): the file is downloaded,
                // tagged and counted like any other, and kept
                // until every declared device holds a verified
                // copy (rule 3 is the only deletion path now).
                boolean pastRetention = f.lastModifiedMs > 0
                        && now - f.lastModifiedMs > RETENTION_MS;
                String md5 = ensureLocal(src, treeUri, local, f, s, logger);
                if (md5 == null) continue; // failure already counted/logged
                if (store == null) {
                    // Downloads are safe on this device; only the
                    // cleanup decision waits for a working channel.
                    continue;
                }

                // Rule 2: read the merged tags for this file version
                // and leave this device's own tag. The tag key is
                // the folder-scoped name+size+MD5 (TagKeys): the
                // size is the provider-reported one this device
                // verified against; a provider that reports none
                // falls back to the recorded download size.
                Record rec = readRecord(f.docId);
                long keySize = f.size >= 0 ? f.size
                        : (rec != null ? rec.size : -1);
                if (keySize < 0) {
                    // v2.2.9: the file version's identity cannot be
                    // fully established (no size from the provider,
                    // no download record) — write no tag and make
                    // no cleanup decision for it this pass. When in
                    // doubt, the file stays.
                    logger.log(Lang.get(R.string.log_identity_unknown,
                            f.name));
                    continue;
                }
                String keyBase = TagKeys.keyBase(scoped, keySize, md5);
                Map<String, String> tags;
                boolean tagChanged;
                try {
                    tags = store.readTags(keyBase, scoped, keySize, md5);
                    tagChanged = !md5.equals(tags.get(myId));
                    if (tagChanged) {
                        store.writeMyTag(keyBase, scoped, keySize, md5,
                                myId, state.legacyDeviceId());
                        tags.put(myId, md5);
                    }
                } catch (ApiTagStore.AuthException e) {
                    // Token died mid-pass: defer this and every
                    // later decision; the caller drops the cache.
                    store = null;
                    s.tagAuthFailed = true;
                    if (!channelDownLogged) {
                        logger.log(Lang.get(R.string.log_tag_deferred_auth,
                                shortMsg(e)));
                    }
                    continue;
                } catch (Exception e) {
                    // This file's tag could not be confirmed, so its
                    // cleanup decision is deferred — the download
                    // itself is NOT a failure and stays.
                    logger.log(Lang.get(R.string.log_tag_write_failed,
                            f.name, shortMsg(e)));
                    continue;
                }
                if (tags.size() >= want && md5sAgree(tags)) {
                    // Rule 3: every declared device holds the same bytes.
                    if (src.delete(f.docUri)) {
                        store.deleteTagsFor(scoped);
                        deleteTags(src, safTagFiles, f.name, f.docId, md5,
                                logger);
                        records.edit().remove(f.docId).apply();
                        s.cleaned++;
                        logger.log(Lang.get(R.string.log_received_cleaned,
                                f.name, tags.size(), want));
                    } else {
                        s.failed++;
                        logger.log(Lang.get(R.string.log_cleanup_refused_count,
                                f.name, tags.size(), want));
                    }
                } else if (tags.size() >= want) {
                    logger.log(Lang.get(R.string.log_receive_deferred_mismatch,
                            f.name));
                } else if (pastRetention) {
                    // v2.2.9: past the old retention age but NOT
                    // fully received — kept, by the rule above.
                    logger.log(Lang.get(R.string.log_retention_held,
                            RETENTION_DAYS, f.name, tags.size(), want));
                } else if (tagChanged) {
                    logger.log(Lang.get(R.string.log_received,
                            f.name, tags.size(), want));
                }
            } catch (Exception e) {
                s.failed++;
                logger.log(Lang.get(R.string.log_receive_failed_hold, f.name, shortMsg(e)));
            }
        }
        // v2.2.15: every pass ends with a one-line summary — the
        // 2.2.14 start line's counterpart. Up to 2.2.14 a pass that
        // saw an empty or all-known listing logged nothing after
        // its start line, so a healthy empty pass and a pass stuck
        // on a stale cache were indistinguishable in the log; that
        // is how the 2026-12-24 defect hid for over an hour. The
        // counts live in the Summary the callers store, but until
        // now no caller ever wrote them to the log.
        logger.log(Lang.get(R.string.log_receive_pass_summary,
                s.seen, s.received, s.alreadyHave, s.cleaned, s.failed,
                listingState));
        return s;
    }

    /**
     * The TagKeys identity for one file: the picked folder's display
     * name scopes the file name, so receipts earned in one receive
     * folder never release a same-named file in another. Falls back
     * to the bare file name when the provider reports no folder
     * name (both devices fall back identically).
     */
    private static String scopedName(String folderName, String fileName) {
        if (folderName == null || folderName.isEmpty()) return fileName;
        return folderName + "|" + fileName;
    }

    /**
     * Makes sure a verified local copy exists and returns its MD5,
     * or null when the file could not be obtained/verified (already
     * counted + logged).
     */
    private String ensureLocal(SafDriveTree src, Uri treeUri,
                               Map<String, LocalDoc> local,
                               SafDriveTree.Child f,
                               Summary s, Logger logger) throws Exception {
        ContentResolver cr = context.getContentResolver();
        LocalDoc existing = local.get(f.name);
        Record rec = readRecord(f.docId);
        // v2.2.15: a provider may report no size (f.size == -1).
        // The fast path then leans on the recorded download size —
        // the identity this device verified when it fetched the
        // bytes — and the local copy's size only counts when the
        // provider reports one. The MD5 re-hash inside remains the
        // actual verification either way, so a size the provider
        // never reported can no longer quietly fail (or fake) the
        // match on a bare -1 == -1.
        boolean sizeMatches;
        if (f.size >= 0) {
            sizeMatches = rec != null && existing != null
                    && rec.size == f.size && existing.size == f.size;
        } else {
            sizeMatches = rec != null && existing != null
                    && rec.size >= 0
                    && (existing.size < 0 || existing.size == rec.size);
        }
        if (existing != null && rec != null && rec.md5 != null
                && sizeMatches
                && rec.lastModifiedMs == f.lastModifiedMs) {
            // v2.2.9: the fast path used to return the recorded
            // MD5 on the strength of the record alone (name-keyed
            // local file + size/mtime match), so a receipt tag
            // could be re-asserted without this pass ever looking
            // at the bytes. Now the local copy is re-hashed and
            // must match the recorded MD5 before the tag may rest
            // on it; anything else falls through to a fresh
            // download below. A receipt tag is only ever backed
            // by bytes verified in the pass that asserts it.
            String localMd5 = null;
            try {
                localMd5 = md5Of(existing.docUri);
            } catch (Exception ignored) {
                // Unreadable copy: treated as unverified below.
            }
            if (rec.md5.equals(localMd5)) {
                s.alreadyHave++;
                return rec.md5;
            }
        }
        if (existing != null) {
            // Stale or unverified copy: replace it wholesale.
            // v2.2.15: check the delete (Sulhwa source review,
            // 2026-12-24) — a refused delete leaves the stale copy
            // in place, and the create below may then land under a
            // provider-renamed duplicate instead of replacing it;
            // that must not pass silently.
            if (!DocumentsContract.deleteDocument(cr, existing.docUri)) {
                logger.log(Lang.get(
                        R.string.log_stale_local_delete_failed, f.name));
            }
            local.remove(f.name);
        }
        String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
        Uri parentUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, rootDocId);
        Uri docUri = DocumentsContract.createDocument(
                cr, parentUri, mimeOf(f.name), f.name);
        if (docUri == null) throw new IllegalStateException(Lang.get(R.string.err_cannot_create_file));
        MessageDigest md = MessageDigest.getInstance("MD5");
        long written = 0;
        try (InputStream in = src.openInput(f.docUri);
             OutputStream out = cr.openOutputStream(docUri, "w")) {
            if (out == null) throw new IllegalStateException(Lang.get(R.string.err_cannot_open_file));
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                md.update(buf, 0, n);
                written += n;
            }
            out.flush();
        }
        if (f.size >= 0 && written != f.size) {
            // v2.2.15: check the partial copy's delete too — if it
            // is refused, the partial stays and the next pass meets
            // it as a stale copy; log that here, not silently.
            if (!DocumentsContract.deleteDocument(cr, docUri)) {
                logger.log(Lang.get(
                        R.string.log_stale_local_delete_failed, f.name));
            }
            s.failed++;
            logger.log(Lang.get(R.string.log_receive_size_mismatch, f.name));
            return null;
        }
        String md5 = hex(md.digest());
        // v2.2.15: record the provider-reported size when there is
        // one, otherwise the bytes actually written — never -1, so
        // the record stays a usable identity for providers that
        // report no size (and the tag key's size fallback in
        // runOnce resolves to the real byte count).
        writeRecord(f.docId, f.size >= 0 ? f.size : written,
                f.lastModifiedMs, md5);
        local.put(f.name, new LocalDoc(docUri, written));
        s.received++;
        return md5;
    }

    // ---------- pre-2.2 SAF receipt tags (orphan sweep only) ----------

    /**
     * Every tag file in EVERY SAF receipts folder. Kept as a list,
     * not a name-keyed map: duplicate names (two devices, or two
     * same-named receipts folders) must all stay visible — keying
     * by name was one of the ways a device's tag could hide
     * another's (v2.1.2). Since v2.2 this index feeds only the
     * orphan sweep in {@link #deleteTags}; tags are neither read
     * for counting nor written here any more (ApiTagStore owns
     * the channel now).
     */
    private List<SafDriveTree.Child> indexTagFiles(
            SafDriveTree src, List<SafDriveTree.Child> receiptsDirs)
            throws Exception {
        List<SafDriveTree.Child> out = new java.util.ArrayList<>();
        for (SafDriveTree.Child dir : receiptsDirs) {
            for (SafDriveTree.Child ch : src.listChildrenOf(dir)) {
                if (!ch.isDir()) out.add(ch);
            }
        }
        return out;
    }

    /** Reads and parses one SAF tag file, or null when unreadable. */
    private TagKeys.Parsed readTagFile(SafDriveTree src,
                                       SafDriveTree.Child tag) {
        StringBuilder text = new StringBuilder();
        try (InputStream in = src.openInput(tag.docUri)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                text.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            return null;
        }
        return TagKeys.parse(text.toString());
    }

    /**
     * Removes every pre-2.2 SAF tag file that belongs to a source
     * file whose original was just deleted from Drive:
     *  - new-format tags whose header names this file (any version —
     *    the original is gone, so its old versions' tags are dead);
     *  - legacy docId tags written under THIS device's docId
     *    (recognisable by filename);
     *  - legacy docId tags written under ANOTHER device's docId —
     *    their filenames are unrecognisable from here, so they are
     *    identified by content: every MD5 in the tag equals the
     *    deleted file's MD5 (only consulted when the MD5 is known;
     *    the retention path, which never downloaded the file,
     *    passes null and leaves those to the other sweeps).
     * This only ever runs AFTER the original's deletion was decided
     * (by the API tag count, or the retention rule); it can never
     * cause a deletion, only tidy up after one.
     */
    private void deleteTags(SafDriveTree src,
                            List<SafDriveTree.Child> tagFiles,
                            String fileName, String myDocId,
                            String md5OrNull, Logger logger)
            throws Exception {
        java.util.Iterator<SafDriveTree.Child> it = tagFiles.iterator();
        while (it.hasNext()) {
            SafDriveTree.Child tag = it.next();
            boolean mine = false;
            TagKeys.Parsed p = readTagFile(src, tag);
            if (p != null && p.newFormat) {
                mine = fileName.equals(p.name);
            } else if (p != null && p.legacy) {
                mine = (myDocId != null && myDocId.equals(p.docId))
                        || TagKeys.allDeviceMd5sEqual(p, md5OrNull);
            }
            if (!mine) {
                // Unreadable or unparsed: fall back to this device's
                // legacy filename so its own orphans are still swept.
                mine = myDocId != null && isTagFor(tag.name, myDocId);
            }
            if (mine) {
                // v2.2.15: a refused tag delete is logged, not
                // silent (Sulhwa source review, 2026-12-24) — the
                // orphan stays in Drive and the next pass's sweep
                // meets it again; the in-memory index drops it
                // either way, as before.
                if (!src.delete(tag.docUri)) {
                    logger.log(Lang.get(R.string.log_tag_delete_failed,
                            tag.name));
                }
                it.remove();
            }
        }
    }

    /**
     * LEGACY (pre-2.1.3) tag file naming: the base is the source
     * document id, sanitized to filename-safe characters. Kept only
     * so the orphan sweep can recognise this device's own old tag
     * files by name; nothing new is written in this format.
     */
    private static String tagBase(String docId) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < docId.length(); i++) {
            char ch = docId.charAt(i);
            boolean safe = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9')
                    || ch == '.' || ch == '-' || ch == '_';
            sb.append(safe ? ch : '_');
        }
        String name = sb.toString();
        if (name.length() > 100) {
            name = name.substring(0, 91) + "-"
                    + Integer.toHexString(docId.hashCode());
        }
        return name;
    }

    private static boolean isTagFor(String name, String docId) {
        String base = tagBase(docId);
        return name.equals(base + ".txt") || name.startsWith(base + "__");
    }

    // ---------- per-device download records (change detection) ----------

    private static final class Record {
        final long size;
        final long lastModifiedMs;
        final String md5;
        Record(long size, long lastModifiedMs, String md5) {
            this.size = size;
            this.lastModifiedMs = lastModifiedMs;
            this.md5 = md5;
        }
    }

    private Record readRecord(String docId) {
        String raw = records.getString(docId, null);
        if (raw == null) return null;
        try {
            JSONObject o = new JSONObject(raw);
            return new Record(o.optLong("size", -1),
                    o.optLong("mtime", 0), o.optString("md5", null));
        } catch (Exception e) {
            return null;
        }
    }

    private void writeRecord(String docId, long size, long lastModifiedMs,
                             String md5) {
        try {
            JSONObject o = new JSONObject();
            o.put("size", size);
            o.put("mtime", lastModifiedMs);
            o.put("md5", md5);
            records.edit().putString(docId, o.toString()).apply();
        } catch (Exception ignored) {
            // A lost record only costs a re-download next pass.
        }
    }

    private static boolean md5sAgree(Map<String, String> tags) {
        String seen = null;
        for (String md5 : tags.values()) {
            if (md5 == null || md5.isEmpty()) continue;
            if (seen == null) {
                seen = md5;
            } else if (!seen.equals(md5)) {
                return false;
            }
        }
        return true;
    }

    // ---------- local folder (SAF — ReceiveEngine와 같은 방식) ----------

    private static final class LocalDoc {
        final Uri docUri;
        final long size;
        LocalDoc(Uri docUri, long size) {
            this.docUri = docUri;
            this.size = size;
        }
    }

    private Map<String, LocalDoc> listLocal(Uri treeUri) throws Exception {
        ContentResolver cr = context.getContentResolver();
        String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, rootDocId);
        // v2.2.14: same ProviderIo bound as the Drive-side listings —
        // this query runs before the per-file loop, so an unbounded
        // hang here would freeze the pass just as silently.
        return ProviderIo.withTimeout("listLocal",
                ProviderIo.QUERY_TIMEOUT_MS, () -> {
                    Map<String, LocalDoc> out = new LinkedHashMap<>();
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
                });
    }

    /** v2.2.9: MD5 of a local document's current bytes. */
    private String md5Of(Uri docUri) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        try (InputStream in = context.getContentResolver()
                .openInputStream(docUri)) {
            if (in == null) throw new IllegalStateException(
                    Lang.get(R.string.err_cannot_open_file));
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
        }
        return hex(md.digest());
    }

    private static String hex(byte[] digest) {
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
