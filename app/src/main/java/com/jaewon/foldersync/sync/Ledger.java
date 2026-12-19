package com.jaewon.foldersync.sync;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

/**
 * Local ledger of files that have been uploaded AND verified on Drive.
 * A file is only ever deleted from the phone when a row exists here
 * confirming a Drive file with identical size and MD5.
 */
public final class Ledger extends SQLiteOpenHelper {

    private static final String DB_NAME = "ledger.db";
    private static final int DB_VERSION = 1;
    private static final String TABLE = "uploads";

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
                + "uploaded_at INTEGER NOT NULL)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // v1: nothing to migrate yet.
    }

    /** True when this exact document content was already verified on Drive. */
    public synchronized String findVerifiedDriveId(String docUri, long size, String md5) {
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query(TABLE, new String[]{"drive_id"},
                "doc_uri=? AND size=? AND md5=?",
                new String[]{docUri, Long.toString(size), md5},
                null, null, null)) {
            if (c.moveToFirst()) return c.getString(0);
            return null;
        }
    }

    public synchronized void record(String docUri, String name, long size,
                                      String md5, String driveId) {
        ContentValues v = new ContentValues();
        v.put("doc_uri", docUri);
        v.put("name", name);
        v.put("size", size);
        v.put("md5", md5);
        v.put("drive_id", driveId);
        v.put("uploaded_at", System.currentTimeMillis());
        getWritableDatabase().insertWithOnConflict(
                TABLE, null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }
}
