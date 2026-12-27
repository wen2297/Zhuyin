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

    /** Batch variant: one round-trip for many codes (Viterbi edge prefetch). */
    fun queryByGridCodes(codes: Collection<String>, limit: Int = 12): Map<String, List<DictHit>> =
        codes.associateWith { queryByGridCode(it, limit) }

    /** Initials-only （首音簡拼） lookup: one key per syllable, first symbol only. */
    fun queryByInitialsCode(code: String, limit: Int = 40): List<DictHit> = emptyList()

    /** Corpus bigram score (capped PMI, 0 when unknown). */
    fun bigramScore(prevWord: String, nextWord: String): Double = 0.0

    /** On-device neural model score (0 when model not loaded / OOV). */
    fun neuralScore(prevWord: String, nextWord: String): Double = 0.0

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

    /** Column currently used by [queryByInitialsCode]; changed under write lock. */
    @Volatile
    private var activeInitialsColumn: String? = null

    // Small LRU caches: typing re-queries the same prefixes/spans constantly.
    private val gridQueryCache = object : LinkedHashMap<String, List<DictHit>>(1024, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<DictHit>>?) =
            size > 1024
    }
    private val bigramCache = object : LinkedHashMap<String, Double>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Double>?) =
            size > 512
    }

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
                // Read-mostly dictionary: bigger page cache + mmap so hot
                // index pages stay resident across keystrokes.
                runCatching {
                    opened.execSQL("PRAGMA cache_size = -8000")
                    opened.execSQL("PRAGMA mmap_size = 268435456")
                    opened.execSQL("PRAGMA temp_store = MEMORY")
                }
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
                ensureDerivedTablesLocked(opened)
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
        // Exact + partial-prefix queries repeat the same codes every
        // keystroke (yesterday's exact is today's prefix); serve from the
        // same LRU the batch path uses instead of hitting SQLite each time.
        val cacheKey = "$activeGridColumn|$code|$limit"
        synchronized(gridQueryCache) { gridQueryCache[cacheKey]?.let { return it } }
        val database = db ?: return emptyList()
        if (!database.isOpen) return emptyList()
        val result = runCatching {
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
        synchronized(gridQueryCache) { gridQueryCache[cacheKey] = result }
        return result
    }

    override fun queryByGridCodes(
        codes: Collection<String>,
        limit: Int
    ): Map<String, List<DictHit>> = rwLock.read {
        val distinct = codes.filter { it.isNotEmpty() }.distinct()
        if (distinct.isEmpty() || limit <= 0) return@read emptyMap()
        val database = db ?: return@read emptyMap()
        if (!database.isOpen) return@read emptyMap()
        val out = HashMap<String, List<DictHit>>(distinct.size * 2)
        val missing = ArrayList<String>()
        synchronized(gridQueryCache) {
            for (code in distinct) {
                val cached = gridQueryCache["$activeGridColumn|$code|$limit"]
                if (cached != null) out[code] = cached else missing.add(code)
            }
        }
        if (missing.isNotEmpty()) {
            runCatching {
                // One UNION ALL of per-code index lookups, each with its own
                // LIMIT. The previous single IN (...) query had no LIMIT:
                // short span codes match hundreds of rows, so SQLite sorted
                // thousands of rows through a temp B-tree and the cursor
                // walked all of them just to keep `limit` per code -- that
                // was the per-keystroke latency. Each branch here walks the
                // (code, freq DESC) index and stops at `limit` rows.
                val branch = "SELECT * FROM (SELECT ? AS qcode, word, reading, freq FROM entries " +
                    "WHERE $activeGridColumn = ? ORDER BY freq DESC LIMIT ?)"
                val sql = missing.joinToString(" UNION ALL ") { branch }
                val args = ArrayList<String>(missing.size * 3)
                for (code in missing) {
                    args.add(code); args.add(code); args.add(limit.toString())
                }
                val grouped = HashMap<String, MutableList<DictHit>>()
                database.rawQuery(sql, args.toTypedArray()).use { cursor ->
                    while (cursor.moveToNext()) {
                        val code = cursor.getString(0) ?: continue
                        val list = grouped.getOrPut(code) { ArrayList() }
                        if (list.size < limit) {
                            list.add(DictHit(cursor.getString(1), cursor.getString(2), cursor.getInt(3)))
                        }
                    }
                }
                synchronized(gridQueryCache) {
                    for (code in missing) {
                        val hits = grouped[code] ?: emptyList()
                        gridQueryCache["$activeGridColumn|$code|$limit"] = hits
                        out[code] = hits
                    }
                }
            }
        }
        out
    }

    override fun queryByInitialsCode(code: String, limit: Int): List<DictHit> = rwLock.read {
        val column = activeInitialsColumn ?: return@read emptyList()
        if (code.isEmpty() || limit <= 0) return@read emptyList()
        val cacheKey = "$column|$code|$limit"
        synchronized(gridQueryCache) { gridQueryCache[cacheKey]?.let { return@read it } }
        val database = db ?: return@read emptyList()
        if (!database.isOpen) return@read emptyList()
        val result = runCatching {
            val out = ArrayList<DictHit>(minOf(limit, 32))
            database.rawQuery(
                "SELECT word, reading, freq FROM entries WHERE $column = ? ORDER BY freq DESC LIMIT ?",
                arrayOf(code, limit.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    out.add(DictHit(cursor.getString(0), cursor.getString(1), cursor.getInt(2)))
                }
            }
            out
        }.getOrElse { emptyList() }
        synchronized(gridQueryCache) { gridQueryCache[cacheKey] = result }
        result
    }

    override fun neuralScore(prevWord: String, nextWord: String): Double =
        NeuralModel.get(appContext)?.score(prevWord, nextWord) ?: 0.0

    override fun bigramScore(prevWord: String, nextWord: String): Double {
        if (prevWord.isEmpty() || nextWord.isEmpty()) return 0.0
        val key = "$prevWord\t$nextWord"
        synchronized(bigramCache) { bigramCache[key]?.let { return it } }
        val score = rwLock.read {
            val database = db ?: return@read 0.0
            if (!database.isOpen) return@read 0.0
            runCatching {
                database.rawQuery(
                    "SELECT score FROM bigrams WHERE prev_word = ? AND next_word = ? LIMIT 1",
                    arrayOf(prevWord, nextWord)
                ).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getInt(0) / 100.0 else 0.0
                }
            }.getOrDefault(0.0)
        }
        synchronized(bigramCache) { bigramCache[key] = score }
        return score
    }

    /**
     * One-time derived data, built on device so the bundled DB asset stays
     * unchanged: corpus bigrams (from assets/bigrams.tsv, derived from the
     * lexicon itself by scripts/build_bigram.py) and per-entry initials
     * readings for 首音簡拼. Guarded by meta 'derived_version'.
     */
    private fun ensureDerivedTablesLocked(database: SQLiteDatabase) {
        val version = readMetaLocked(database, META_DERIVED_VERSION)?.toIntOrNull() ?: 0
        if (version >= DERIVED_VERSION) return
        runCatching {
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS bigrams (" +
                    "prev_word TEXT NOT NULL, next_word TEXT NOT NULL, score INTEGER NOT NULL, " +
                    "PRIMARY KEY (prev_word, next_word))"
            )
            database.beginTransaction()
            try {
                database.execSQL("DELETE FROM bigrams")
                database.compileStatement(
                    "INSERT OR REPLACE INTO bigrams (prev_word, next_word, score) VALUES (?, ?, ?)"
                ).use { stmt ->
                    for (asset in BIGRAM_ASSETS) {
                      appContext.assets.open(asset).bufferedReader().useLines { lines ->
                        for (line in lines) {
                            val parts = line.split('\t')
                            val score = if (parts.size == 3) parts[2].toLongOrNull() else null
                            if (score != null) {
                                stmt.clearBindings()
                                stmt.bindString(1, parts[0])
                                stmt.bindString(2, parts[1])
                                stmt.bindLong(3, score)
                                stmt.executeInsert()
                            }
                        }
                      }
                    }
                }
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
            if (!columnExistsLocked(database, INITIALS_READING_COLUMN)) {
                database.execSQL("ALTER TABLE entries ADD COLUMN $INITIALS_READING_COLUMN TEXT")
                populateInitialsReadingLocked(database)
            }
            insertSupplementaryLexiconLocked(database)
            writeMetaLocked(database, META_DERIVED_VERSION, DERIVED_VERSION.toString())
        }.onFailure {
            android.util.Log.e(TAG, "Derived tables build failed: ${it.message}", it)
        }
    }


    /**
     * Inserts self-authored supplementary entries (idioms, Taiwan
     * colloquial, places, food, farm terms, proper nouns) that the bundled
     * lexicon is missing. Existing (word, reading) rows are left untouched
     * so shipped frequencies never shift under the decoder tuning; eval
     * showed boosting existing rows hurts top-1, adding only missing rows
     * helps. All layout code columns that already exist are filled so the
     * new rows are reachable under every layout the user has enabled.
     */
    private fun insertSupplementaryLexiconLocked(database: SQLiteDatabase) {
        val columns = HashSet<String>()
        database.rawQuery("PRAGMA table_info(entries)", null).use { c ->
            val nameIdx = c.getColumnIndex("name")
            while (c.moveToNext()) columns.add(c.getString(nameIdx))
        }
        // Map each existing code column to the preset whose encoding it holds.
        val gridColumns = ArrayList<Pair<String, ZhuyinLayoutPreset>>()
        val initialsColumns = ArrayList<Pair<String, ZhuyinLayoutPreset>>()
        for (preset in ZhuyinLayoutPreset.entries) {
            val metaId = ZhuyinEngineHolder.layoutMetaId(preset)
            val gridCol = gridColumnForLayout(metaId)
            if (gridCol in columns) gridColumns.add(gridCol to preset)
            val initialsCol = initialsColumnForLayout(metaId)
            if (initialsCol in columns) initialsColumns.add(initialsCol to preset)
        }
        val basePreset = ZhuyinLayoutPreset.entries.firstOrNull {
            ZhuyinEngineHolder.layoutMetaId(it) == baseGridColumnLayout
        } ?: ZhuyinLayoutPreset.DEFAULT

        val extraCols = gridColumns.map { it.first } + initialsColumns.map { it.first } +
            listOf(INITIALS_READING_COLUMN).filter { it in columns }
        val colSql = (listOf(
            "word", "reading", "base_reading", "grid_code", "first_char", "freq"
        ) + extraCols).joinToString(", ")
        val placeholders = (listOf("?", "?", "?", "?", "?", "?") +
            extraCols.map { "?" }).joinToString(", ")

        database.beginTransaction()
        try {
            database.compileStatement(
                "INSERT INTO entries ($colSql) VALUES ($placeholders)"
            ).use { stmt ->
                appContext.assets.open(SUPPLEMENTARY_ASSET).bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (line.isBlank() || line.startsWith("#")) continue
                        val parts = line.split('\t')
                        if (parts.size != 3) continue
                        val word = parts[0]
                        val reading = parts[1]
                        val freq = parts[2].toLongOrNull() ?: continue
                        val exists = database.rawQuery(
                            "SELECT 1 FROM entries WHERE word = ? AND reading = ? LIMIT 1",
                            arrayOf(word, reading)
                        ).use { it.moveToFirst() }
                        if (exists) continue
                        val baseReading = reading.filter { it !in TONE_MARKS }
                        if (baseReading.isEmpty()) continue
                        val initials = initialsOf(word, reading)
                        var idx = 1
                        stmt.clearBindings()
                        stmt.bindString(idx++, word)
                        stmt.bindString(idx++, reading)
                        stmt.bindString(idx++, baseReading)
                        stmt.bindString(idx++, basePreset.encodeZhuyin(baseReading))
                        stmt.bindString(idx++, word.substring(0, 1))
                        stmt.bindLong(idx++, freq)
                        for ((_, preset) in gridColumns) {
                            stmt.bindString(idx++, preset.encodeZhuyin(baseReading))
                        }
                        for ((_, preset) in initialsColumns) {
                            stmt.bindString(idx++, preset.encodeZhuyin(initials))
                        }
                        if (INITIALS_READING_COLUMN in columns) {
                            stmt.bindString(idx, initials)
                        }
                        stmt.executeInsert()
                    }
                }
            }
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        synchronized(gridQueryCache) { gridQueryCache.clear() }
    }

    private fun initialsOf(word: String, reading: String): String {
        val syllables = ZhuyinEngine.splitSyllables(
            reading, word.codePointCount(0, word.length)
        ) ?: return ""
        return buildString(syllables.size) {
            for (syl in syllables) {
                if (syl.phonetic.isNotEmpty()) append(syl.phonetic[0])
            }
        }
    }

    private fun populateInitialsReadingLocked(database: SQLiteDatabase) {
        val batch = ArrayList<Pair<Long, String>>(REBUILD_BATCH_SIZE)
        database.beginTransaction()
        try {
            database.compileStatement(
                "UPDATE entries SET $INITIALS_READING_COLUMN = ? WHERE id = ?"
            ).use { stmt ->
                fun flushBatch() {
                    for ((id, initials) in batch) {
                        stmt.clearBindings()
                        stmt.bindString(1, initials)
                        stmt.bindLong(2, id)
                        stmt.executeUpdateDelete()
                    }
                    batch.clear()
                }
                database.rawQuery("SELECT id, word, reading FROM entries", null).use { cursor ->
                    while (cursor.moveToNext()) {
                        val word = cursor.getString(1)
                        val reading = cursor.getString(2)
                        val syllables = ZhuyinEngine.splitSyllables(
                            reading,
                            word.codePointCount(0, word.length)
                        ) ?: continue
                        val initials = buildString(syllables.size) {
                            for (syl in syllables) {
                                if (syl.phonetic.isNotEmpty()) append(syl.phonetic[0])
                            }
                        }
                        if (initials.isNotEmpty()) {
                            batch.add(cursor.getLong(0) to initials)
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
    }

    /**
     * Lazily creates (once) and activates the initials-code column for a
     * layout, mirroring [ensureGridCodeColumnForLayout].
     */
    fun ensureInitialsColumnForLayout(layoutId: String, charToKeyMap: Map<Char, Char>): Boolean {
        rwLock.write {
            val database = db ?: return false
            if (!database.isOpen) return false
            if (!columnExistsLocked(database, INITIALS_READING_COLUMN)) return false
            val targetColumn = initialsColumnForLayout(layoutId)
            if (activeInitialsColumn == targetColumn) return true
            return try {
                if (!columnExistsLocked(database, targetColumn)) {
                    populateCodeColumnLocked(
                        database, targetColumn, INITIALS_READING_COLUMN, charToKeyMap
                    )
                }
                activeInitialsColumn = targetColumn
                true
            } catch (t: Throwable) {
                android.util.Log.e(TAG, "Failed to prepare initials column: ${t.message}", t)
                false
            }
        }
    }

    override fun queryByBaseReading(baseReading: String, limit: Int): List<DictHit> = rwLock.read {
        queryByBaseReadingLocked(baseReading, limit)
    }

    private fun queryByBaseReadingLocked(baseReading: String, limit: Int): List<DictHit> {
        if (baseReading.isEmpty() || limit <= 0) return emptyList()
        val cacheKey = "base|$baseReading|$limit"
        synchronized(gridQueryCache) { gridQueryCache[cacheKey]?.let { return it } }
        val database = db ?: return emptyList()
        if (!database.isOpen) return emptyList()
        val result = runCatching {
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
        synchronized(gridQueryCache) { gridQueryCache[cacheKey] = result }
        return result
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
                    populateCodeColumnLocked(database, targetColumn, "base_reading", charToKeyMap)
                }
                writeMetaLocked(database, META_LAYOUT, layoutId)
                // Flip only after the column is fully populated and indexed,
                // still under the write lock: readers see old or new, never half.
                activeGridColumn = targetColumn
                synchronized(gridQueryCache) { gridQueryCache.clear() }
                true
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message ?: "索引建立失敗"}"
                android.util.Log.e(TAG, "Failed to prepare grid column for $layoutId: $lastError", t)
                false
            }
        }
    }

    /** Caller must hold the write lock. Creates, fills and indexes [column] in one transaction. */
    private fun populateCodeColumnLocked(
        database: SQLiteDatabase,
        column: String,
        sourceColumn: String,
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
                database.rawQuery("SELECT id, $sourceColumn FROM entries", null).use { cursor ->
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(0)
                        val baseReading = cursor.getString(1) ?: continue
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
        private const val META_DERIVED_VERSION = "derived_version"
        private const val DERIVED_VERSION = 2
        private val BIGRAM_ASSETS = listOf(
            "bigrams.tsv", "bigrams_2.tsv", "bigrams_3.tsv",
            "bigrams_4.tsv", "bigrams_5.tsv", "bigrams_6.tsv"
        )
        private const val SUPPLEMENTARY_ASSET = "supplementary_lexicon.tsv"
        private const val INITIALS_READING_COLUMN = "initials_reading"
        private val TONE_MARKS = setOf('ˊ', 'ˇ', 'ˋ', '˙', 'ˉ')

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

        internal fun initialsColumnForLayout(layoutId: String): String =
            "initials_" + gridColumnForLayout(layoutId).removePrefix("grid_code_")
    }
}
