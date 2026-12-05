package me.zhanghai.android.files.recents

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Environment
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.core.content.ContextCompat
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Walks the shared storage, compares it with the previous snapshot and records what is new,
 * modified or deleted.
 */
object RecentsScanner {
    const val TYPE_NEW = 0
    const val TYPE_MODIFIED = 1
    const val TYPE_DELETED = 2

    private const val META_BASELINE_TIME = "baseline_time"
    private const val META_LAST_SCAN = "last_scan"
    private const val EVENT_RETENTION_MS = 90L * 24 * 60 * 60 * 1000
    private const val MIN_SCAN_INTERVAL_MS = 60_000L

    private val mutex = Mutex()

    @Suppress("DEPRECATION")
    fun rootPath(): String = Environment.getExternalStorageDirectory().path

    fun hasStorageAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }

    /**
     * Runs a scan unless one finished very recently (and [force] is false). Returns whether a scan
     * actually ran.
     */
    suspend fun scan(context: Context, force: Boolean): Boolean =
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val appContext = context.applicationContext
                if (!hasStorageAccess(appContext)) {
                    return@withContext false
                }
                val db = RecentsDatabase.get(appContext).writableDatabase
                val now = System.currentTimeMillis()
                if (!force && now - (getMeta(db, META_LAST_SCAN)?.toLongOrNull() ?: 0) <
                    MIN_SCAN_INTERVAL_MS) {
                    return@withContext false
                }
                scanBlocking(db, now)
            }
        }

    private fun scanBlocking(db: SQLiteDatabase, now: Long): Boolean {
        db.beginTransaction()
        try {
            db.execSQL("DROP TABLE IF EXISTS scan")
            db.execSQL(
                "CREATE TABLE scan (" +
                    "path TEXT PRIMARY KEY NOT NULL, " +
                    "parent TEXT NOT NULL, " +
                    "size INTEGER NOT NULL, " +
                    "mtime INTEGER NOT NULL)"
            )
            val insert = db.compileStatement(
                "INSERT OR REPLACE INTO scan (path, parent, size, mtime) VALUES (?, ?, ?, ?)"
            )
            val count = walk(rootPath()) { path, parent, size, mtime ->
                insert.bindString(1, path)
                insert.bindString(2, parent)
                insert.bindLong(3, size)
                insert.bindLong(4, mtime)
                insert.executeInsert()
            }
            insert.close()

            val previousCount = queryLong(db, "SELECT COUNT(*) FROM files")
            if (count == 0 || (previousCount > 100 && count < previousCount / 20)) {
                // The storage looks unreadable (permission or mount problem). Comparing now would
                // report everything as deleted, so keep the old snapshot.
                db.execSQL("DROP TABLE IF EXISTS scan")
                db.setTransactionSuccessful()
                return false
            }

            val hasBaseline = getMeta(db, META_BASELINE_TIME) != null
            if (hasBaseline) {
                val args = arrayOf<Any?>(now)
                db.execSQL(
                    "INSERT INTO events (time, type, path, parent, size) " +
                        "SELECT ?, $TYPE_NEW, s.path, s.parent, s.size FROM scan s " +
                        "LEFT JOIN files f ON f.path = s.path WHERE f.path IS NULL",
                    args
                )
                db.execSQL(
                    "INSERT INTO events (time, type, path, parent, size) " +
                        "SELECT ?, $TYPE_MODIFIED, s.path, s.parent, s.size FROM scan s " +
                        "JOIN files f ON f.path = s.path " +
                        "WHERE f.size != s.size OR f.mtime != s.mtime",
                    args
                )
                db.execSQL(
                    "INSERT INTO events (time, type, path, parent, size) " +
                        "SELECT ?, $TYPE_DELETED, f.path, f.parent, f.size FROM files f " +
                        "LEFT JOIN scan s ON s.path = f.path WHERE s.path IS NULL",
                    args
                )
                db.execSQL(
                    "DELETE FROM events WHERE time < ?", arrayOf<Any?>(now - EVENT_RETENTION_MS)
                )
            } else {
                setMeta(db, META_BASELINE_TIME, now.toString())
            }

            db.execSQL("DELETE FROM files")
            db.execSQL(
                "INSERT INTO files (path, parent, size, mtime) " +
                    "SELECT path, parent, size, mtime FROM scan"
            )
            db.execSQL("DROP TABLE scan")
            setMeta(db, META_LAST_SCAN, now.toString())
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    /** Iterative walk that does not follow symlinks. Returns the number of regular files seen. */
    private fun walk(
        root: String,
        visit: (path: String, parent: String, size: Long, mtimeMillis: Long) -> Unit
    ): Int {
        var count = 0
        val stack = ArrayList<String>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val dir = stack.removeAt(stack.size - 1)
            val names = File(dir).list() ?: continue
            for (name in names) {
                val path = "$dir/$name"
                val stat = try {
                    Os.lstat(path)
                } catch (e: ErrnoException) {
                    continue
                }
                when {
                    OsConstants.S_ISDIR(stat.st_mode) -> stack.add(path)
                    OsConstants.S_ISREG(stat.st_mode) -> {
                        visit(path, dir, stat.st_size, stat.st_mtime * 1000)
                        count++
                    }
                }
            }
        }
        return count
    }

    fun getMeta(db: SQLiteDatabase, key: String): String? =
        db.rawQuery("SELECT value FROM meta WHERE key = ?", arrayOf(key)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    private fun setMeta(db: SQLiteDatabase, key: String, value: String) {
        db.execSQL("INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)", arrayOf(key, value))
    }

    private fun queryLong(db: SQLiteDatabase, sql: String): Long =
        db.rawQuery(sql, null).use { if (it.moveToFirst()) it.getLong(0) else 0 }

    /**
     * Deletes the given files, then removes any directory left empty (never the storage root).
     * Returns whether every deletion succeeded.
     */
    suspend fun deleteFiles(paths: List<String>): Boolean =
        withContext(Dispatchers.IO) {
            var ok = true
            val parents = HashSet<String>()
            for (path in paths) {
                val file = File(path)
                if (file.delete() || !file.exists()) {
                    file.parent?.let { parents.add(it) }
                } else {
                    ok = false
                }
            }
            val root = rootPath()
            for (parent in parents) {
                var dir: File? = File(parent)
                while (dir != null && dir.path.length > root.length && dir.delete()) {
                    dir = dir.parentFile
                }
            }
            ok
        }

    suspend fun deleteDirectory(path: String): Boolean =
        withContext(Dispatchers.IO) { File(path).deleteRecursively() }
}
