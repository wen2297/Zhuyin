package com.zhuyin9grid.ime

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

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
 * - `idx_grid_code(grid_code, freq DESC)` for the layout the bundled DB was built with
 * - one `grid_code_<layout>` column + index per additional layout, created lazily
 *   on first use of that layout (see [ensureGridCodeColumnForLayout]); switching
 *   back to an already-created layout is O(1) and never rewrites the table.
 * - `idx_base_reading(base_reading, freq DESC)`
 * - `idx_first_char(first_char, freq DESC)`
 *
 * Concurrency: queries hold the read lock, layout-column creation / DB open /
 * close hold the write lock, so a query can never observe a half-populated
 * grid-code column or a half-switched active layout.
 */
class SqliteDictStore(context: Context) : DictLookup {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val rwLock = ReentrantReadWriteLock()

    /** Column currently used by [queryByGridCode]; only changed under the write lock. */
    @Volatile
    private var activeGridColumn: String = BASE_GRID_COLUMN

    /** Layout id whose codes live in the original `grid_code` column, if known. */
    @Volatile
    private var baseGridColumnLayout: String? = null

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
        rwLock.write {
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
                // The bundled DB's grid_code column holds one layout's codes
                // (meta 'layout' at build time; older builds overwrote it on
                // every switch and recorded the result in the same meta key).
                // Remember which layout it belongs to so we never overwrite it
                // again; other layouts get their own columns.
                baseGridColumnLayout = readMetaLocked(opened, META_GRID_CODE_LAYOUT)
                    ?: readMetaLocked(opened, META_LAYOUT)?.also { legacy ->
                        writeMetaLocked(opened, META_GRID_CODE_LAYOUT, legacy)
                    }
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

    private fun readMetaLocked(database: SQLiteDatabase, key: String): String? =
        runCatching {
            database.rawQuery("SELECT value FROM meta WHERE key = ? LIMIT 1", arrayOf(key)).use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()

    private fun writeMetaLocked(database: SQLiteDatabase, key: String, value: String) {
        database.compileStatement(
            "INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)"
        ).use { stmt ->
            stmt.bindString(1, key)
            stmt.bindString(2, value)
            stmt.executeInsert()
        }
    }

    private fun columnExistsLocked(database: SQLiteDatabase, column: String): Boolean =
        database.rawQuery("PRAGMA table_info(entries)", null).use { c ->
            val nameIdx = c.getColumnIndex("name")
            var found = false
            while (c.moveToNext()) {
                if (c.getString(nameIdx) == column) { found = true; break }
            }
            found
        }

    override fun queryByGridCode(code: String, limit: Int): List<DictHit> = rwLock.read {
        queryByGridCodeLocked(code, limit)
    }

    private fun queryByGridCodeLocked(code: String, limit: Int): List<DictHit> {
        if (code.isEmpty() || limit <= 0) return emptyList()
        val database = db ?: return emptyList()
        if (!database.isOpen) return emptyList()
        return runCatching {
            val out = ArrayList<DictHit>(minOf(limit, 32))
            // activeGridColumn is only ever BASE_GRID_COLUMN or a sanitized
            // grid_code_<layout> identifier built by gridColumnForLayout().
            database.rawQuery(
                "SELECT word, reading, freq FROM entries WHERE $activeGridColumn = ? ORDER BY freq DESC LIMIT ?",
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

    override fun queryByBaseReading(baseReading: String, limit: Int): List<DictHit> = rwLock.read {
        queryByBaseReadingLocked(baseReading, limit)
    }

    private fun queryByBaseReadingLocked(baseReading: String, limit: Int): List<DictHit> {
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

    override fun queryAssociations(firstChar: String, limit: Int): List<String> = rwLock.read {
        queryAssociationsLocked(firstChar, limit)
    }

    private fun queryAssociationsLocked(firstChar: String, limit: Int): List<String> {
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

    override fun totalCount(): Int = rwLock.read { totalCountLocked() }

    private fun totalCountLocked(): Int {
        val cached = cachedTotalCount
        if (cached > 0) return cached
        val database = db ?: return 0
        if (!database.isOpen) return 0
        return runCatching { readCountLocked(database).also { cachedTotalCount = it } }
            .getOrDefault(0)
    }

    override fun currentMetaLayout(): String? = rwLock.read {
        val database = db ?: return@read null
        if (!database.isOpen) return@read null
        readMetaLocked(database, META_LAYOUT)
    }

    /**
     * Makes [layoutId] the active grid layout without rewriting the table on
     * every switch.
     *
     * Design: each layout owns a grid-code column. The bundled DB's original
     * `grid_code` column belongs to whichever layout meta recorded at build /
     * last legacy rebuild time and is never overwritten again. Any other
     * layout gets a `grid_code_<layout>` column that is populated from
     * `base_reading` exactly once (first use of that layout, under the write
     * lock so concurrent queries block instead of reading half-populated
     * codes) and indexed. Switching between already-created layouts only
     * flips [activeGridColumn] — O(1), no UPDATE, no index churn.
     *
     * Trade-off: first use of a new layout still costs one full-table
     * populate + index build, and each extra layout adds a column+index to
     * the on-device DB (a few MB). Pre-computing all layouts into the bundled
     * asset would remove the first-use cost but inflates the APK for layouts
     * most users never enable; that is a packaging decision left for later.
     */
    fun ensureGridCodeColumnForLayout(layoutId: String, charToKeyMap: Map<Char, Char>): Boolean {
        rwLock.write {
            val database = db ?: return false
            if (!database.isOpen) return false

            val targetColumn = if (layoutId == baseGridColumnLayout) {
                BASE_GRID_COLUMN
            } else {
                gridColumnForLayout(layoutId)
            }
            if (activeGridColumn == targetColumn &&
                readMetaLocked(database, META_LAYOUT) == layoutId
            ) {
                return true
            }

            return try {
                if (targetColumn != BASE_GRID_COLUMN &&
                    !columnExistsLocked(database, targetColumn)
                ) {
                    populateGridColumnLocked(database, targetColumn, charToKeyMap)
                }
                writeMetaLocked(database, META_LAYOUT, layoutId)
                // Flip only after the column is fully populated and indexed,
                // still under the write lock: readers see old or new, never half.
                activeGridColumn = targetColumn
                true
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message ?: "索引建立失敗"}"
                android.util.Log.e(TAG, "Failed to prepare grid column for $layoutId: $lastError", t)
                false
            }
        }
    }

    /** Caller must hold the write lock. Creates, fills and indexes [column] in one transaction. */
    private fun populateGridColumnLocked(
        database: SQLiteDatabase,
        column: String,
        charToKeyMap: Map<Char, Char>
    ) {
        database.execSQL("ALTER TABLE entries ADD COLUMN $column TEXT")
        val batch = ArrayList<Pair<Long, String>>(REBUILD_BATCH_SIZE)
        val sb = StringBuilder(24)
        database.beginTransaction()
        try {
            database.compileStatement(
                "UPDATE entries SET $column = ? WHERE id = ?"
            ).use { stmt ->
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
                            if (batch.size >= REBUILD_BATCH_SIZE) flushBatch()
                        }
                    }
                }
                if (batch.isNotEmpty()) flushBatch()
            }
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_$column ON entries($column, freq DESC)"
        )
    }

    override fun close() {
        rwLock.write {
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
        private const val BASE_GRID_COLUMN = "grid_code"
        private const val META_LAYOUT = "layout"
        private const val META_GRID_CODE_LAYOUT = "grid_code_layout"

        /**
         * Builds a safe SQL identifier for a layout's grid-code column.
         * Layout ids come from ZhuyinEngineHolder.layoutMetaId (fixed enum
         * values), but sanitize anyway since the name is interpolated into SQL.
         */
        internal fun gridColumnForLayout(layoutId: String): String {
            val sanitized = layoutId.lowercase()
                .map { ch -> if (ch in 'a'..'z' || ch in '0'..'9' || ch == '_') ch else '_' }
                .joinToString("")
                .trim('_')
            require(sanitized.isNotEmpty()) { "Invalid layout id: $layoutId" }
            return "grid_code_$sanitized"
        }
    }
}
