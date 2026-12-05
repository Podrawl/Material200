package me.zhanghai.android.files.recents

import android.content.Context
import android.database.sqlite.SQLiteDatabase

/** A single changed (or listed) file. */
class Entry(
    val path: String,
    val parent: String,
    val size: Long,
    val time: Long,
    val type: Int
)

/**
 * One row in the list: either a file, or a folder standing for many files (a "group").
 *
 * For a history/recent group, [children] holds the files that make it up. For a folder in the
 * "largest" view, [wholeDir] is true and the folder is browsed/deleted as a whole.
 */
class Item(
    val path: String,
    val isDir: Boolean,
    val count: Int,
    val size: Long,
    val time: Long,
    val type: Int,
    val children: List<Entry> = emptyList(),
    val wholeDir: Boolean = false
) {
    val key: String
        get() = "$type|$path"
}

object RecentsRepository {
    const val TYPE_NONE = -1
    const val TYPE_ALL = -1

    /** Leftover files in one folder are shown as a single row from this many files up. */
    private const val MIN_FILES_FOR_PARENT_GROUP = 5

    fun lastScanTime(context: Context): Long =
        RecentsScanner.getMeta(db(context), "last_scan")?.toLongOrNull() ?: 0

    fun baselineTime(context: Context): Long =
        RecentsScanner.getMeta(db(context), "baseline_time")?.toLongOrNull() ?: 0

    /** Files whose modification date is within the period, grouped by folder. */
    fun loadRecent(context: Context, sinceMillis: Long): List<Item> {
        val db = db(context)
        val root = RecentsScanner.rootPath()
        val entries = ArrayList<Entry>()
        db.rawQuery(
            "SELECT path, parent, size, mtime FROM files WHERE mtime >= ?",
            arrayOf(sinceMillis.toString())
        ).use {
            while (it.moveToNext()) {
                entries.add(Entry(it.getString(0), it.getString(1), it.getLong(2), it.getLong(3),
                    TYPE_NONE))
            }
        }
        return group(entries, TYPE_NONE, buildTotals(db, root), root)
    }

    /** New/modified/deleted files detected since [sinceMillis], grouped by folder and type. */
    fun loadHistory(context: Context, sinceMillis: Long, typeFilter: Int): List<Item> {
        val db = db(context)
        val root = RecentsScanner.rootPath()
        val byType = HashMap<Int, ArrayList<Entry>>()
        val seen = HashSet<String>()
        val sql = "SELECT path, parent, size, time, type FROM events WHERE time >= ?" +
            (if (typeFilter != TYPE_ALL) " AND type = $typeFilter" else "") +
            " ORDER BY time DESC"
        db.rawQuery(sql, arrayOf(sinceMillis.toString())).use {
            while (it.moveToNext()) {
                val type = it.getInt(4)
                val path = it.getString(0)
                // Keep only the latest event of each kind per file.
                if (!seen.add("$type|$path")) {
                    continue
                }
                byType.getOrPut(type) { ArrayList() }.add(
                    Entry(path, it.getString(1), it.getLong(2), it.getLong(3), type)
                )
            }
        }
        if (byType.isEmpty()) {
            return emptyList()
        }
        val totals = buildTotals(db, root)
        val items = ArrayList<Item>()
        for ((type, entries) in byType) {
            items.addAll(group(entries, type, totals, root))
        }
        return items
    }

    /** Subfolders (with total size) and files directly inside [dir], from the last snapshot. */
    fun loadDirectory(context: Context, dir: String): List<Item> {
        val db = db(context)
        val root = RecentsScanner.rootPath()
        // path -> [count, size, newest mtime], rolled up to every ancestor.
        val stats = HashMap<String, LongArray>()
        db.rawQuery(
            "SELECT parent, COUNT(*), SUM(size), MAX(mtime) FROM files GROUP BY parent", null
        ).use {
            while (it.moveToNext()) {
                var current = it.getString(0)
                val count = it.getLong(1)
                val size = it.getLong(2)
                val mtime = it.getLong(3)
                while (current.length > root.length) {
                    val stat = stats.getOrPut(current) { LongArray(3) }
                    stat[0] += count
                    stat[1] += size
                    if (mtime > stat[2]) {
                        stat[2] = mtime
                    }
                    val index = current.lastIndexOf('/')
                    if (index < 0) {
                        break
                    }
                    current = current.substring(0, index)
                }
            }
        }
        val items = ArrayList<Item>()
        for ((path, stat) in stats) {
            if (path.substringBeforeLast('/') == dir) {
                items.add(
                    Item(path, true, stat[0].toInt(), stat[1], stat[2], TYPE_NONE,
                        wholeDir = true)
                )
            }
        }
        db.rawQuery(
            "SELECT path, size, mtime FROM files WHERE parent = ?", arrayOf(dir)
        ).use {
            while (it.moveToNext()) {
                items.add(Item(it.getString(0), false, 1, it.getLong(1), it.getLong(2), TYPE_NONE))
            }
        }
        items.sortByDescending { it.size }
        return items
    }

    private fun db(context: Context): SQLiteDatabase =
        RecentsDatabase.get(context).readableDatabase

    /** Number of files currently under each folder (rolled up to every ancestor below root). */
    private fun buildTotals(db: SQLiteDatabase, root: String): HashMap<String, Int> {
        val totals = HashMap<String, Int>()
        db.rawQuery("SELECT parent, COUNT(*) FROM files GROUP BY parent", null).use {
            while (it.moveToNext()) {
                addToAncestors(totals, it.getString(0), it.getInt(1), root)
            }
        }
        return totals
    }

    private fun addToAncestors(map: HashMap<String, Int>, start: String, n: Int, root: String) {
        var dir = start
        while (dir.length > root.length) {
            map[dir] = (map[dir] ?: 0) + n
            val index = dir.lastIndexOf('/')
            if (index < 0) {
                break
            }
            dir = dir.substring(0, index)
        }
    }

    /**
     * Collapses entries into folder rows. The topmost folder in which (almost) every file changed
     * becomes one row. Remaining files are grouped by their folder when there are many of them,
     * otherwise listed one by one.
     */
    private fun group(
        entries: List<Entry>,
        type: Int,
        totals: Map<String, Int>,
        root: String
    ): List<Item> {
        if (entries.isEmpty()) {
            return emptyList()
        }
        val changed = HashMap<String, Int>()
        for (entry in entries) {
            addToAncestors(changed, entry.parent, 1, root)
        }
        val candidateCache = HashMap<String, Boolean>()
        fun isCandidate(dir: String): Boolean =
            candidateCache.getOrPut(dir) {
                val changedCount = changed[dir] ?: 0
                if (changedCount < 2) {
                    false
                } else {
                    val current = totals[dir] ?: 0
                    val total = if (type == RecentsScanner.TYPE_DELETED) {
                        current + changedCount
                    } else {
                        maxOf(current, changedCount)
                    }
                    changedCount * 10L >= total * 9L
                }
            }

        fun topCandidate(parent: String): String? {
            var found: String? = null
            var dir = parent
            while (dir.length > root.length) {
                if (isCandidate(dir)) {
                    found = dir
                }
                val index = dir.lastIndexOf('/')
                if (index < 0) {
                    break
                }
                dir = dir.substring(0, index)
            }
            return found
        }

        val groups = LinkedHashMap<String, ArrayList<Entry>>()
        val leftover = ArrayList<Entry>()
        for (entry in entries) {
            val top = topCandidate(entry.parent)
            if (top != null) {
                groups.getOrPut(top) { ArrayList() }.add(entry)
            } else {
                leftover.add(entry)
            }
        }
        val items = ArrayList<Item>()
        for ((dir, list) in groups) {
            items.add(groupItem(dir, list, type))
        }
        for ((dir, list) in leftover.groupBy { it.parent }) {
            if (list.size >= MIN_FILES_FOR_PARENT_GROUP) {
                items.add(groupItem(dir, list, type))
            } else {
                for (entry in list) {
                    items.add(Item(entry.path, false, 1, entry.size, entry.time, type))
                }
            }
        }
        return items
    }

    private fun groupItem(dir: String, list: List<Entry>, type: Int): Item {
        var size = 0L
        var time = 0L
        for (entry in list) {
            size += entry.size
            if (entry.time > time) {
                time = entry.time
            }
        }
        return Item(dir, true, list.size, size, time, type, children = list)
    }
}
