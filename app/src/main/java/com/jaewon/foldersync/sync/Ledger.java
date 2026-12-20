package com.jaewon.foldersync.sync;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

/**
 * Local ledger of files that have been uploaded to Drive.
 *
 * Since v2.2.12 every row carries a state:
 *  - {@link #STATE_VERIFIED}: the copy at the destination was
 *    confirmed (size + MD5) under the engine's full contract. Only a
 *    verified row ever authorizes deleting the phone original.
 *  - {@link #STATE_PENDING}: the SAF engine uploaded the file and
 *    its read-back matched, but the phone original must survive
 *    until a LATER pass re-confirms the destination copy — a
 *    DocumentsContract provider can satisfy a read-back from bytes
 *    it has not committed to the server yet, so same-pass
 *    verification is not proof the file exists at the destination.
 *
 * Rows written before the state column existed are migrated to
 * VERIFIED: they were recorded under the pre-2.2.12 contract, which
 * the REST engine still enforces exactly (server-reported MD5).
 */
public final class Ledger extends SQLiteOpenHelper {

    private static final String DB_NAME = "ledger.db";
    private static final int DB_VERSION = 2;
    private static final String TABLE = "uploads";

    public static final int STATE_PENDING = 0;
    public static final int STATE_VERIFIED = 1;

    public Ledger(Context context) {
        super(context.getApplicationContext(), DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE " + TABLE + " ("
                + "doc_uri TEXT PRIMARY KEY,"
                + "name TEXT NOT NULL,"
                + "size INTEGER NOT NULL,"
                + "md5 TEXT NOT NULL,"
                + "drive_id TEXT NOT NULL,"
                + "uploaded_at INTEGER NOT NULL,"
                + "state INTEGER NOT NULL DEFAULT " + STATE_VERIFIED + ")");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            // v2.2.12: add the pending/verified state. Existing rows
            // default to VERIFIED (see class doc).
            db.execSQL("ALTER TABLE " + TABLE
                    + " ADD COLUMN state INTEGER NOT NULL DEFAULT "
                    + STATE_VERIFIED);
        }
    }

    /** Drive id of the verified destination copy of this content, or null. */
    public synchronized String findVerifiedDriveId(String docUri, long size, String md5) {
        return findDriveId(docUri, size, md5, STATE_VERIFIED);
    }

    /** Drive id of a destination copy still awaiting confirmation, or null. */
    public synchronized String findPendingDriveId(String docUri, long size, String md5) {
        return findDriveId(docUri, size, md5, STATE_PENDING);
    }

    private String findDriveId(String docUri, long size, String md5, int state) {
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query(TABLE, new String[]{"drive_id"},
                "doc_uri=? AND size=? AND md5=? AND state=?",
                new String[]{docUri, Long.toString(size), md5,
                        Integer.toString(state)},
                null, null, null)) {
            if (c.moveToFirst()) return c.getString(0);
            return null;
        }
    }

    /** Records content as fully verified at the destination. */
    public synchronized void record(String docUri, String name, long size,
                                      String md5, String driveId) {
        recordState(docUri, name, size, md5, driveId, STATE_VERIFIED);
    }

    /** Records an upload that still needs a later pass to confirm it. */
    public synchronized void recordPending(String docUri, String name, long size,
                                             String md5, String driveId) {
        recordState(docUri, name, size, md5, driveId, STATE_PENDING);
    }

    private void recordState(String docUri, String name, long size,
                               String md5, String driveId, int state) {
        ContentValues v = new ContentValues();
        v.put("doc_uri", docUri);
        v.put("name", name);
        v.put("size", size);
        v.put("md5", md5);
        v.put("drive_id", driveId);
        v.put("uploaded_at", System.currentTimeMillis());
        v.put("state", state);
        getWritableDatabase().insertWithOnConflict(
                TABLE, null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    /** Promotes a pending row to verified after a later-pass re-check. */
    public synchronized void markVerified(String docUri, long size, String md5) {
        ContentValues v = new ContentValues();
        v.put("state", STATE_VERIFIED);
        getWritableDatabase().update(TABLE, v,
                "doc_uri=? AND size=? AND md5=?",
                new String[]{docUri, Long.toString(size), md5});
    }

    /** Drops a row (e.g. the destination copy it pointed at vanished). */
    public synchronized void remove(String docUri, long size, String md5) {
        getWritableDatabase().delete(TABLE,
                "doc_uri=? AND size=? AND md5=?",
                new String[]{docUri, Long.toString(size), md5});
    }
}
