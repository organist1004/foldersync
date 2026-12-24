package com.jaewon.foldersync.sync;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.DocumentsContract;

import com.jaewon.foldersync.R;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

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
 *
 * Freshness (v2.2.13): Google Drive's DocumentsProvider answers
 * child listings from its on-device cache and refreshes that cache
 * from the server ASYNCHRONOUSLY — the platform contract is that a
 * still-loading listing's cursor carries
 * {@link DocumentsContract#EXTRA_LOADING} and the provider calls
 * notifyChange on the children URI once fresh data lands (this is
 * what makes the system picker show a spinner, then swap in the
 * new listing). Up to 2.2.12 every listing here was a one-shot
 * query that never honoured that contract, so a pass consumed
 * whatever stale snapshot the cache held: files uploaded to Drive
 * from another client stayed invisible pass after pass until the
 * user opened the Drive app and pull-refreshed the folder, which
 * forces the provider to sync (real-device report, 2026-12-23 —
 * the same provider-cache staleness this project already met on
 * the pre-2.2 SAF receipt tags, 2026-12-17). {@link #listChildrenOf}
 * now waits out the loading state — one refresh() request, then
 * observe-and-requery rounds inside a per-instance budget — so a
 * pass decides on the freshest listing the provider can give.
 * The wait only engages when a provider actually reports loading;
 * providers that answer synchronously behave exactly as before,
 * and a listing that never finishes loading falls back to the
 * last snapshot (no worse than 2.2.12, and logged by the caller
 * via {@link #lastListingStillLoading()}).
 *
 * v2.2.15 closes the hole 2.2.13 left: the wait — and with it the
 * only refresh() request — engaged ONLY when a listing arrived
 * with EXTRA_LOADING=true. A provider whose cache is stale but
 * whose sync has not even started reports loading=false, so no
 * pass ever asked it to refresh and the stale snapshot fed every
 * pass forever (2026-12-24: files uploaded from another client
 * stayed invisible for over an hour of passes). The first listing
 * of a pass now requests a refresh UNCONDITIONALLY and briefly
 * observes for the answer, and freshness is tracked per children
 * URI — up to 2.2.14 one instance-wide flag let a pre-listing
 * (the receipts-folder scan) mark the pass fresh, so the file
 * listing that actually decided the pass could skip its wait.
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

    /** v2.2.13: one observe-and-requery round waits at most this
     *  long for the provider's change notification. */
    private static final long FRESH_WAIT_ROUND_MS = 45_000L;
    /** v2.2.15: the unconditional refresh round that opens a pass
     *  watches this long for the provider's answer before deciding
     *  the cache it already returned is what the provider has. */
    private static final long REFRESH_GRACE_MS = 8_000L;
    /** v2.2.13: total freshness-wait budget per tree instance (one
     *  instance serves one pass), shared by every listing call so
     *  stacked listings can never hold a pass hostage. */
    private static final long FRESH_WAIT_BUDGET_MS = 120_000L;

    private final Context context;
    private final Uri treeUri;
    private final String rootDocId;

    /** v2.2.15: children URIs (string form) for which this pass
     *  already obtained a non-loading listing — later listings of
     *  the same URI skip the wait. Per-URI since 2.2.15: freshness
     *  is a property of the listing that was actually read, never
     *  of "some listing earlier in the pass". */
    private final Set<String> freshUris = new HashSet<>();
    /** v2.2.15: this pass already made its unconditional refresh
     *  request (exactly one per pass, on its first listing). */
    private boolean refreshRequested;
    /** v2.2.15: a freshness round in this pass demonstrably
     *  changed the listing (a change notification arrived, the
     *  rows changed, or a loading wait completed). */
    private volatile boolean listingWasRefreshed;
    /** v2.2.15: how long the unconditional refresh round took to
     *  produce a changed listing, 0 when it changed nothing. */
    private volatile long lastRefreshWaitMs;
    /** v2.2.13: freshness deadline (uptimeMillis), set on first wait. */
    private long freshDeadlineMs;
    /** v2.2.13: how long the last loading-wait lasted, 0 if none. */
    private volatile long lastListingWaitMs;
    /** v2.2.13: the last waited-on listing was STILL loading when
     *  the budget ran out — decisions used a possibly stale snapshot. */
    private volatile boolean lastListingStillLoading;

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
        try {
            // v2.2.14: bounded like every provider call (ProviderIo);
            // a timeout lands in the catch and reads as "no name",
            // and the listing call that follows surfaces it properly.
            return ProviderIo.withTimeout("rootName",
                    ProviderIo.QUERY_TIMEOUT_MS, () -> {
                        try (Cursor c = cr().query(rootUri,
                                new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                                null, null, null)) {
                            if (c != null && c.moveToFirst()) return c.getString(0);
                        }
                        return null;
                    });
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
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, parentDocId);
        Listing listing = queryChildren(childrenUri);
        // v2.2.15: the first listing of a pass asks the provider
        // to refresh UNCONDITIONALLY — up to 2.2.14 refresh() lived
        // inside the loading wait, so a provider sitting on a stale
        // cache with EXTRA_LOADING=false never got the request and
        // no pass could ever heal itself (2026-12-24 diagnosis).
        if (!refreshRequested) {
            refreshRequested = true;
            listing = refreshAndObserve(childrenUri, listing);
        }
        // v2.2.15: the loading wait is keyed to THIS listing's URI.
        // Up to 2.2.14 one instance-wide flag let any earlier
        // listing (e.g. the receipts-folder scan) stand in for the
        // freshness of the file listing that decides the pass.
        if (listing.loading
                && !freshUris.contains(childrenUri.toString())) {
            listing = waitForFreshListing(childrenUri, listing);
        }
        if (!listing.loading) {
            freshUris.add(childrenUri.toString());
        }
        return listing.rows;
    }

    /** Ask the provider to refresh this URI (API 26+; a provider
     *  that does not support refresh just returns false). */
    private void requestRefresh(Uri childrenUri) {
        try {
            cr().refresh(childrenUri, null, null);
        } catch (Exception ignored) {
            // Refresh is a hint on top of the loading contract,
            // never a requirement — the observe rounds are.
        }
    }

    /**
     * v2.2.15: the unconditional refresh round that opens every
     * pass. Asks the provider to sync this URI's cache from the
     * server, then watches briefly for the answer: a change
     * notification means fresh rows landed, so the listing is
     * re-queried; silence for the whole grace window means the
     * cache the first query returned is what the provider has —
     * it is re-queried once anyway (some providers land a refresh
     * without notifying) and the round ends. When the round
     * demonstrably changed the listing, {@link
     * #listingWasRefreshed()} and {@link #lastRefreshWaitMs()} say
     * so, so the caller can log that the pass decided on refreshed
     * data rather than on the cache snapshot it started with.
     */
    private Listing refreshAndObserve(Uri childrenUri, Listing listing) {
        long start = SystemClock.uptimeMillis();
        String before = fingerprint(listing);
        requestRefresh(childrenUri);
        CountDownLatch changed = new CountDownLatch(1);
        ContentObserver observer = new ContentObserver(
                new Handler(Looper.getMainLooper())) {
            @Override
            public void onChange(boolean selfChange) {
                changed.countDown();
            }
        };
        boolean notified = false;
        cr().registerContentObserver(childrenUri, false, observer);
        try {
            notified = changed.await(REFRESH_GRACE_MS,
                    TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            try {
                cr().unregisterContentObserver(observer);
            } catch (Exception ignored) {
            }
        }
        Listing current = listing;
        try {
            current = queryChildren(childrenUri);
        } catch (Exception e) {
            // A failed re-query keeps the snapshot we already
            // hold — the same rule as the loading wait below.
            current = listing;
        }
        if (notified || !before.equals(fingerprint(current))) {
            listingWasRefreshed = true;
            lastRefreshWaitMs = SystemClock.uptimeMillis() - start;
        }
        return current;
    }

    /** Row identity for change detection across two listings. */
    private static String fingerprint(Listing listing) {
        StringBuilder sb = new StringBuilder();
        for (Child ch : listing.rows) {
            sb.append(ch.docId).append('|')
                    .append(ch.size).append('|')
                    .append(ch.lastModifiedMs).append(';');
        }
        return sb.toString();
    }

    /** One raw children query: the rows plus the provider's
     *  async-loading flag (DocumentsContract.EXTRA_LOADING). */
    private static final class Listing {
        final List<Child> rows;
        final boolean loading;
        Listing(List<Child> rows, boolean loading) {
            this.rows = rows;
            this.loading = loading;
        }
    }

    /**
     * v2.2.14: every raw listing goes through ProviderIo's timeout.
     * An unbounded ContentResolver.query into a wedged Drive
     * provider is what froze the 2026-12-24 receive pass before it
     * could log a single line; now the query fails loudly instead.
     */
    private Listing queryChildren(Uri childrenUri) throws Exception {
        return ProviderIo.withTimeout("listChildren",
                ProviderIo.QUERY_TIMEOUT_MS,
                () -> queryChildrenRaw(childrenUri));
    }

    private Listing queryChildrenRaw(Uri childrenUri) throws Exception {
        List<Child> out = new ArrayList<>();
        boolean loading = false;
        try (Cursor c = cr().query(childrenUri, PROJECTION, null, null, null)) {
            if (c == null) throw new IllegalStateException(Lang.get(R.string.err_cannot_read_folder));
            Bundle extras = c.getExtras();
            if (extras != null) {
                loading = extras.getBoolean(
                        DocumentsContract.EXTRA_LOADING, false);
            }
            while (c.moveToNext()) {
                out.add(readRow(c));
            }
        }
        return new Listing(out, loading);
    }

    /**
     * v2.2.13: honour the provider's async-loading contract. Ask
     * the provider to refresh, then observe the children URI and
     * re-query each time it reports a change, until a listing
     * arrives that is no longer loading or this instance's wait
     * budget runs out. Runs on the caller's (background pass)
     * thread; the returned listing is the freshest one seen, and
     * {@link #lastListingWaitMs()} / {@link #lastListingStillLoading()}
     * describe what happened so the caller can log it.
     */
    private Listing waitForFreshListing(Uri childrenUri, Listing listing) {
        long start = SystemClock.uptimeMillis();
        if (freshDeadlineMs == 0L) {
            freshDeadlineMs = start + FRESH_WAIT_BUDGET_MS;
        }
        // Ask the provider to refresh this URI (API 26+; a provider
        // that does not support refresh just returns false).
        requestRefresh(childrenUri);
        Listing current = listing;
        while (current.loading) {
            long remainMs = freshDeadlineMs - SystemClock.uptimeMillis();
            if (remainMs <= 0L) break;
            CountDownLatch changed = new CountDownLatch(1);
            ContentObserver observer = new ContentObserver(
                    new Handler(Looper.getMainLooper())) {
                @Override
                public void onChange(boolean selfChange) {
                    changed.countDown();
                }
            };
            cr().registerContentObserver(childrenUri, false, observer);
            try {
                changed.await(Math.min(FRESH_WAIT_ROUND_MS, remainMs),
                        TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } finally {
                try {
                    cr().unregisterContentObserver(observer);
                } catch (Exception ignored) {
                }
            }
            try {
                current = queryChildren(childrenUri);
            } catch (Exception e) {
                // A failed re-query keeps the snapshot we already
                // hold — stale data is a delay, never a decision
                // hazard for the engines' verified rules.
                break;
            }
        }
        lastListingWaitMs = SystemClock.uptimeMillis() - start;
        lastListingStillLoading = current.loading;
        if (!current.loading) {
            // v2.2.15: the wait produced the fresh listing.
            listingWasRefreshed = true;
        }
        return current;
    }

    /** v2.2.15: true when a freshness round in this pass — the
     *  unconditional refresh, or a loading wait — demonstrably
     *  changed the listing the pass decides on. */
    public boolean listingWasRefreshed() {
        return listingWasRefreshed;
    }

    /** v2.2.15: milliseconds the unconditional refresh round took
     *  to produce a changed listing (0 when it changed nothing). */
    public long lastRefreshWaitMs() {
        return lastRefreshWaitMs;
    }

    /** v2.2.13: milliseconds the most recent freshness wait took
     *  (0 when no listing ever reported loading). */
    public long lastListingWaitMs() {
        return lastListingWaitMs;
    }

    /** v2.2.13: true when the wait budget ran out while the
     *  provider was still loading — the listing in use may be a
     *  stale cache snapshot. */
    public boolean lastListingStillLoading() {
        return lastListingStillLoading;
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
