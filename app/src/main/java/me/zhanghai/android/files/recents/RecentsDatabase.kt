package me.zhanghai.android.files.recents

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Local database holding the last storage snapshot (`files`) and the history of detected changes
 * (`events`).
 */
class RecentsDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "recents.db", null, 1) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        // Lets the UI read while a scan is writing.
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE files (" +
                "path TEXT PRIMARY KEY NOT NULL, " +
                "parent TEXT NOT NULL, " +
                "size INTEGER NOT NULL, " +
                "mtime INTEGER NOT NULL)"
        )
        db.execSQL("CREATE INDEX files_parent ON files(parent)")
        db.execSQL("CREATE INDEX files_mtime ON files(mtime)")
        db.execSQL(
            "CREATE TABLE events (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "time INTEGER NOT NULL, " +
                "type INTEGER NOT NULL, " +
                "path TEXT NOT NULL, " +
                "parent TEXT NOT NULL, " +
                "size INTEGER NOT NULL)"
        )
        db.execSQL("CREATE INDEX events_time ON events(time)")
        db.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    companion object {
        @Volatile
        private var instance: RecentsDatabase? = null

        fun get(context: Context): RecentsDatabase =
            instance ?: synchronized(this) {
                instance ?: RecentsDatabase(context).also { instance = it }
            }
    }
}
