package com.zhuyin9grid.ime

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.io.FileOutputStream

/**
 * Lightweight row projection returned directly from SQLite B-Tree indexes.
 */
data class DictHit(
    val word: String,
    val reading: String,
    val freq: Int
)

/**
 * Minimal query interface shared between on-device [SqliteDictStore] and JVM unit tests.
 */
interface DictLookup {
    fun queryByGridCode(code: String, limit: Int = 40): List<DictHit>
    fun queryByBaseReading(baseReading: String, limit: Int = 40): List<DictHit>
    fun queryAssociations(firstChar: String, limit: Int = 15): List<String>
    fun totalCount(): Int
    fun currentMetaLayout(): String? = null
    fun close() {}
}

/**
 * On-device SQLite dictionary store backed by `assets/zhuyin_dict.db`.
 * Keeps zero full-table structures in JVM heap (< 5 MB RAM) and queries directly via B-Tree indexes:
 * - `idx_grid_code(grid_code, freq DESC)`
 * - `idx_base_reading(base_reading, freq DESC)`
 * - `idx_first_char(first_char, freq DESC)`
 */
class SqliteDictStore(context: Context) : DictLookup {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    @Volatile
    private var db: SQLiteDatabase? = null

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    private var cachedTotalCount: Int = 0

    val isReady: Boolean
        get() = db != null && db?.isOpen == true

    fun ensureDatabaseReady(): Boolean {
        synchronized(lock) {
            val current = db
            if (current != null && current.isOpen) {
                return true
            }
            return try {
                val dbFile = appContext.getDatabasePath(DB_NAME)
                dbFile.parentFile?.mkdirs()

                val installedVersion = prefs.getInt(KEY_DICT_DB_VERSION, 0)
                if (!dbFile.exists() || dbFile.length() == 0L || installedVersion != DICT_DB_VERSION) {
                    copyAssetDatabase(dbFile)
                    prefs.edit().putInt(KEY_DICT_DB_VERSION, DICT_DB_VERSION).apply()
                }

                val opened = SQLiteDatabase.openDatabase(
                    dbFile.path,
                    null,
                    SQLiteDatabase.OPEN_READWRITE
                )
                runCatching { opened.enableWriteAheadLogging() }
                db = opened
                cachedTotalCount = readCountLocked(opened)
                lastError = null
                true
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message ?: "SQLite 初始化失敗"}"
                android.util.Log.e(TAG, "Failed to open $DB_NAME: $lastError", t)
                false
            }
        }
    }

    private fun copyAssetDatabase(targetFile: File) {
        val tempFile = File(targetFile.parentFile, "$DB_NAME.tmp")
        if (tempFile.exists()) tempFile.delete()
        appContext.assets.open(DB_NAME).use { input ->
            FileOutputStream(tempFile).use { output ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                }
                output.flush()
            }
        }
        if (targetFile.exists()) targetFile.delete()
        if (!tempFile.renameTo(targetFile)) {
            tempFile.copyTo(targetFile, overwrite = true)
            tempFile.delete()
        }
    }

    private fun readCountLocked(database: SQLiteDatabase): Int {
        database.rawQuery("SELECT value FROM meta WHERE key = 'count' LIMIT 1", null).use { c ->
            if (c.moveToFirst()) {
                c.getString(0)?.toIntOrNull()?.let { return it }
            }
        }
        database.rawQuery("SELECT COUNT(*) FROM entries", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    override fun queryByGridCode(code: String, limit: Int): List<DictHit> {
        if (code.isEmpty() || limit <= 0) return emptyList()
        val database = db ?: return emptyList()
        if (!database.isOpen) return emptyList()
        return runCatching {
            val out = ArrayList<DictHit>(minOf(limit, 32))
            database.rawQuery(
                "SELECT word, reading, freq FROM entries WHERE grid_code = ? ORDER BY freq DESC LIMIT ?",
                arrayOf(code, limit.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    out.add(
                        DictHit(
                            word = cursor.getString(0),
                            reading = cursor.getString(1),
                            freq = cursor.getInt(2)
                        )
                    )
                }
            }
            out
        }.getOrElse { emptyList() }
    }

    override fun queryByBaseReading(baseReading: String, limit: Int): List<DictHit> {
        if (baseReading.isEmpty() || limit <= 0) return emptyList()
        val database = db ?: return emptyList()
        if (!database.isOpen) return emptyList()
        return runCatching {
            val out = ArrayList<DictHit>(minOf(limit, 32))
            database.rawQuery(
                "SELECT word, reading, freq FROM entries WHERE base_reading = ? ORDER BY freq DESC LIMIT ?",
                arrayOf(baseReading, limit.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    out.add(
                        DictHit(
                            word = cursor.getString(0),
                            reading = cursor.getString(1),
                            freq = cursor.getInt(2)
                        )
                    )
                }
            }
            out
        }.getOrElse { emptyList() }
    }

    override fun queryAssociations(firstChar: String, limit: Int): List<String> {
        if (firstChar.isEmpty() || limit <= 0) return emptyList()
        val database = db ?: return emptyList()
        if (!database.isOpen) return emptyList()
        val key = firstChar.substring(0, 1)
        return runCatching {
            val out = ArrayList<String>(limit)
            val seen = HashSet<String>(limit * 2)
            database.rawQuery(
                "SELECT word FROM entries WHERE first_char = ? AND length(word) > 1 ORDER BY freq DESC LIMIT ?",
                arrayOf(key, (limit * 2).toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val word = cursor.getString(0)
                    val continuation = if (word.startsWith(firstChar) && word.length > firstChar.length) {
                        word.substring(firstChar.length)
                    } else if (word.length > 1) {
                        word.substring(1)
                    } else {
                        continue
                    }
                    if (continuation.isNotEmpty() && seen.add(continuation)) {
                        out.add(continuation)
                        if (out.size >= limit) break
                    }
                }
            }
            out
        }.getOrElse { emptyList() }
    }

    override fun totalCount(): Int {
        val cached = cachedTotalCount
        if (cached > 0) return cached
        val database = db ?: return 0
        if (!database.isOpen) return 0
        return runCatching { readCountLocked(database).also { cachedTotalCount = it } }
            .getOrDefault(0)
    }

    override fun currentMetaLayout(): String? {
        val database = db ?: return null
        if (!database.isOpen) return null
        return runCatching {
            database.rawQuery("SELECT value FROM meta WHERE key = 'layout' LIMIT 1", null).use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    /**
     * Re-encodes `entries.grid_code` for a different 9-grid layout preset inside a single
     * SQLite transaction without ever loading the full dictionary into JVM heap.
     */
    fun rebuildGridCodeForLayout(layoutId: String, charToKeyMap: Map<Char, Char>): Boolean {
        synchronized(lock) {
            val database = db ?: return false
            if (!database.isOpen) return false
            if (currentMetaLayout() == layoutId) return true

            val batch = ArrayList<Pair<Long, String>>(REBUILD_BATCH_SIZE)
            val sb = StringBuilder(24)

            return try {
                database.beginTransaction()
                try {
                    val updateStmt = database.compileStatement(
                        "UPDATE entries SET grid_code = ? WHERE id = ?"
                    )
                    updateStmt.use { stmt ->
                        fun flushBatch() {
                            for ((id, code) in batch) {
                                stmt.clearBindings()
                                stmt.bindString(1, code)
                                stmt.bindLong(2, id)
                                stmt.executeUpdateDelete()
                            }
                            batch.clear()
                        }

                        database.rawQuery("SELECT id, base_reading FROM entries", null).use { cursor ->
                            while (cursor.moveToNext()) {
                                val id = cursor.getLong(0)
                                val baseReading = cursor.getString(1)
                                sb.setLength(0)
                                for (ch in baseReading) {
                                    charToKeyMap[ch]?.let { sb.append(it) }
                                }
                                if (sb.isNotEmpty()) {
                                    batch.add(id to sb.toString())
                                    if (batch.size >= REBUILD_BATCH_SIZE) {
                                        flushBatch()
                                    }
                                }
                            }
                        }
                        if (batch.isNotEmpty()) {
                            flushBatch()
                        }
                    }

                    database.compileStatement(
                        "INSERT OR REPLACE INTO meta (key, value) VALUES ('layout', ?)"
                    ).use { metaStmt ->
                        metaStmt.bindString(1, layoutId)
                        metaStmt.executeInsert()
                    }
                    database.setTransactionSuccessful()
                } finally {
                    database.endTransaction()
                }
                true
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message ?: "索引重建失敗"}"
                android.util.Log.e(TAG, "Failed to rebuild grid_code for $layoutId: $lastError", t)
                false
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            runCatching { db?.close() }
            db = null
        }
    }

    companion object {
        private const val TAG = "SqliteDictStore"
        const val DB_NAME = "zhuyin_dict.db"
        const val DICT_DB_VERSION = 1
        private const val COPY_BUFFER_BYTES = 8192
        private const val REBUILD_BATCH_SIZE = 1000
        private const val PREFS_NAME = "zhuyin9grid_ime_prefs"
        private const val KEY_DICT_DB_VERSION = "dict_db_version"
    }
}
