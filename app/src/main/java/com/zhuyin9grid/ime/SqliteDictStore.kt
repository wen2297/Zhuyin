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

    /** Batch initials-code lookup for compositional abbreviation decoding. */
    fun queryByInitialsCodes(codes: Collection<String>, limit: Int = 16): Map<String, List<DictHit>> =
        codes.associateWith { queryByInitialsCode(it, limit) }

    /** Corpus bigram score (capped PMI, 0 when unknown). */
    fun bigramScore(prevWord: String, nextWord: String): Double = 0.0

    /** On-device neural model score (0 when model not loaded / OOV). */
    fun neuralScore(prevWord: String, nextWord: String): Double = 0.0

    /** Multi-word recency-weighted context-window neural rerank score. */
    fun neuralContextWindowScore(
        contextTokens: List<String>,
        candidateTokens: List<String>
    ): Double = 0.0

    /**
     * Prefix-completion hits: entries whose grid code is longer than
     * [prefix] and starts with it, most frequent first. This is the
     * incremental-prediction path: candidates appear before the user
     * finishes typing the word.
     */
    fun queryByGridCodePrefix(prefix: String, limit: Int = 60): List<DictHit> = emptyList()

    /** Corpus-bigram next words for [prevWord], best PMI score first. */
    fun queryBigramNext(prevWord: String, limit: Int = 80): List<Pair<String, Double>> =
        emptyList()

    /** Neural-model predicted next words for [prevWord], best score first. */
    fun neuralTopNext(
        prevWord: String,
        limit: Int = 60,
        shouldContinue: () -> Boolean = { true }
    ): List<Pair<String, Double>> = emptyList()

    /** Highest dictionary frequency for [word] (0 when unknown). */
    fun queryWordFreq(word: String): Int = 0

    /** Batch [queryWordFreq]: one round-trip for association reranking. */
    fun queryWordFreqs(words: Collection<String>): Map<String, Int> =
        words.associateWith { queryWordFreq(it) }

    fun queryByBaseReading(baseReading: String, limit: Int = 40): List<DictHit>

    /** Batch variant for 41-key Viterbi span prefetch / partial prefixes. */
    fun queryByBaseReadings(
        readings: Collection<String>,
        limit: Int = 12
    ): Map<String, List<DictHit>> =
        readings.associateWith { queryByBaseReading(it, limit) }

    /**
     * Reading-prefix completions for exact-symbol (41-key / flick) input:
     * entries whose toneless reading is longer than [prefix] and starts
     * with it, most frequent first. This is 打一半自動補完整注音.
     */
    fun queryByBaseReadingPrefix(prefix: String, limit: Int = 48): List<DictHit> =
        emptyList()

    /** Exact-symbol initials lookup: first symbol of each syllable, e.g. ㄋㄏ -> 你好. */
    fun queryByInitialsReading(initials: String, limit: Int = 40): List<DictHit> =
        emptyList()

    /** Batch exact-symbol initials lookup for compositional abbreviation decoding. */
    fun queryByInitialsReadings(
        initials: Collection<String>,
        limit: Int = 16
    ): Map<String, List<DictHit>> =
        initials.associateWith { queryByInitialsReading(it, limit) }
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

    /**
     * Serializes layout-column creation and derived-table builds against
     * each other (both ALTER / insert into entries) without blocking
     * queries: readers only take [rwLock], which chunked builders release
     * between chunks so a first-run build never stalls typing.
     */
    private val layoutMutex = Any()

    private val derivedBuildRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val derivedCallbacks = ArrayList<() -> Unit>()

    /** Cached once loaded; avoids NeuralModel's synchronized get() per pair. */
    @Volatile
    private var cachedNeuralModel: NeuralModel? = null

    /**
     * In-memory corpus-bigram index (see [CorpusBigramIndex]). Loaded on
     * a background thread once the derived bigram table exists; until
     * then bigram lookups fall back to SQL point queries. Once loaded,
     * decode transitions never touch SQLite for bigram scores.
     */
    @Volatile
    private var bigramIndex: CorpusBigramIndex? = null
    private val bigramIndexLoading = java.util.concurrent.atomic.AtomicBoolean(false)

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

    /**
     * Invoked on a background thread whenever an asynchronous index or the
     * in-memory bigram index becomes ready so callers can invalidate stale
     * query caches and re-rank active composing candidates.
     */
    @Volatile
    var onIndexReady: (() -> Unit)? = null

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
    private val bigramCache = object : LinkedHashMap<String, Double>(4096, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Double>?) =
            size > 4096
    }
    private val bigramNextCache =
        object : LinkedHashMap<String, List<Pair<String, Double>>>(256, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, List<Pair<String, Double>>>?
            ) = size > 256
        }
    private val wordFreqCache = object : LinkedHashMap<String, Int>(1024, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?) =
            size > 1024
    }

    /**
     * Opens the dictionary DB. With [deferDerivedTables] the one-time
     * derived-data build (corpus bigrams, initials readings, supplementary
     * lexicon) is NOT done here: the caller schedules
     * [ensureDerivedTablesAsync] after the first frame so opening the
     * keyboard never waits on ~300k bigram inserts. Queries work before
     * the derived build finishes (bigram/initials simply return empty).
     */
    fun ensureDatabaseReady(deferDerivedTables: Boolean = false): Boolean {
        val opened = rwLock.write {
            val current = db
            if (current != null && current.isOpen) {
                return@write true
            }
            try {
                val dbFile = appContext.getDatabasePath(DB_NAME)
                dbFile.parentFile?.mkdirs()

                val installedVersion = prefs.getInt(KEY_DICT_DB_VERSION, 0)
                if (!dbFile.exists() || dbFile.length() == 0L || installedVersion != DICT_DB_VERSION) {
                    copyAssetDatabase(dbFile)
                    prefs.edit().putInt(KEY_DICT_DB_VERSION, DICT_DB_VERSION).apply()
                }

                val openedDb = SQLiteDatabase.openDatabase(
                    dbFile.path,
                    null,
                    SQLiteDatabase.OPEN_READWRITE
                )
                runCatching { openedDb.enableWriteAheadLogging() }
                // Read-mostly dictionary: bigger page cache + mmap so hot
                // index pages stay resident across keystrokes.
                runCatching {
                    openedDb.execSQL("PRAGMA cache_size = -8000")
                    openedDb.execSQL("PRAGMA mmap_size = 268435456")
                    openedDb.execSQL("PRAGMA temp_store = MEMORY")
                }
                db = openedDb
                // The bundled DB's grid_code column holds one layout's codes
                // (meta 'layout' at build time; older builds overwrote it on
                // every switch and recorded the result in the same meta key).
                // Remember which layout it belongs to so we never overwrite it
                // again; other layouts get their own columns.
                baseGridColumnLayout = readMetaLocked(openedDb, META_GRID_CODE_LAYOUT)
                    ?: readMetaLocked(openedDb, META_LAYOUT)?.also { legacy ->
                        writeMetaLocked(openedDb, META_GRID_CODE_LAYOUT, legacy)
                    }
                cachedTotalCount = readCountLocked(openedDb)
                // Check if idx_initials_reading is already pre-built in the bundled DB
                // so 41-key abbreviation works synchronously from the very first keystroke.
                if (!initialsReadingIndexReady) {
                    runCatching {
                        openedDb.rawQuery(
                            "SELECT 1 FROM sqlite_master WHERE type='index' " +
                                "AND name='idx_initials_reading'",
                            null
                        ).use { if (it.moveToFirst()) initialsReadingIndexReady = true }
                    }
                }
                lastError = null
                true
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message ?: "SQLite 初始化失敗"}"
                android.util.Log.e(TAG, "Failed to open $DB_NAME: $lastError", t)
                false
            }
        }
        if (opened && !deferDerivedTables) {
            ensureDerivedTables()
        }
        return opened
    }

    /** True once derived tables match [DERIVED_VERSION]. */
    fun isDerivedReady(): Boolean = rwLock.read {
        val database = db ?: return@read false
        if (!database.isOpen) return@read false
        (readMetaLocked(database, META_DERIVED_VERSION)?.toIntOrNull() ?: 0) >= DERIVED_VERSION
    }

    /**
     * Runs the derived-table build on a low-priority daemon thread, chunked
     * so queries interleave between chunks. [onDone] fires on that thread
     * (also when a build was already running or already complete).
     */
    fun ensureDerivedTablesAsync(onDone: (() -> Unit)? = null) {
        if (onDone != null) {
            synchronized(derivedCallbacks) { derivedCallbacks.add(onDone) }
        }
        if (isDerivedReady()) {
            ensureSupplementaryCurrentAsync()
            ensureWordIndexAsync()
            loadBigramIndexAsync()
            drainDerivedCallbacks()
            return
        }
        if (!derivedBuildRunning.compareAndSet(false, true)) return
        BG_EXECUTOR.execute {
            try {
                android.os.Process.setThreadPriority(
                    android.os.Process.THREAD_PRIORITY_BACKGROUND
                )
                ensureDerivedTablesLockedChunked()
            } finally {
                derivedBuildRunning.set(false)
                drainDerivedCallbacks()
            }
        }
    }

    private fun drainDerivedCallbacks() {
        val callbacks = synchronized(derivedCallbacks) {
            val copy = derivedCallbacks.toList()
            derivedCallbacks.clear()
            copy
        }
        for (cb in callbacks) runCatching { cb() }
    }

    /** Synchronous derived build (settings screen / tests). Chunked internally. */
    fun ensureDerivedTables(): Boolean {
        if (isDerivedReady()) return true
        if (!derivedBuildRunning.compareAndSet(false, true)) {
            // Another thread is building; do not block the caller on it.
            return false
        }
        return try {
            ensureDerivedTablesLockedChunked()
        } finally {
            derivedBuildRunning.set(false)
            drainDerivedCallbacks()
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
    ): Map<String, List<DictHit>> =
        queryByCodesBatch(activeGridColumn, activeGridColumn, codes, limit)

    override fun queryByBaseReadings(
        readings: Collection<String>,
        limit: Int
    ): Map<String, List<DictHit>> =
        // Cache prefix matches queryByBaseReadingLocked's "base|..." keys
        // so single and batch lookups share entries.
        queryByCodesBatch("base_reading", "base", readings, limit)

    /**
     * One UNION ALL of per-code index lookups, each with its own LIMIT.
     * The previous single IN (...) query had no LIMIT: short span codes
     * match hundreds of rows, so SQLite sorted thousands of rows through
     * a temp B-tree and the cursor walked all of them just to keep
     * `limit` per code -- that was the per-keystroke latency. Each branch
     * here walks the (code, freq DESC) covering index and stops at
     * `limit` rows. [column] is an internal sanitized identifier only.
     */
    private fun queryByCodesBatch(
        column: String,
        cachePrefix: String,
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
                val cached = gridQueryCache["$cachePrefix|$code|$limit"]
                if (cached != null) out[code] = cached else missing.add(code)
            }
        }
        if (missing.isNotEmpty()) {
            runCatching {
                val branch = "SELECT * FROM (SELECT ? AS qcode, word, reading, freq FROM entries " +
                    "WHERE $column = ? ORDER BY freq DESC LIMIT ?)"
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
                        gridQueryCache["$cachePrefix|$code|$limit"] = hits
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

    override fun queryByInitialsCodes(
        codes: Collection<String>,
        limit: Int
    ): Map<String, List<DictHit>> {
        val column = activeInitialsColumn ?: return emptyMap()
        // Same cache keys as the single-code lookup above.
        return queryByCodesBatch(column, column, codes, limit)
    }

    override fun neuralScore(prevWord: String, nextWord: String): Double {
        val model = cachedNeuralModel ?: NeuralModel.get(appContext)?.also {
            cachedNeuralModel = it
        } ?: return 0.0
        return model.score(prevWord, nextWord)
    }

    override fun neuralContextWindowScore(
        contextTokens: List<String>,
        candidateTokens: List<String>
    ): Double {
        val model = cachedNeuralModel ?: NeuralModel.get(appContext)?.also {
            cachedNeuralModel = it
        } ?: return 0.0
        return model.scoreContextWindow(contextTokens, candidateTokens)
    }

    /**
     * Triggers the neural model load now (its own background thread) instead
     * of on the first decode that has a previous word, where the load would
     * compete with the first keystrokes. Call after the first frame.
     */
    fun prewarmNeuralModel() {
        if (cachedNeuralModel == null) {
            cachedNeuralModel = NeuralModel.get(appContext)
        }
    }

    /**
     * Warms the SQLite page cache + query LRU for [codes] (first-key codes
     * and the user's most-used words) so the first real keystrokes do not
     * pay cold-cache index walks. Chunked with yields; call from a
     * low-priority background thread after the first frame.
     */
    fun prewarmGridCodes(codes: Collection<String>, limit: Int = 40) {
        var sinceYield = 0
        for (code in codes) {
            if (code.isEmpty()) continue
            queryByGridCode(code, limit)
            if (++sinceYield >= PREWARM_CHUNK) {
                sinceYield = 0
                Thread.sleep(1)
            }
        }
    }

    /**
     * Prewarm prefix-completion cache: the first two keys of a burst hit
     * the widest prefix ranges (grid 2-key up to ~10k rows, base 1-symbol
     * up to ~12k; desktop p95 ~0.8-1.0ms cold, phone several x). Warming
     * every 2-key grid prefix and 1-symbol base prefix on the background
     * prewarm thread makes the first burst of a session cache-hot.
     * Chunked with sleeps; gridQueryCache is bounded so this cannot grow
     * memory beyond its cap.
     */
    fun prewarmPrefixes(gridSlotCodes: Collection<String>, baseSymbols: Collection<String>) {
        var sinceYield = 0
        fun tick() {
            if (++sinceYield >= 8) {
                sinceYield = 0
                Thread.sleep(2)
            }
        }
        for (first in gridSlotCodes) {
            for (second in gridSlotCodes) {
                queryByGridCodePrefix(first + second, PREFIX_QUERY_LIMIT_FOR_PREWARM)
                tick()
            }
        }
        for (symbol in baseSymbols) {
            queryByBaseReadingPrefix(symbol, PREFIX_QUERY_LIMIT_FOR_PREWARM)
            tick()
        }
    }

    override fun bigramScore(prevWord: String, nextWord: String): Double {
        if (prevWord.isEmpty() || nextWord.isEmpty()) return 0.0
        // In-memory index first: no cursor, no key-string allocation,
        // no lock. SQL below is only the pre-load fallback.
        bigramIndex?.let { return it.score(prevWord, nextWord) }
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

    override fun queryByGridCodePrefix(prefix: String, limit: Int): List<DictHit> =
        rwLock.read {
            val column = activeGridColumn
            if (prefix.length < 2 || limit <= 0) return@read emptyList()
            val cacheKey = "prefix|$column|$prefix|$limit"
            synchronized(gridQueryCache) { gridQueryCache[cacheKey]?.let { return@read it } }
            val database = db ?: return@read emptyList()
            if (!database.isOpen) return@read emptyList()
            // Range scan on the (grid_code, freq DESC) index: codes strictly
            // between prefix and prefix+'{' are exactly the longer codes
            // starting with prefix (key codes are digits / 'A', all < '{').
            // ORDER BY freq over a 2-key range forces SQLite to visit and
            // sort every row in the range on every keystroke. Two-step:
            // first pass adds a frequency floor, so the sort only handles
            // plausible completions (freq is in the index, filtered before
            // any table lookup); if that already fills the limit it IS the
            // exact top-limit. Only sparse prefixes fall back to the full
            // scan, and those ranges are small or cache-served afterwards.
            fun runPrefixQuery(freqFloor: Int): List<DictHit> = runCatching {
                val out = ArrayList<DictHit>(minOf(limit, 32))
                database.rawQuery(
                    "SELECT word, reading, freq FROM entries " +
                        "WHERE $column > ? AND $column < ? AND freq >= ? " +
                        "ORDER BY freq DESC LIMIT ?",
                    arrayOf(prefix, prefix + "{", freqFloor.toString(), limit.toString())
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        out.add(DictHit(cursor.getString(0), cursor.getString(1), cursor.getInt(2)))
                    }
                }
                out
            }.getOrElse { emptyList() }
            val floored = runPrefixQuery(PREFIX_FREQ_FLOOR)
            val result = if (floored.size >= limit) floored else runPrefixQuery(0)
            synchronized(gridQueryCache) { gridQueryCache[cacheKey] = result }
            result
        }

    override fun queryBigramNext(prevWord: String, limit: Int): List<Pair<String, Double>> {
        if (prevWord.isEmpty() || limit <= 0) return emptyList()
        bigramIndex?.let { return it.topNext(prevWord, limit) }
        val cacheKey = "$prevWord|$limit"
        synchronized(bigramNextCache) { bigramNextCache[cacheKey]?.let { return it } }
        val result = rwLock.read {
            val database = db ?: return@read emptyList()
            if (!database.isOpen) return@read emptyList()
            runCatching {
                val out = ArrayList<Pair<String, Double>>(minOf(limit, 32))
                database.rawQuery(
                    "SELECT next_word, score FROM bigrams WHERE prev_word = ? " +
                        "ORDER BY score DESC LIMIT ?",
                    arrayOf(prevWord, limit.toString())
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        out.add(cursor.getString(0) to cursor.getInt(1) / 100.0)
                    }
                }
                out
            }.getOrElse { emptyList() }
        }
        // Do not cache empty results: the derived bigram table may still be
        // building on first run, and an empty cache entry would hide it.
        if (result.isNotEmpty()) {
            synchronized(bigramNextCache) { bigramNextCache[cacheKey] = result }
        }
        return result
    }

    override fun neuralTopNext(
        prevWord: String,
        limit: Int,
        shouldContinue: () -> Boolean
    ): List<Pair<String, Double>> {
        val model = cachedNeuralModel ?: NeuralModel.get(appContext)?.also {
            cachedNeuralModel = it
        } ?: return emptyList()
        return model.topNext(prevWord, limit, shouldContinue)
    }

    override fun queryWordFreq(word: String): Int {
        if (word.isEmpty()) return 0
        synchronized(wordFreqCache) { wordFreqCache[word]?.let { return it } }
        val freq = rwLock.read {
            val database = db ?: return@read 0
            if (!database.isOpen) return@read 0
            runCatching {
                database.rawQuery(
                    "SELECT MAX(freq) FROM entries WHERE word = ?",
                    arrayOf(word)
                ).use { cursor ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getInt(0) else 0
                }
            }.getOrDefault(0)
        }
        synchronized(wordFreqCache) { wordFreqCache[word] = freq }
        return freq
    }

    override fun queryWordFreqs(words: Collection<String>): Map<String, Int> {
        if (words.isEmpty()) return emptyMap()
        val out = HashMap<String, Int>(words.size * 2)
        val missing = ArrayList<String>()
        synchronized(wordFreqCache) {
            for (word in words) {
                val cached = wordFreqCache[word]
                if (cached != null) out[word] = cached else missing.add(word)
            }
        }
        if (missing.isNotEmpty()) {
            rwLock.read {
                val database = db
                if (database != null && database.isOpen) {
                    // Chunked IN (...) with GROUP BY: one round-trip per
                    // chunk instead of one point query per predicted word.
                    for (chunk in missing.chunked(200)) {
                        val placeholders = chunk.joinToString(",") { "?" }
                        runCatching {
                            database.rawQuery(
                                "SELECT word, MAX(freq) FROM entries " +
                                    "WHERE word IN ($placeholders) GROUP BY word",
                                chunk.toTypedArray()
                            ).use { cursor ->
                                while (cursor.moveToNext()) {
                                    out[cursor.getString(0)] = cursor.getInt(1)
                                }
                            }
                        }
                    }
                }
            }
            synchronized(wordFreqCache) {
                for (word in missing) {
                    val freq = out[word] ?: 0
                    out[word] = freq
                    wordFreqCache[word] = freq
                }
            }
        }
        return out
    }

    /**
     * One-time derived data, built on device so the bundled DB asset stays
     * unchanged: corpus bigrams (from assets/bigrams*.tsv), per-entry
     * initials readings for 首音簡拼, and the supplementary lexicon.
     * Guarded by meta 'derived_version'.
     *
     * Chunked: the write lock is held only per chunk (asset parsing and
     * initials computation happen outside it), with a yield between chunks,
     * so typing queries interleave instead of blocking behind the whole
     * ~300k-row bigram insert on first run / version bump. A crash mid-build
     * leaves the version unbumped and the next run redoes it idempotently
     * (bigrams are deleted first, initials only fill NULL rows,
     * supplementary inserts skip existing rows). Caller must hold
     * [derivedBuildRunning]; [layoutMutex] serializes against layout-column
     * creation.
     */
    @Volatile
    private var wordIndexEnsured = false

    /** Grid/initials columns whose covering index build was already kicked off. */
    private val coveringIndexEnsuredFor =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * One-time (word, freq) index for association reranking lookups, plus
     * covering indexes for the per-keystroke query columns. Created on a
     * background thread; CREATE INDEX IF NOT EXISTS is a no-op scan once
     * present. Without it queryWordFreq would table-scan.
     *
     * Covering indexes (code, freq DESC, word, reading): every typing
     * query selects word/reading/freq by code, so the plain (code, freq)
     * index forced a table lookup per returned row. Desktop measurement
     * on the bundled DB (160k entries, non-device): exact p95 0.36->0.11ms,
     * prefix-completion p50 0.36->0.16ms, span batch p50 0.11->0.07ms.
     * Cost is ~7MB DB growth per indexed column, so only the active grid
     * column, base_reading (41-key) and the active initials column get
     * one, and stale grid covering indexes from previous layouts are
     * dropped. Builds run on a separate connection without [rwLock]:
     * WAL readers keep serving typing queries from the old index while
     * the new one builds.
     */
    private fun ensureWordIndexAsync() {
        val gridColumn = activeGridColumn
        val initialsColumn = activeInitialsColumn
        val needWord = !wordIndexEnsured || !initialsReadingIndexReady
        val needCovering = listOfNotNull(gridColumn, "base_reading", initialsColumn)
            .any { it !in coveringIndexEnsuredFor }
        if (!needWord && !needCovering) return
        wordIndexEnsured = true
        // If the initials index already exists from a previous run, mark
        // it ready immediately instead of after the background thread.
        if (!initialsReadingIndexReady) {
            runCatching {
                db?.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE type='index' " +
                        "AND name='idx_initials_reading'",
                    null
                )?.use { if (it.moveToFirst()) initialsReadingIndexReady = true }
            }
        }
        BG_EXECUTOR.execute {
            android.os.Process.setThreadPriority(
                android.os.Process.THREAD_PRIORITY_BACKGROUND
            )
            // Separate connection, no rwLock: the first-ever CREATE INDEX
            // over 160k rows used to hold the write lock and block every
            // typing query for its whole duration. WAL readers keep
            // serving from existing indexes while these build.
            runCatching {
                val dbFile = appContext.getDatabasePath(DB_NAME)
                if (!dbFile.exists()) return@runCatching
                val conn = SQLiteDatabase.openDatabase(
                    dbFile.path, null, SQLiteDatabase.OPEN_READWRITE
                )
                try {
                    conn.execSQL("PRAGMA busy_timeout = 5000")
                    conn.execSQL(
                        "CREATE INDEX IF NOT EXISTS idx_word_freq ON entries(word, freq DESC)"
                    )
                    // Exact-symbol initials （簡拼） lookup index; created
                    // here so the query never table-scans before it exists.
                    if (columnExistsLocked(conn, INITIALS_READING_COLUMN)) {
                        runCatching {
                            val wasReady = initialsReadingIndexReady
                            conn.execSQL(
                                "CREATE INDEX IF NOT EXISTS idx_initials_reading " +
                                    "ON entries($INITIALS_READING_COLUMN, freq DESC)"
                            )
                            initialsReadingIndexReady = true
                            if (!wasReady) onIndexReady?.invoke()
                        }
                    }
                } finally {
                    conn.close()
                }
            }.onFailure {
                android.util.Log.e(TAG, "word index create failed: ${it.message}", it)
            }
            ensureCoveringIndexes(gridColumn, initialsColumn)
        }
    }

    private fun ensureCoveringIndexes(gridColumn: String, initialsColumn: String?) {
        val targets = listOfNotNull(gridColumn, "base_reading", initialsColumn)
            .filter { coveringIndexEnsuredFor.add(it) }
        if (targets.isEmpty()) return
        val startedNs = System.nanoTime()
        runCatching {
            val dbFile = appContext.getDatabasePath(DB_NAME)
            if (!dbFile.exists()) return
            val conn = SQLiteDatabase.openDatabase(
                dbFile.path, null, SQLiteDatabase.OPEN_READWRITE
            )
            try {
                conn.execSQL("PRAGMA busy_timeout = 5000")
                for (column in targets) {
                    // Column names are internal sanitized identifiers
                    // (grid_code / grid_code_<layout> / initials_<layout> /
                    // base_reading), never user input.
                    if (!columnExistsLocked(conn, column)) continue
                    conn.execSQL(
                        "CREATE INDEX IF NOT EXISTS idx_cov_$column " +
                            "ON entries($column, freq DESC, word, reading)"
                    )
                }
                // Bound DB growth: drop grid covering indexes for layouts
                // that are no longer active (rebuilt if switched back).
                conn.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type = 'index' " +
                        "AND name LIKE 'idx_cov_grid_code%'",
                    null
                ).use { cursor ->
                    val stale = ArrayList<String>()
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(0) ?: continue
                        if (name != "idx_cov_$gridColumn") stale.add(name)
                    }
                    for (name in stale) {
                        conn.execSQL("DROP INDEX IF EXISTS $name")
                        coveringIndexEnsuredFor.remove(name.removePrefix("idx_cov_"))
                    }
                }
            } finally {
                conn.close()
            }
            android.util.Log.d(
                "ZhuyinStartup",
                "coveringIndexes $targets ms=${(System.nanoTime() - startedNs) / 1_000_000}"
            )
        }.onFailure {
            // Old indexes keep serving; retry on next ensure call.
            coveringIndexEnsuredFor.removeAll(targets.toSet())
            android.util.Log.e(TAG, "covering index create failed: ${it.message}", it)
        }
    }

    /**
     * Supplementary-lexicon-only upgrade: when the asset gains entries
     * (e.g. modern Taiwan usage), re-run just the idempotent supplementary
     * insert instead of rebuilding 300k corpus bigrams. Guarded by meta
     * 'supplementary_version'; personal learning is untouched.
     */
    private fun ensureSupplementaryCurrentAsync() {
        val database = db ?: return
        if (!database.isOpen) return
        val current = rwLock.read {
            readMetaLocked(database, META_SUPPLEMENTARY_VERSION)?.toIntOrNull() ?: 0
        }
        if (current >= SUPPLEMENTARY_VERSION) return
        if (!derivedBuildRunning.compareAndSet(false, true)) return
        BG_EXECUTOR.execute {
            try {
                android.os.Process.setThreadPriority(
                    android.os.Process.THREAD_PRIORITY_BACKGROUND
                )
                synchronized(layoutMutex) {
                    insertSupplementaryLexiconChunked(database)
                    rwLock.write {
                        writeMetaLocked(
                            database, META_SUPPLEMENTARY_VERSION,
                            SUPPLEMENTARY_VERSION.toString()
                        )
                    }
                    synchronized(gridQueryCache) { gridQueryCache.clear() }
                }
            } catch (t: Throwable) {
                android.util.Log.e(TAG, "Supplementary upgrade failed: ${t.message}", t)
            } finally {
                derivedBuildRunning.set(false)
            }
        }
    }

    private fun ensureDerivedTablesLockedChunked(): Boolean {
        val database = db ?: return false
        if (!database.isOpen) return false
        if (isDerivedReady()) return true
        // Bigram data is about to be rebuilt; drop the in-memory index
        // so lookups fall back to SQL instead of serving stale scores.
        bigramIndex = null
        val startedNs = System.nanoTime()
        val ok = synchronized(layoutMutex) {
            runCatching {
                buildBigramsChunked(database)
                ensureInitialsReadingChunked(database)
                insertSupplementaryLexiconChunked(database)
                rwLock.write {
                    writeMetaLocked(database, META_DERIVED_VERSION, DERIVED_VERSION.toString())
                    writeMetaLocked(
                        database, META_SUPPLEMENTARY_VERSION,
                        SUPPLEMENTARY_VERSION.toString()
                    )
                }
                synchronized(gridQueryCache) { gridQueryCache.clear() }
                synchronized(bigramCache) { bigramCache.clear() }
                synchronized(bigramNextCache) { bigramNextCache.clear() }
                ensureWordIndexAsync()
                true
            }.onFailure {
                android.util.Log.e(TAG, "Derived tables build failed: ${it.message}", it)
            }.getOrDefault(false)
        }
        android.util.Log.d(
            "ZhuyinStartup",
            "derivedTables ok=$ok ms=${(System.nanoTime() - startedNs) / 1_000_000}"
        )
        if (ok) loadBigramIndexAsync()
        return ok
    }

    /**
     * Loads the corpus-bigram table into a compact in-memory index on a
     * background-priority daemon thread. Uses its own read-only
     * connection so the ~300k-row scan never holds [rwLock] against
     * typing queries or layout switches; lookups keep using SQL until
     * the index swaps in atomically. No-op when already loaded/loading.
     */
    fun loadBigramIndexAsync() {
        if (bigramIndex != null) return
        if (!bigramIndexLoading.compareAndSet(false, true)) return
        BIGRAM_EXECUTOR.execute {
            try {
                android.os.Process.setThreadPriority(
                    android.os.Process.THREAD_PRIORITY_BACKGROUND
                )
                val startedNs = System.nanoTime()
                val dbFile = appContext.getDatabasePath(DB_NAME)
                if (!dbFile.exists()) return@execute
                val builder = CorpusBigramIndex.Builder()
                val readonly = SQLiteDatabase.openDatabase(
                    dbFile.path, null, SQLiteDatabase.OPEN_READONLY
                )
                try {
                    readonly.rawQuery(
                        "SELECT prev_word, next_word, score FROM bigrams", null
                    ).use { cursor ->
                        while (cursor.moveToNext()) {
                            builder.add(
                                cursor.getString(0) ?: continue,
                                cursor.getString(1) ?: continue,
                                cursor.getInt(2)
                            )
                        }
                    }
                } finally {
                    readonly.close()
                }
                val index = builder.build()
                if (index.rowCount > 0) {
                    bigramIndex = index
                    // SQL-era caches are redundant now; drop their memory.
                    synchronized(bigramCache) { bigramCache.clear() }
                    synchronized(bigramNextCache) { bigramNextCache.clear() }
                    onIndexReady?.invoke()
                }
                android.util.Log.d(
                    "ZhuyinStartup",
                    "bigramIndex rows=${index.rowCount} vocab=${index.vocabSize} " +
                        "ms=${(System.nanoTime() - startedNs) / 1_000_000}"
                )
            } catch (t: Throwable) {
                // SQL fallback stays in place; typing is unaffected.
                android.util.Log.e(TAG, "bigram index load failed: ${t.message}", t)
            } finally {
                bigramIndexLoading.set(false)
            }
        }
    }

    private fun buildBigramsChunked(database: SQLiteDatabase) {
        rwLock.write {
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS bigrams (" +
                    "prev_word TEXT NOT NULL, next_word TEXT NOT NULL, score INTEGER NOT NULL, " +
                    "PRIMARY KEY (prev_word, next_word))"
            )
            database.execSQL("DELETE FROM bigrams")
        }
        val chunk = ArrayList<Triple<String, String, Long>>(DERIVED_CHUNK_SIZE)
        fun flushChunk() {
            if (chunk.isEmpty()) return
            rwLock.write {
                database.beginTransaction()
                try {
                    database.compileStatement(
                        "INSERT OR REPLACE INTO bigrams (prev_word, next_word, score) VALUES (?, ?, ?)"
                    ).use { stmt ->
                        for ((prev, next, score) in chunk) {
                            stmt.clearBindings()
                            stmt.bindString(1, prev)
                            stmt.bindString(2, next)
                            stmt.bindLong(3, score)
                            stmt.executeInsert()
                        }
                    }
                    database.setTransactionSuccessful()
                } finally {
                    database.endTransaction()
                }
            }
            chunk.clear()
            Thread.sleep(1)
        }
        for (asset in BIGRAM_ASSETS) {
            appContext.assets.open(asset).bufferedReader().useLines { lines ->
                for (line in lines) {
                    val parts = line.split('\t')
                    val score = if (parts.size == 3) parts[2].toLongOrNull() else null
                    if (score != null) {
                        chunk.add(Triple(parts[0], parts[1], score))
                        if (chunk.size >= DERIVED_CHUNK_SIZE) flushChunk()
                    }
                }
            }
        }
        flushChunk()
    }

    private fun ensureInitialsReadingChunked(database: SQLiteDatabase) {
        val exists = rwLock.read { columnExistsLocked(database, INITIALS_READING_COLUMN) }
        if (!exists) {
            rwLock.write {
                if (!columnExistsLocked(database, INITIALS_READING_COLUMN)) {
                    database.execSQL("ALTER TABLE entries ADD COLUMN $INITIALS_READING_COLUMN TEXT")
                }
            }
        }
        // Fill only NULL rows, paginated by id: resumes a crashed build and
        // is a no-op scan when already populated.
        var lastId = 0L
        while (true) {
            val batch = rwLock.read {
                val rows = ArrayList<Triple<Long, String, String>>(DERIVED_CHUNK_SIZE)
                database.rawQuery(
                    "SELECT id, word, reading FROM entries " +
                        "WHERE id > ? AND $INITIALS_READING_COLUMN IS NULL " +
                        "ORDER BY id LIMIT ?",
                    arrayOf(lastId.toString(), DERIVED_CHUNK_SIZE.toString())
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        rows.add(
                            Triple(cursor.getLong(0), cursor.getString(1), cursor.getString(2))
                        )
                    }
                }
                rows
            }
            if (batch.isEmpty()) break
            lastId = batch.last().first
            val updates = ArrayList<Pair<Long, String>>(batch.size)
            for ((id, word, reading) in batch) {
                val initials = initialsOf(word, reading)
                if (initials.isNotEmpty()) updates.add(id to initials)
            }
            if (updates.isNotEmpty()) {
                rwLock.write {
                    database.beginTransaction()
                    try {
                        database.compileStatement(
                            "UPDATE entries SET $INITIALS_READING_COLUMN = ? WHERE id = ?"
                        ).use { stmt ->
                            for ((id, initials) in updates) {
                                stmt.clearBindings()
                                stmt.bindString(1, initials)
                                stmt.bindLong(2, id)
                                stmt.executeUpdateDelete()
                            }
                        }
                        database.setTransactionSuccessful()
                    } finally {
                        database.endTransaction()
                    }
                }
            }
            Thread.sleep(1)
        }
        val newlyReady = !initialsReadingIndexReady
        rwLock.write {
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_initials_reading " +
                    "ON entries($INITIALS_READING_COLUMN, freq DESC)"
            )
        }
        initialsReadingIndexReady = true
        if (newlyReady) onIndexReady?.invoke()
    }

    /**
     * Inserts self-authored supplementary entries (idioms, Taiwan
     * colloquial, places, food, farm terms, proper nouns) that the bundled
     * lexicon is missing. Existing (word, reading) rows are left untouched
     * so shipped frequencies never shift under the decoder tuning; eval
     * showed boosting existing rows hurts top-1, adding only missing rows
     * helps. All layout code columns that already exist are filled so the
     * new rows are reachable under every layout the user has enabled.
     * Chunked like the rest of the derived build.
     */
    private fun insertSupplementaryLexiconChunked(database: SQLiteDatabase) {
        val columns = rwLock.read {
            val cols = HashSet<String>()
            database.rawQuery("PRAGMA table_info(entries)", null).use { c ->
                val nameIdx = c.getColumnIndex("name")
                while (c.moveToNext()) cols.add(c.getString(nameIdx))
            }
            cols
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

        // Parse outside the lock, insert in chunks under it.
        data class SuppEntry(val word: String, val reading: String, val freq: Long, val boost: Boolean)
        val parsed = ArrayList<SuppEntry>()
        appContext.assets.open(SUPPLEMENTARY_ASSET).bufferedReader().useLines { lines ->
            for (line in lines) {
                if (line.isBlank() || line.startsWith("#")) continue
                val parts = line.split('\t')
                if (parts.size !in 3..4) continue
                val freq = parts[2].toLongOrNull() ?: continue
                parsed.add(SuppEntry(parts[0], parts[1], freq, parts.getOrNull(3) == "boost"))
            }
        }

        var index = 0
        while (index < parsed.size) {
            val chunk = parsed.subList(index, minOf(parsed.size, index + SUPPLEMENTARY_CHUNK_SIZE))
            rwLock.write {
                database.beginTransaction()
                try {
                    database.compileStatement(
                        "INSERT INTO entries ($colSql) VALUES ($placeholders)"
                    ).use { stmt ->
                        for ((word, reading, freq, boost) in chunk) {
                            val exists = database.rawQuery(
                                "SELECT 1 FROM entries WHERE word = ? AND reading = ? LIMIT 1",
                                arrayOf(word, reading)
                            ).use { it.moveToFirst() }
                            if (exists) {
                                // Modern-usage rows marked "boost" raise an
                                // existing row's freq (capped at the listed
                                // value, never lowered); unmarked rows keep
                                // shipped frequencies untouched.
                                if (boost) {
                                    database.execSQL(
                                        "UPDATE entries SET freq = MAX(freq, ?) " +
                                            "WHERE word = ? AND reading = ?",
                                        arrayOf<Any>(freq, word, reading)
                                    )
                                }
                                continue
                            }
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
                    database.setTransactionSuccessful()
                } finally {
                    database.endTransaction()
                }
            }
            index += chunk.size
            Thread.sleep(1)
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

    /**
     * Lazily creates (once) and activates the initials-code column for a
     * layout, mirroring [ensureGridCodeColumnForLayout].
     */
    fun ensureInitialsColumnForLayout(layoutId: String, charToKeyMap: Map<Char, Char>): Boolean {
        val database = db ?: return false
        if (!database.isOpen) return false
        val targetColumn = initialsColumnForLayout(layoutId)
        if (activeInitialsColumn == targetColumn) return true
        return synchronized(layoutMutex) {
            try {
                val hasInitialsReading = rwLock.read {
                    columnExistsLocked(database, INITIALS_READING_COLUMN)
                }
                if (!hasInitialsReading) return@synchronized false
                if (activeInitialsColumn == targetColumn) return@synchronized true
                populateCodeColumnChunked(
                    database, targetColumn, INITIALS_READING_COLUMN, charToKeyMap
                )
                rwLock.write { activeInitialsColumn = targetColumn }
                ensureWordIndexAsync()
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

    override fun queryByBaseReadingPrefix(prefix: String, limit: Int): List<DictHit> =
        rwLock.read {
            if (prefix.isEmpty() || limit <= 0) return@read emptyList()
            val cacheKey = "baseprefix|$prefix|$limit"
            synchronized(gridQueryCache) { gridQueryCache[cacheKey]?.let { return@read it } }
            val database = db ?: return@read emptyList()
            if (!database.isOpen) return@read emptyList()
            // Same two-step bounded scan as grid-code prefix: frequency
            // floor first (exact top-limit when it fills), full range
            // scan only for sparse prefixes. Zhuyin symbols sort below
            // '{' in UTF-16 code units? No: bopomofo is U+3105..U+3129,
            // above '{', so the upper bound is prefix + U+FFFF.
            fun runQuery(freqFloor: Int): List<DictHit> = runCatching {
                val out = ArrayList<DictHit>(minOf(limit, 32))
                database.rawQuery(
                    "SELECT word, reading, freq FROM entries " +
                        "WHERE base_reading > ? AND base_reading < ? AND freq >= ? " +
                        "ORDER BY freq DESC LIMIT ?",
                    arrayOf(prefix, prefix + "\uFFFF", freqFloor.toString(), limit.toString())
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        out.add(DictHit(cursor.getString(0), cursor.getString(1), cursor.getInt(2)))
                    }
                }
                out
            }.getOrElse { emptyList() }
            val floored = runQuery(PREFIX_FREQ_FLOOR)
            val result = if (floored.size >= limit) floored else runQuery(0)
            synchronized(gridQueryCache) { gridQueryCache[cacheKey] = result }
            result
        }

    @Volatile
    private var initialsReadingIndexReady: Boolean = false

    override fun queryByInitialsReading(initials: String, limit: Int): List<DictHit> =
        rwLock.read {
            if (initials.isEmpty() || limit <= 0) return@read emptyList()
            if (!initialsReadingIndexReady) {
                ensureWordIndexAsync()
                return@read emptyList()
            }
            val cacheKey = "initialsreading|$initials|$limit"
            synchronized(gridQueryCache) { gridQueryCache[cacheKey]?.let { return@read it } }
            val database = db ?: return@read emptyList()
            if (!database.isOpen) return@read emptyList()
            val result = runCatching {
                val out = ArrayList<DictHit>(minOf(limit, 32))
                database.rawQuery(
                    "SELECT word, reading, freq FROM entries " +
                        "WHERE $INITIALS_READING_COLUMN = ? ORDER BY freq DESC LIMIT ?",
                    arrayOf(initials, limit.toString())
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

    override fun queryByInitialsReadings(
        initials: Collection<String>,
        limit: Int
    ): Map<String, List<DictHit>> {
        if (!initialsReadingIndexReady) {
            ensureWordIndexAsync()
            return emptyMap()
        }
        // Same cache keys as the single-reading lookup above.
        return queryByCodesBatch(
            INITIALS_READING_COLUMN, "initialsreading", initials, limit
        )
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
     * `base_reading` exactly once (first use of that layout, chunked so
     * queries keep using the old column instead of blocking) and indexed. Switching between already-created layouts only
     * flips [activeGridColumn] — O(1), no UPDATE, no index churn.
     *
     * Trade-off: first use of a new layout still costs one full-table
     * populate + index build, and each extra layout adds a column+index to
     * the on-device DB (a few MB). Pre-computing all layouts into the bundled
     * asset would remove the first-use cost but inflates the APK for layouts
     * most users never enable; that is a packaging decision left for later.
     */
    fun ensureGridCodeColumnForLayout(layoutId: String, charToKeyMap: Map<Char, Char>): Boolean {
        val database = db ?: return false
        if (!database.isOpen) return false
        val targetColumn = if (layoutId == baseGridColumnLayout) {
            BASE_GRID_COLUMN
        } else {
            gridColumnForLayout(layoutId)
        }
        if (activeGridColumn == targetColumn &&
            rwLock.read { readMetaLocked(database, META_LAYOUT) } == layoutId
        ) {
            return true
        }
        return synchronized(layoutMutex) {
            try {
                if (activeGridColumn == targetColumn &&
                    rwLock.read { readMetaLocked(database, META_LAYOUT) } == layoutId
                ) {
                    return@synchronized true
                }
                if (targetColumn != BASE_GRID_COLUMN) {
                    // Chunked populate: queries keep using the old active
                    // column meanwhile instead of blocking behind a
                    // full-table UPDATE on first use of a layout.
                    populateCodeColumnChunked(database, targetColumn, "base_reading", charToKeyMap)
                }
                rwLock.write {
                    writeMetaLocked(database, META_LAYOUT, layoutId)
                    // Flip only after the column is fully populated and
                    // indexed: readers see old or new, never half.
                    activeGridColumn = targetColumn
                    synchronized(gridQueryCache) { gridQueryCache.clear() }
                }
                ensureWordIndexAsync()
                true
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message ?: "索引建立失敗"}"
                android.util.Log.e(TAG, "Failed to prepare grid column for $layoutId: $lastError", t)
                false
            }
        }
    }

    /**
     * Creates (if needed), fills and indexes [column] from [sourceColumn].
     * Fill is chunked by id pagination over NULL rows only, releasing the
     * write lock between chunks; the index build itself is one SQLite
     * operation under the write lock. Caller must hold [layoutMutex].
     * Resumable: a crashed populate leaves NULLs the next call fills.
     */
    private fun populateCodeColumnChunked(
        database: SQLiteDatabase,
        column: String,
        sourceColumn: String,
        charToKeyMap: Map<Char, Char>
    ) {
        val exists = rwLock.read { columnExistsLocked(database, column) }
        if (!exists) {
            rwLock.write {
                if (!columnExistsLocked(database, column)) {
                    database.execSQL("ALTER TABLE entries ADD COLUMN $column TEXT")
                }
            }
        }
        val sb = StringBuilder(24)
        var lastId = 0L
        while (true) {
            val batch = rwLock.read {
                val rows = ArrayList<Pair<Long, String?>>(DERIVED_CHUNK_SIZE)
                database.rawQuery(
                    "SELECT id, $sourceColumn FROM entries " +
                        "WHERE id > ? AND $column IS NULL ORDER BY id LIMIT ?",
                    arrayOf(lastId.toString(), DERIVED_CHUNK_SIZE.toString())
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        rows.add(cursor.getLong(0) to cursor.getString(1))
                    }
                }
                rows
            }
            if (batch.isEmpty()) break
            lastId = batch.last().first
            val updates = ArrayList<Pair<Long, String>>(batch.size)
            for ((id, source) in batch) {
                if (source == null) continue
                sb.setLength(0)
                for (ch in source) {
                    charToKeyMap[ch]?.let { sb.append(it) }
                }
                if (sb.isNotEmpty()) updates.add(id to sb.toString())
            }
            if (updates.isNotEmpty()) {
                rwLock.write {
                    database.beginTransaction()
                    try {
                        database.compileStatement(
                            "UPDATE entries SET $column = ? WHERE id = ?"
                        ).use { stmt ->
                            for ((id, code) in updates) {
                                stmt.clearBindings()
                                stmt.bindString(1, code)
                                stmt.bindLong(2, id)
                                stmt.executeUpdateDelete()
                            }
                        }
                        database.setTransactionSuccessful()
                    } finally {
                        database.endTransaction()
                    }
                }
            }
            Thread.sleep(1)
        }
        rwLock.write {
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_$column ON entries($column, freq DESC)"
            )
        }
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
        const val DICT_DB_VERSION = 3
        private const val COPY_BUFFER_BYTES = 8192
        private const val DERIVED_CHUNK_SIZE = 4000
        private const val SUPPLEMENTARY_CHUNK_SIZE = 400
        private const val PREWARM_CHUNK = 8
        private const val PREFIX_QUERY_LIMIT_FOR_PREWARM = 48
        private const val PREFS_NAME = "zhuyin9grid_ime_prefs"
        private const val KEY_DICT_DB_VERSION = "dict_db_version"
        private const val BASE_GRID_COLUMN = "grid_code"
        private const val META_LAYOUT = "layout"
        private const val META_GRID_CODE_LAYOUT = "grid_code_layout"
        private const val META_DERIVED_VERSION = "derived_version"
        private const val DERIVED_VERSION = 2
        private const val META_SUPPLEMENTARY_VERSION = "supplementary_version"
        private const val SUPPLEMENTARY_VERSION = 5
        private const val PREFIX_FREQ_FLOOR = 3_000
        private val BIGRAM_ASSETS = listOf(
            "bigrams.tsv", "bigrams_2.tsv", "bigrams_3.tsv",
            "bigrams_4.tsv", "bigrams_5.tsv", "bigrams_6.tsv"
        )
        private const val SUPPLEMENTARY_ASSET = "supplementary_lexicon.tsv"
        private const val INITIALS_READING_COLUMN = "initials_reading"
        private val TONE_MARKS = setOf('ˊ', 'ˇ', 'ˋ', '˙', 'ˉ')
        private val BG_EXECUTOR = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "zhuyin-sqlite-bg").apply { isDaemon = true }
        }
        private val BIGRAM_EXECUTOR = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "zhuyin-bigram-index").apply { isDaemon = true }
        }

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
