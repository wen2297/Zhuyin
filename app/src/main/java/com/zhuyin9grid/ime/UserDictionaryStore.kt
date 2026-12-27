package com.zhuyin9grid.ime

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.nio.charset.StandardCharsets

data class LearnedWordItem(
    val word: String,
    val zhuyin: String,
    val count: Int,
    val lastUsedMs: Long = 0L
)

data class BigramRecord(
    val prev: String,
    val next: String,
    val count: Int,
    val lastUsedMs: Long = 0L
)

data class CustomPhraseItem(
    val code: String,
    val phrase: String
)

data class LexiconImportSummary(
    val addedOrUpdatedUnigrams: Int,
    val addedOrUpdatedBigrams: Int,
    val addedCustomPhrases: Int
)

/**
 * Structured persistence store for learned Unigrams, Bigrams, and user-defined custom phrases.
 *
 * Stored in `filesDir/user_lexicon.json`, on this device only: backup rules
 * (`data_extraction_rules.xml` & `backup_rules.xml`) explicitly exclude it
 * from cloud backup and device transfer. The only way it leaves the phone is
 * the user explicitly exporting JSON via Storage Access Framework.
 */
class UserDictionaryStore(
    private val storageFile: File,
    private val legacyPrefs: SharedPreferences? = null,
    private val onExternalMutation: (() -> Unit)? = null
) : UserFrequencyStore {

    constructor(context: Context, onExternalMutation: (() -> Unit)? = null) : this(
        storageFile = File(context.applicationContext.filesDir, FILE_NAME),
        legacyPrefs = context.applicationContext.getSharedPreferences(LEGACY_USER_FREQ_PREFS, Context.MODE_PRIVATE),
        onExternalMutation = onExternalMutation
    )

    private val lock = Any()
    private val unigrams = LinkedHashMap<String, LearnedWordItem>()
    private val bigrams = LinkedHashMap<String, BigramRecord>()
    private val customPhrases = LinkedHashMap<String, CustomPhraseItem>()

    init {
        reloadFromDisk()
    }

    override val hasUnigrams: Boolean
        get() = synchronized(lock) { unigrams.isNotEmpty() }

    override val hasBigrams: Boolean
        get() = synchronized(lock) { bigrams.isNotEmpty() }

    override fun getUnigramCount(word: String, zhuyin: String): Int = synchronized(lock) {
        val item = unigrams[unigramKey(word, zhuyin)] ?: return@synchronized 0
        effectiveCount(item.count, item.lastUsedMs)
    }

    override fun incrementUnigramCount(word: String, zhuyin: String): Int {
        val next = synchronized(lock) {
            val k = unigramKey(word, zhuyin)
            val existing = unigrams[k]
            val updated = (if (existing != null) {
                effectiveCount(existing.count, existing.lastUsedMs)
            } else 0) + 1
            unigrams[k] = LearnedWordItem(word, zhuyin, updated, System.currentTimeMillis())
            saveLocked()
            updated
        }
        return next
    }

    override fun getBigramCount(prevWord: String, nextWord: String): Int = synchronized(lock) {
        val item = bigrams[bigramKey(prevWord, nextWord)] ?: return@synchronized 0
        effectiveCount(item.count, item.lastUsedMs)
    }

    override fun incrementBigramCount(prevWord: String, nextWord: String): Int {
        val next = synchronized(lock) {
            val k = bigramKey(prevWord, nextWord)
            val existing = bigrams[k]
            val updated = (if (existing != null) {
                effectiveCount(existing.count, existing.lastUsedMs)
            } else 0) + 1
            bigrams[k] = BigramRecord(prevWord, nextWord, updated, System.currentTimeMillis())
            saveLocked()
            updated
        }
        return next
    }

    override fun getBigramsAfter(prevWord: String, limit: Int): List<Pair<String, Int>> = synchronized(lock) {
        if (bigrams.isEmpty() || prevWord.isEmpty()) return emptyList()
        bigrams.values
            .filter { it.prev == prevWord }
            .sortedByDescending { it.count }
            .take(limit)
            .map { it.next to it.count }
    }

    fun reloadFromDisk() {
        synchronized(lock) {
            unigrams.clear()
            bigrams.clear()
            customPhrases.clear()

            if (storageFile.isFile) {
                runCatching {
                    val raw = storageFile.readText(StandardCharsets.UTF_8)
                    parseJsonIntoMapsLocked(raw, merge = false)
                }
            } else if (legacyPrefs != null) {
                migrateLegacyPrefsLocked(legacyPrefs)
            }
            Unit
        }
    }

    fun getTopLearnedWords(limit: Int = 30): List<LearnedWordItem> = synchronized(lock) {
        unigrams.values
            .sortedWith(compareByDescending<LearnedWordItem> { it.count }.thenBy { it.word })
            .take(limit)
    }

    fun getCustomPhrases(): List<CustomPhraseItem> = synchronized(lock) {
        customPhrases.values.toList()
    }

    fun getAllBigrams(): List<BigramRecord> = synchronized(lock) {
        bigrams.values.sortedByDescending { it.count }
    }

    fun totalLearnedWordCount(): Int = synchronized(lock) { unigrams.size }

    fun totalBigramCount(): Int = synchronized(lock) { bigrams.size }

    fun totalCustomPhraseCount(): Int = synchronized(lock) { customPhrases.size }

    fun totalRecordCount(): Int = synchronized(lock) { unigrams.size + customPhrases.size }

    fun addCustomPhrase(rawCode: String, rawPhrase: String): Boolean {
        val code = rawCode.trim()
        val phrase = rawPhrase.trim()
        if (code.isEmpty() || phrase.isEmpty()) return false

        val changed = synchronized(lock) {
            val k = customKey(code, phrase)
            val existed = customPhrases.containsKey(k)
            customPhrases[k] = CustomPhraseItem(code, phrase)
            // If the code is valid Zhuyin, also boost unigram frequency so it rises immediately
            if (code.all { ZhuyinLayout.isValidBopomofoChar(it) }) {
                val uk = unigramKey(phrase, code)
                val existingCount = unigrams[uk]?.count ?: 0
                if (existingCount < 5) {
                    unigrams[uk] = LearnedWordItem(phrase, code, 5)
                }
            }
            saveLocked()
            !existed
        }
        onExternalMutation?.invoke()
        return changed
    }

    fun removeLearnedWord(word: String, zhuyin: String): Boolean {
        val removed = synchronized(lock) {
            val res = unigrams.remove(unigramKey(word, zhuyin)) != null
            if (res) {
                // Also prune bigrams referencing a word that has no remaining learned entries
                val wordStillExists = unigrams.values.any { it.word == word }
                if (!wordStillExists) {
                    val iter = bigrams.entries.iterator()
                    while (iter.hasNext()) {
                        val b = iter.next().value
                        if (b.prev == word || b.next == word) {
                            iter.remove()
                        }
                    }
                }
                saveLocked()
            }
            res
        }
        if (removed) onExternalMutation?.invoke()
        return removed
    }

    /** Deletes every learned unigram, personal bigram and custom phrase. */
    fun clearAllLearning() {
        synchronized(lock) {
            unigrams.clear()
            bigrams.clear()
            customPhrases.clear()
            saveLocked()
        }
        onExternalMutation?.invoke()
    }

    fun removeCustomPhrase(code: String, phrase: String): Boolean {
        val removed = synchronized(lock) {
            val res = customPhrases.remove(customKey(code, phrase)) != null
            if (res) saveLocked()
            res
        }
        if (removed) onExternalMutation?.invoke()
        return removed
    }

    /**
     * Finds custom phrases matching either exact code/Zhuyin or the current T9 key sequence.
     */
    fun findMatchingCustomPhrases(
        keyCodeSequence: String,
        layout: ZhuyinLayoutPreset,
        limit: Int = 6
    ): List<CustomPhraseItem> = synchronized(lock) {
        if (customPhrases.isEmpty() || keyCodeSequence.isEmpty()) return emptyList()
        val matches = ArrayList<CustomPhraseItem>(limit)
        for (item in customPhrases.values) {
            val encoded = if (item.code.all { ZhuyinLayout.isValidBopomofoChar(it) }) {
                layout.encodeZhuyin(item.code)
            } else {
                item.code
            }
            if (encoded == keyCodeSequence) {
                matches.add(item)
                if (matches.size >= limit) break
            }
        }
        matches
    }

    /** Writes any debounced save immediately (call on shutdown / in tests). */
    fun flushPendingSave() {
        val json = synchronized(lock) {
            saveScheduled = false
            buildJsonLocked()
        }
        runCatching {
            storageFile.parentFile?.mkdirs()
            val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
            tmp.writeText(json, StandardCharsets.UTF_8)
            if (!tmp.renameTo(storageFile)) {
                storageFile.writeText(json, StandardCharsets.UTF_8)
                tmp.delete()
            }
        }
    }

    fun exportToJson(): String = synchronized(lock) {
        buildJsonLocked()
    }

    fun importFromJson(json: String): LexiconImportSummary {
        val summary = synchronized(lock) {
            val res = parseJsonIntoMapsLocked(json, merge = true)
            saveLocked()
            res
        }
        onExternalMutation?.invoke()
        return summary
    }

    private fun migrateLegacyPrefsLocked(prefs: SharedPreferences) {
        var migrated = false
        for ((key, value) in prefs.all) {
            val count = value as? Int ?: continue
            if (count <= 0) continue
            when {
                key.startsWith("U|") -> {
                    val parts = key.split('|')
                    if (parts.size == 3 && parts[1].isNotEmpty() && parts[2].isNotEmpty()) {
                        unigrams[unigramKey(parts[1], parts[2])] = LearnedWordItem(parts[1], parts[2], count)
                        migrated = true
                    }
                }

                key.startsWith("B|") -> {
                    val body = key.removePrefix("B|")
                    val idx = body.indexOf('>')
                    if (idx > 0 && idx < body.lastIndex) {
                        val prev = body.substring(0, idx)
                        val next = body.substring(idx + 1)
                        bigrams[bigramKey(prev, next)] = BigramRecord(prev, next, count)
                        migrated = true
                    }
                }
            }
        }
        if (migrated) {
            saveLocked()
        }
    }

    /**
     * Learned counts decay with a 30-day half-life so stale habits and
     * one-off mis-selections fade instead of dominating forever.
     * Items without a timestamp (legacy/imported) are treated as fresh.
     */
    private fun effectiveCount(count: Int, lastUsedMs: Long): Int {
        if (count <= 0 || lastUsedMs <= 0L) return count
        val ageMs = System.currentTimeMillis() - lastUsedMs
        if (ageMs <= 0L) return count
        val decayed = count * Math.pow(0.5, ageMs.toDouble() / DECAY_HALF_LIFE_MS)
        return Math.round(decayed).toInt()
    }

    private val saveExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "user-lexicon-save").apply { isDaemon = true }
    }
    @Volatile
    private var saveScheduled = false

    /**
     * Debounced background persistence: selection used to rewrite the whole
     * JSON synchronously on every commit. Now writes coalesce (500 ms) on a
     * background thread; in-memory state is always authoritative.
     */
    private fun saveLocked() {
        if (saveScheduled) return
        saveScheduled = true
        saveExecutor.execute {
            Thread.sleep(SAVE_DEBOUNCE_MS)
            val json = synchronized(lock) {
                saveScheduled = false
                buildJsonLocked()
            }
            runCatching {
                storageFile.parentFile?.mkdirs()
                val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
                tmp.writeText(json, StandardCharsets.UTF_8)
                if (!tmp.renameTo(storageFile)) {
                    storageFile.writeText(json, StandardCharsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    private fun buildJsonLocked(): String {
        val sb = StringBuilder(1024)
        sb.append("{\n")
        sb.append("  \"version\": ").append(SCHEMA_VERSION).append(",\n")

        sb.append("  \"unigrams\": [\n")
        val uniList = unigrams.values.sortedByDescending { it.count }
        uniList.forEachIndexed { i, item ->
            sb.append("    {\"word\": \"").append(escapeJson(item.word))
                .append("\", \"zhuyin\": \"").append(escapeJson(item.zhuyin))
                .append("\", \"count\": ").append(item.count)
                .append(", \"ts\": ").append(item.lastUsedMs).append("}")
            if (i < uniList.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ],\n")

        sb.append("  \"bigrams\": [\n")
        val biList = bigrams.values.sortedByDescending { it.count }
        biList.forEachIndexed { i, item ->
            sb.append("    {\"prev\": \"").append(escapeJson(item.prev))
                .append("\", \"next\": \"").append(escapeJson(item.next))
                .append("\", \"count\": ").append(item.count)
                .append(", \"ts\": ").append(item.lastUsedMs).append("}")
            if (i < biList.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ],\n")

        sb.append("  \"customPhrases\": [\n")
        val customList = customPhrases.values.toList()
        customList.forEachIndexed { i, item ->
            sb.append("    {\"code\": \"").append(escapeJson(item.code))
                .append("\", \"phrase\": \"").append(escapeJson(item.phrase)).append("\"}")
            if (i < customList.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ]\n")
        sb.append("}\n")
        return sb.toString()
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseJsonIntoMapsLocked(json: String, merge: Boolean): LexiconImportSummary {
        val root = SimpleJsonParser(json).parseObject()
        var uniUpdated = 0
        var biUpdated = 0
        var customAdded = 0

        val uniArray = root["unigrams"] as? List<Any?>
        if (uniArray != null) {
            for (elem in uniArray) {
                val obj = elem as? Map<String, Any?> ?: continue
                val word = (obj["word"] as? String)?.trim().orEmpty()
                val zhuyin = (obj["zhuyin"] as? String)?.trim().orEmpty()
                val count = (obj["count"] as? Number)?.toInt() ?: 0
                val ts = (obj["ts"] as? Number)?.toLong() ?: 0L
                if (word.isEmpty() || zhuyin.isEmpty() || count <= 0) continue

                val k = unigramKey(word, zhuyin)
                val prev = unigrams[k]?.count ?: 0
                val mergedCount = if (merge) maxOf(prev, count) else count
                if (mergedCount != prev || !unigrams.containsKey(k)) {
                    unigrams[k] = LearnedWordItem(word, zhuyin, mergedCount, ts)
                    uniUpdated++
                }
            }
        }

        val biArray = root["bigrams"] as? List<Any?>
        if (biArray != null) {
            for (elem in biArray) {
                val obj = elem as? Map<String, Any?> ?: continue
                val prevWord = (obj["prev"] as? String)?.trim().orEmpty()
                val nextWord = (obj["next"] as? String)?.trim().orEmpty()
                val count = (obj["count"] as? Number)?.toInt() ?: 0
                val ts = (obj["ts"] as? Number)?.toLong() ?: 0L
                if (prevWord.isEmpty() || nextWord.isEmpty() || count <= 0) continue

                val k = bigramKey(prevWord, nextWord)
                val prevCount = bigrams[k]?.count ?: 0
                val mergedCount = if (merge) maxOf(prevCount, count) else count
                if (mergedCount != prevCount || !bigrams.containsKey(k)) {
                    bigrams[k] = BigramRecord(prevWord, nextWord, mergedCount, ts)
                    biUpdated++
                }
            }
        }

        val customArray = root["customPhrases"] as? List<Any?>
        if (customArray != null) {
            for (elem in customArray) {
                val obj = elem as? Map<String, Any?> ?: continue
                val code = (obj["code"] as? String)?.trim().orEmpty()
                val phrase = (obj["phrase"] as? String)?.trim().orEmpty()
                if (code.isEmpty() || phrase.isEmpty()) continue

                val k = customKey(code, phrase)
                if (!customPhrases.containsKey(k)) {
                    customPhrases[k] = CustomPhraseItem(code, phrase)
                    customAdded++
                }
            }
        }

        return LexiconImportSummary(uniUpdated, biUpdated, customAdded)
    }

    private fun unigramKey(word: String, zhuyin: String): String = "$word\u001F$zhuyin"
    private fun bigramKey(prev: String, next: String): String = "$prev\u001F$next"
    private fun customKey(code: String, phrase: String): String = "$code\u001F$phrase"

    companion object {
        const val FILE_NAME = "user_lexicon.json"
        const val DEFAULT_EXPORT_FILENAME = "zhuyin9grid_lexicon_backup.json"
        private const val SCHEMA_VERSION = 1
        private const val LEGACY_USER_FREQ_PREFS = "zhuyin9grid_user_freq"
        private const val DECAY_HALF_LIFE_MS = 30L * 24 * 60 * 60 * 1000
        private const val SAVE_DEBOUNCE_MS = 500L

        private fun escapeJson(s: String): String {
            val sb = StringBuilder(s.length + 8)
            for (ch in s) {
                when (ch) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> {
                        if (ch.code < 0x20) {
                            sb.append("\\u%04x".format(ch.code))
                        } else {
                            sb.append(ch)
                        }
                    }
                }
            }
            return sb.toString()
        }
    }

    /**
     * Minimal zero-dependency RFC 8259 JSON parser so unit tests run identically on JVM & Android.
     */
    private class SimpleJsonParser(private val text: String) {
        private var pos = 0

        fun parseObject(): Map<String, Any?> {
            skipWhitespace()
            val v = parseValue()
            @Suppress("UNCHECKED_CAST")
            return v as? Map<String, Any?> ?: throw IllegalArgumentException("Expected JSON object")
        }

        private fun parseValue(): Any? {
            skipWhitespace()
            if (pos >= text.length) throw IllegalArgumentException("Unexpected end of JSON")
            return when (text[pos]) {
                '{' -> parseObj()
                '[' -> parseArr()
                '"' -> parseStr()
                't' -> { expect("true"); true }
                'f' -> { expect("false"); false }
                'n' -> { expect("null"); null }
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected char '${text[pos]}' at $pos")
            }
        }

        private fun parseObj(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (pos < text.length && text[pos] == '}') {
                pos++
                return map
            }
            while (pos < text.length) {
                skipWhitespace()
                val key = parseStr()
                skipWhitespace()
                if (pos >= text.length || text[pos] != ':') {
                    throw IllegalArgumentException("Expected ':' at $pos")
                }
                pos++
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                if (pos < text.length && text[pos] == ',') {
                    pos++
                    continue
                }
                if (pos < text.length && text[pos] == '}') {
                    pos++
                    return map
                }
                throw IllegalArgumentException("Expected ',' or '}' at $pos")
            }
            throw IllegalArgumentException("Unterminated JSON object")
        }

        private fun parseArr(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (pos < text.length && text[pos] == ']') {
                pos++
                return list
            }
            while (pos < text.length) {
                list.add(parseValue())
                skipWhitespace()
                if (pos < text.length && text[pos] == ',') {
                    pos++
                    continue
                }
                if (pos < text.length && text[pos] == ']') {
                    pos++
                    return list
                }
                throw IllegalArgumentException("Expected ',' or ']' at $pos")
            }
            throw IllegalArgumentException("Unterminated JSON array")
        }

        private fun parseStr(): String {
            if (pos >= text.length || text[pos] != '"') {
                throw IllegalArgumentException("Expected '\"' at $pos")
            }
            pos++
            val sb = StringBuilder()
            while (pos < text.length) {
                val ch = text[pos++]
                if (ch == '"') return sb.toString()
                if (ch == '\\') {
                    if (pos >= text.length) throw IllegalArgumentException("Unterminated escape")
                    when (val esc = text[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > text.length) throw IllegalArgumentException("Invalid \\u escape")
                            val hex = text.substring(pos, pos + 4)
                            sb.append(hex.toInt(16).toChar())
                            pos += 4
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (text[pos] == '-') pos++
            while (pos < text.length && text[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < text.length && text[pos] == '.') {
                isFloat = true
                pos++
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            val numStr = text.substring(start, pos)
            return if (isFloat) numStr.toDouble() else numStr.toLong()
        }

        private fun expect(literal: String) {
            if (!text.startsWith(literal, pos)) {
                throw IllegalArgumentException("Expected '$literal' at $pos")
            }
            pos += literal.length
        }

        private fun skipWhitespace() {
            while (pos < text.length && text[pos] <= ' ') pos++
        }
    }
}
