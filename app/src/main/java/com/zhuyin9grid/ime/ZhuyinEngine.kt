package com.zhuyin9grid.ime

import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream

/**
 * Shared Zhuyin phonology tables, flick directions, and default layout helpers.
 */
object ZhuyinLayout {
    val INITIALS: Set<Char> = "ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙ".toSet()
    val MEDIALS: Set<Char> = "ㄧㄨㄩ".toSet()
    val RIMES: Set<Char> = "ㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄦ".toSet()
    val TONE_MARKS: Set<Char> = setOf('ˊ', 'ˇ', 'ˋ', '˙')

    val ALL_37_SYMBOLS: Set<Char> = INITIALS + MEDIALS + RIMES

    val QUICK_PUNCTUATIONS: List<String> = listOf("，", "。", "？", "！", "、", "：", "（", "）", "～")

    enum class FlickDirection(val symbolIndex: Int) {
        LEFT(0),
        UP(1),
        RIGHT(2),
        DOWN(3)
    }

    fun symbolClassRank(ch: Char): Int = when (ch) {
        in INITIALS -> 0
        in MEDIALS -> 1
        in RIMES -> 2
        else -> -1
    }

    fun isZhuyinSymbol(ch: Char): Boolean = ch in ALL_37_SYMBOLS

    fun isValidBopomofoChar(ch: Char): Boolean = ch in ALL_37_SYMBOLS || ch in TONE_MARKS

    fun toT9Digits(
        zhuyin: String,
        layout: ZhuyinLayoutPreset = ZhuyinLayoutPreset.TRADITIONAL_10
    ): String = layout.encodeZhuyin(zhuyin)
}

enum class ZhuyinTone(val mark: Char?, val label: String) {
    ANY(null, ""),
    FIRST(null, "ˉ一"),
    SECOND('ˊ', "ˊ二"),
    THIRD('ˇ', "ˇ三"),
    FOURTH('ˋ', "ˋ四"),
    NEUTRAL('˙', "˙輕");

    companion object {
        fun fromMark(ch: Char?): ZhuyinTone = when (ch) {
            'ˊ' -> SECOND
            'ˇ' -> THIRD
            'ˋ' -> FOURTH
            '˙' -> NEUTRAL
            null -> FIRST
            else -> FIRST
        }
    }
}

sealed class InputToken {
    abstract val displayText: String
    abstract fun keyCodeFor(layout: ZhuyinLayoutPreset): Char
    abstract fun matchesSymbol(symbol: Char, layout: ZhuyinLayoutPreset): Boolean

    data class Digit(val digit: Char) : InputToken() {
        override val displayText: String get() = digit.toString()
        override fun keyCodeFor(layout: ZhuyinLayoutPreset): Char = digit
        override fun matchesSymbol(symbol: Char, layout: ZhuyinLayoutPreset): Boolean =
            layout.symbolToKey[symbol] == digit
    }

    data class ExactSymbol(val symbol: Char) : InputToken() {
        init {
            require(ZhuyinLayout.isZhuyinSymbol(symbol)) { "Not a valid Zhuyin symbol: $symbol" }
        }

        override val displayText: String get() = symbol.toString()
        override fun keyCodeFor(layout: ZhuyinLayoutPreset): Char =
            layout.symbolToKey[symbol] ?: '0'

        override fun matchesSymbol(symbol: Char, layout: ZhuyinLayoutPreset): Boolean =
            this.symbol == symbol
    }

    data class ToneAnchor(val tone: ZhuyinTone) : InputToken() {
        init {
            require(tone != ZhuyinTone.ANY) { "ToneAnchor requires a concrete tone" }
        }

        override val displayText: String get() = tone.mark?.toString() ?: "ˉ"
        override fun keyCodeFor(layout: ZhuyinLayoutPreset): Char = ' '
        override fun matchesSymbol(symbol: Char, layout: ZhuyinLayoutPreset): Boolean = false
    }

    /**
     * Explicit toneless syllable delimiter (used when pressing 「不限」 or Space in manual-segmentation mode).
     */
    data object SyllableBreak : InputToken() {
        override val displayText: String get() = "'"
        override fun keyCodeFor(layout: ZhuyinLayoutPreset): Char = ' '
        override fun matchesSymbol(symbol: Char, layout: ZhuyinLayoutPreset): Boolean = false
    }
}

data class ZhuyinSyllable(
    val full: String,
    val phonetic: String,
    val t9Key: String,
    val tone: ZhuyinTone
)

data class DictEntry(
    val word: String,
    val zhuyin: String,
    val phoneticOnly: String,
    val t9Key: String,
    val initialsKey: String,
    val syllables: List<ZhuyinSyllable>,
    val lastTone: ZhuyinTone,
    val baseFreq: Int,
    val logBaseProb: Double = kotlin.math.ln((baseFreq.toDouble() + 1.0) / CORPUS_TOTAL_MASS)
) {
    companion object {
        const val CORPUS_TOTAL_MASS = 50_000_000.0
    }
}

enum class MatchTier(val priority: Int) {
    EXACT(0),
    VITERBI_SENTENCE(1),
    PARTIAL_PREFIX(2),
    PREFIX(3),
    INITIALS(4)
}

data class Candidate(
    val entry: DictEntry,
    val tier: MatchTier,
    val score: Long,
    val consumedTokenCount: Int,
    val segments: List<DictEntry> = listOf(entry)
)

data class QueryResult(
    val readings: List<String>,
    val candidates: List<Candidate>,
    val hasFirstToneMatches: Boolean,
    val isFuzzyCorrected: Boolean = false
)

data class DictionaryStats(
    val totalEntries: Int,
    val singleCharEntries: Int,
    val uniqueSingleChars: Int,
    val phraseEntries: Int,
    val malformedLines: Int
)

interface UserFrequencyStore {
    val hasUnigrams: Boolean get() = true
    val hasBigrams: Boolean get() = true
    fun getUnigramCount(word: String, zhuyin: String): Int
    fun incrementUnigramCount(word: String, zhuyin: String): Int
    fun getBigramCount(prevWord: String, nextWord: String): Int
    fun incrementBigramCount(prevWord: String, nextWord: String): Int
    fun getBigramsAfter(prevWord: String, limit: Int = 8): List<Pair<String, Int>> = emptyList()
}

class InMemoryUserFrequencyStore : UserFrequencyStore {
    private val unigrams = HashMap<String, Int>()
    private val bigrams = HashMap<String, Int>()

    override val hasUnigrams: Boolean get() = unigrams.isNotEmpty()
    override val hasBigrams: Boolean get() = bigrams.isNotEmpty()

    override fun getUnigramCount(word: String, zhuyin: String): Int =
        if (unigrams.isEmpty()) 0 else (unigrams["$word|$zhuyin"] ?: 0)

    override fun incrementUnigramCount(word: String, zhuyin: String): Int {
        val key = "$word|$zhuyin"
        val next = (unigrams[key] ?: 0) + 1
        unigrams[key] = next
        return next
    }

    override fun getBigramCount(prevWord: String, nextWord: String): Int =
        if (bigrams.isEmpty()) 0 else (bigrams["$prevWord>$nextWord"] ?: 0)

    override fun incrementBigramCount(prevWord: String, nextWord: String): Int {
        val key = "$prevWord>$nextWord"
        val next = (bigrams[key] ?: 0) + 1
        bigrams[key] = next
        return next
    }

    override fun getBigramsAfter(prevWord: String, limit: Int): List<Pair<String, Int>> {
        if (bigrams.isEmpty() || prevWord.isEmpty()) return emptyList()
        val prefix = "$prevWord>"
        return bigrams.entries
            .filter { it.key.startsWith(prefix) }
            .sortedByDescending { it.value }
            .take(limit)
            .map { it.key.substring(prefix.length) to it.value }
    }
}

/**
 * Dynamic multi-layout Zhuyin engine supporting live background index rebuilding
 * across all 5 keypad presets (HTC/TouchPal 11, Improved 11 Light/Medium, Samsung 10, Traditional 10),
 * DAG + Viterbi Beam Search, tone hard anchors, manual/auto segmentation, incremental selection,
 * and unigram + bigram personal learning.
 */
class ZhuyinEngine(
    private val userFreqStore: UserFrequencyStore = InMemoryUserFrequencyStore(),
    initialLayout: ZhuyinLayoutPreset = ZhuyinLayoutPreset.DEFAULT
) {
    private data class RawDictRecord(
        val word: String,
        val zhuyin: String,
        val phoneticOnly: String,
        val syllables: List<ZhuyinSyllable>,
        val lastTone: ZhuyinTone,
        val baseFreq: Int,
        val logBaseProb: Double,
        val isMultiChar: Boolean
    )

    private class CompiledIndex(
        val layout: ZhuyinLayoutPreset,
        val trie: ZhuyinTrie,
        val initialsIndex: Map<String, List<DictEntry>>,
        val decoder: ViterbiDecoder
    )

    private data class AssociationEntry(
        val nextText: String,
        val freq: Int
    )

    @Volatile
    private var rawRecords: List<RawDictRecord> = emptyList()

    @Volatile
    private var compiledIndex: CompiledIndex = buildEmptyIndex(initialLayout)

    @Volatile
    private var exactPhoneticIndex: Map<String, List<DictEntry>> = emptyMap()

    @Volatile
    private var exactMaxPhoneticLen: Int = 0

    @Volatile
    private var nextWordIndex: Map<String, List<AssociationEntry>> = emptyMap()

    @Volatile
    var stats: DictionaryStats = DictionaryStats(0, 0, 0, 0, 0)
        private set

    @Volatile
    var loadedEntryCount: Int = 0
        private set

    @Volatile
    var lastLoadError: String? = null
        private set

    private val cacheLock = Any()
    private val queryCache = object : LinkedHashMap<String, QueryResult>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, QueryResult>?): Boolean =
            size > QUERY_CACHE_CAPACITY
    }

    val currentLayout: ZhuyinLayoutPreset
        get() = compiledIndex.layout

    val isLoaded: Boolean
        get() = loadedEntryCount > 0

    fun invalidateCache() {
        synchronized(cacheLock) {
            queryCache.clear()
        }
    }

    private fun buildEmptyIndex(layout: ZhuyinLayoutPreset): CompiledIndex {
        val emptyTrie = ZhuyinTrie()
        return CompiledIndex(
            layout = layout,
            trie = emptyTrie,
            initialsIndex = emptyMap(),
            decoder = ViterbiDecoder(emptyTrie, userFreqStore)
        )
    }

    fun loadFromGzipStream(
        inputStream: InputStream,
        layout: ZhuyinLayoutPreset = currentLayout
    ): DictionaryStats {
        return try {
            GZIPInputStream(BufferedInputStream(inputStream, 32 * 1024), 32 * 1024).use { gz ->
                loadFromStream(gz, layout)
            }
        } catch (t: Throwable) {
            lastLoadError = "${t.javaClass.simpleName}: ${t.message ?: "GZIP 解壓失敗"}"
            throw t
        }
    }

    fun loadFromStream(
        inputStream: InputStream,
        layout: ZhuyinLayoutPreset = currentLayout
    ): DictionaryStats {
        return try {
            BufferedReader(InputStreamReader(inputStream, StandardCharsets.UTF_8), 32 * 1024).use { reader ->
                loadFromReader(reader, layout)
            }
        } catch (t: Throwable) {
            lastLoadError = "${t.javaClass.simpleName}: ${t.message ?: "詞庫讀取失敗"}"
            throw t
        }
    }

    fun loadFromReader(
        reader: BufferedReader,
        layout: ZhuyinLayoutPreset = currentLayout
    ): DictionaryStats {
        val records = ArrayList<RawDictRecord>(165_000)
        var singleCharEntries = 0
        var phraseEntries = 0
        var malformedLines = 0
        val uniqueSingles = HashSet<String>(22_000)

        reader.forEachLine { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachLine

            val parts = line.split('\t')
            if (parts.size != 3) {
                malformedLines++
                return@forEachLine
            }

            val word = parts[0].trim()
            val zhuyin = parts[1].trim()
            val freq = parts[2].trim().toIntOrNull()
            if (word.isEmpty() || zhuyin.isEmpty() || freq == null || freq < 0) {
                malformedLines++
                return@forEachLine
            }

            val codePointCount = word.codePointCount(0, word.length)
            val syllables = splitSyllables(zhuyin, codePointCount, layout)
            if (syllables == null || syllables.isEmpty()) {
                malformedLines++
                return@forEachLine
            }

            val phoneticBuilder = StringBuilder(zhuyin.length)
            for (syl in syllables) {
                phoneticBuilder.append(syl.phonetic)
            }

            val isMultiChar = codePointCount > 1
            if (isMultiChar) {
                phraseEntries++
            } else {
                singleCharEntries++
                uniqueSingles.add(word)
            }

            records.add(
                RawDictRecord(
                    word = word,
                    zhuyin = zhuyin,
                    phoneticOnly = phoneticBuilder.toString(),
                    syllables = syllables,
                    lastTone = syllables.last().tone,
                    baseFreq = freq,
                    logBaseProb = kotlin.math.ln((freq.toDouble() + 1.0) / DictEntry.CORPUS_TOTAL_MASS),
                    isMultiChar = isMultiChar
                )
            )
        }

        rawRecords = records
        nextWordIndex = buildNextWordAssociationIndex(records)
        compiledIndex = compileIndexForLayout(records, layout, buildExactIndex = true)
        invalidateCache()

        val loadedStats = DictionaryStats(
            totalEntries = records.size,
            singleCharEntries = singleCharEntries,
            uniqueSingleChars = uniqueSingles.size,
            phraseEntries = phraseEntries,
            malformedLines = malformedLines
        )
        stats = loadedStats
        loadedEntryCount = records.size
        lastLoadError = if (records.isEmpty()) "詞庫檔案為空或格式無效" else null
        return loadedStats
    }

    private fun buildNextWordAssociationIndex(
        records: List<RawDictRecord>
    ): Map<String, List<AssociationEntry>> {
        val rawMap = HashMap<String, HashMap<String, Int>>(24_000)

        fun addAssoc(prefix: String, continuation: String, freq: Int) {
            if (prefix.isEmpty() || continuation.isEmpty()) return
            val bucket = rawMap.getOrPut(prefix) { HashMap(4) }
            val existing = bucket[continuation]
            if (existing == null || freq > existing) {
                bucket[continuation] = freq
            }
        }

        for (rec in records) {
            if (!rec.isMultiChar) continue
            val w = rec.word
            if (w.length < 2 || w.length > 6) continue
            // 1-char prefix -> remainder (e.g., 觸 -> 寶, 控, 發, 碰, 及)
            addAssoc(w.substring(0, 1), w.substring(1), rec.baseFreq)
            // 2-char prefix -> remainder (e.g., 習慣 -> 了, 用, 的, 性)
            if (w.length >= 3) {
                addAssoc(w.substring(0, 2), w.substring(2), rec.baseFreq)
            }
        }

        val finalized = HashMap<String, List<AssociationEntry>>(rawMap.size)
        for ((prefix, bucket) in rawMap) {
            val top = bucket.entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key.length })
                .take(MAX_ASSOCIATIONS_PER_PREFIX)
                .map { AssociationEntry(it.key, it.value) }
            finalized[prefix] = top
        }
        return finalized
    }

    /**
     * Returns next-word association suggestions immediately after committing [previousWord],
     * blending personal Bigram history with the 130k+ dictionary prefix continuation index.
     */
    fun getNextWordAssociations(previousWord: String, maxResults: Int = 14): List<String> {
        if (previousWord.isEmpty() || !isLoaded) return emptyList()
        val result = ArrayList<String>(maxResults)
        val seen = HashSet<String>(maxResults * 2)

        // 1. Personal Bigram history takes highest priority
        if (userFreqStore.hasBigrams) {
            for ((nextWord, _) in userFreqStore.getBigramsAfter(previousWord, maxResults)) {
                if (seen.add(nextWord)) {
                    result.add(nextWord)
                    if (result.size >= maxResults) return result
                }
            }
        }

        // 2. Full previousWord prefix continuations from dictionary
        val idx = nextWordIndex
        idx[previousWord]?.let { list ->
            for (item in list) {
                if (seen.add(item.nextText)) {
                    result.add(item.nextText)
                    if (result.size >= maxResults) return result
                }
            }
        }

        // 3. Fallback to trailing 2-char or 1-char suffix if previousWord is a longer phrase
        if (previousWord.length > 2) {
            idx[previousWord.substring(previousWord.length - 2)]?.let { list ->
                for (item in list) {
                    if (seen.add(item.nextText)) {
                        result.add(item.nextText)
                        if (result.size >= maxResults) return result
                    }
                }
            }
        }
        if (previousWord.length > 1) {
            idx[previousWord.substring(previousWord.length - 1)]?.let { list ->
                for (item in list) {
                    if (seen.add(item.nextText)) {
                        result.add(item.nextText)
                        if (result.size >= maxResults) return result
                    }
                }
            }
        }
        return result
    }

    /**
     * Rebuilds the Trie and initials index for [newLayout] in-memory from already-parsed records
     * and atomically swaps the active index snapshot.
     */
    fun rebuildForLayout(newLayout: ZhuyinLayoutPreset) {
        val current = compiledIndex
        if (current.layout == newLayout && (rawRecords.isEmpty() || current.trie.maxKeyLength > 0)) {
            return
        }
        val records = rawRecords
        if (records.isEmpty()) {
            compiledIndex = buildEmptyIndex(newLayout)
            invalidateCache()
            return
        }
        compiledIndex = compileIndexForLayout(records, newLayout)
        invalidateCache()
    }

    private fun compileIndexForLayout(
        records: List<RawDictRecord>,
        layout: ZhuyinLayoutPreset,
        buildExactIndex: Boolean = false
    ): CompiledIndex {
        val newTrie = ZhuyinTrie()
        val newInitials = HashMap<String, MutableList<DictEntry>>(24_000)
        val newExactPhonetic = if (buildExactIndex) HashMap<String, MutableList<DictEntry>>(64_000) else null
        var maxExactLen = 0
        val keyBuf = StringBuilder(24)
        val initBuf = StringBuilder(12)

        for (rec in records) {
            keyBuf.setLength(0)
            initBuf.setLength(0)
            val reencodedSyllables = ArrayList<ZhuyinSyllable>(rec.syllables.size)
            for (syl in rec.syllables) {
                val sylKey = layout.encodeZhuyin(syl.phonetic)
                keyBuf.append(sylKey)
                if (sylKey.isNotEmpty()) {
                    initBuf.append(sylKey[0])
                }
                reencodedSyllables.add(
                    ZhuyinSyllable(
                        full = syl.full,
                        phonetic = syl.phonetic,
                        t9Key = sylKey,
                        tone = syl.tone
                    )
                )
            }
            val entry = DictEntry(
                word = rec.word,
                zhuyin = rec.zhuyin,
                phoneticOnly = rec.phoneticOnly,
                t9Key = keyBuf.toString(),
                initialsKey = initBuf.toString(),
                syllables = reencodedSyllables,
                lastTone = rec.lastTone,
                baseFreq = rec.baseFreq,
                logBaseProb = rec.logBaseProb
            )
            newTrie.insert(entry)
            if (newExactPhonetic != null) {
                newExactPhonetic.getOrPut(entry.phoneticOnly) { ArrayList(2) }.add(entry)
                if (entry.phoneticOnly.length > maxExactLen) {
                    maxExactLen = entry.phoneticOnly.length
                }
            }
            if (rec.isMultiChar) {
                newInitials.getOrPut(entry.initialsKey) { ArrayList(4) }.add(entry)
            }
        }

        newTrie.finalizeOrder()
        for (list in newInitials.values) {
            list.sortByDescending { it.baseFreq }
        }
        if (newExactPhonetic != null) {
            for (list in newExactPhonetic.values) {
                list.sortByDescending { it.baseFreq }
            }
            exactPhoneticIndex = newExactPhonetic
            exactMaxPhoneticLen = maxExactLen
        }
        return CompiledIndex(
            layout = layout,
            trie = newTrie,
            initialsIndex = newInitials,
            decoder = ViterbiDecoder(newTrie, userFreqStore)
        )
    }

    fun recordCandidateSelection(candidate: Candidate, previousCommittedWord: String? = null) {
        var prev = previousCommittedWord
        for (segment in candidate.segments) {
            userFreqStore.incrementUnigramCount(segment.word, segment.zhuyin)
            if (!prev.isNullOrEmpty()) {
                userFreqStore.incrementBigramCount(prev, segment.word)
            }
            prev = segment.word
        }
        invalidateCache()
    }

    fun queryKeyCodes(
        keyCodes: String,
        toneFilter: ZhuyinTone = ZhuyinTone.ANY,
        lockedReading: String? = null,
        maxResults: Int = 80,
        previousCommittedWord: String? = null,
        autoSegment: Boolean = true
    ): QueryResult {
        val tokens = keyCodes.map { ch ->
            require(ZhuyinLayoutPreset.isValidKeyCode(ch)) { "Invalid layout key code: $ch" }
            InputToken.Digit(ch)
        }
        return query(tokens, toneFilter, lockedReading, maxResults, previousCommittedWord, autoSegment)
    }

    fun queryDigits(
        digits: String,
        toneFilter: ZhuyinTone = ZhuyinTone.ANY,
        lockedReading: String? = null,
        maxResults: Int = 80,
        previousCommittedWord: String? = null,
        autoSegment: Boolean = true
    ): QueryResult = queryKeyCodes(digits, toneFilter, lockedReading, maxResults, previousCommittedWord, autoSegment)

    fun query(
        tokens: List<InputToken>,
        toneFilter: ZhuyinTone = ZhuyinTone.ANY,
        lockedReading: String? = null,
        maxResults: Int = 80,
        previousCommittedWord: String? = null,
        autoSegment: Boolean = true,
        enableFuzzyCorrection: Boolean = false,
        useFullKeyboard: Boolean = false
    ): QueryResult {
        if (tokens.isEmpty() || !isLoaded) {
            return QueryResult(emptyList(), emptyList(), hasFirstToneMatches = false)
        }

        val snapshot = compiledIndex
        val cacheKey = buildQueryCacheKey(
            layout = snapshot.layout,
            tokens = tokens,
            toneFilter = toneFilter,
            lockedReading = lockedReading,
            maxResults = maxResults,
            previousCommittedWord = previousCommittedWord,
            autoSegment = autoSegment,
            enableFuzzyCorrection = enableFuzzyCorrection,
            useFullKeyboard = useFullKeyboard
        )
        synchronized(cacheLock) {
            queryCache[cacheKey]?.let { return it }
        }

        val parsed = ParsedInput.parse(
            rawTokens = tokens,
            layout = snapshot.layout,
            trailingToneFilter = toneFilter,
            autoSegment = autoSegment
        )
        if (parsed.phoneticLength == 0) {
            return QueryResult(emptyList(), emptyList(), hasFirstToneMatches = false)
        }

        val hasFirstToneMatches = checkHasFirstToneMatches(snapshot, parsed)
        val bestByWordAndReading = LinkedHashMap<String, Candidate>(160)

        fun consider(
            entry: DictEntry,
            tier: MatchTier,
            score: Long,
            consumedRawCount: Int,
            segments: List<DictEntry> = listOf(entry)
        ) {
            val key = "${entry.word}\t${entry.zhuyin}"
            val existing = bestByWordAndReading[key]
            if (existing == null ||
                tier.priority < existing.tier.priority ||
                (tier.priority == existing.tier.priority && consumedRawCount > existing.consumedTokenCount) ||
                (tier.priority == existing.tier.priority &&
                    consumedRawCount == existing.consumedTokenCount &&
                    score > existing.score)
            ) {
                bestByWordAndReading[key] = Candidate(entry, tier, score, consumedRawCount, segments)
            }
        }

        val fullRawCount = tokens.size
        val isAllExactSymbols = parsed.phoneticTokens.all { it is InputToken.ExactSymbol }

        if (useFullKeyboard || isAllExactSymbols) {
            val phoneticStr = buildString(parsed.phoneticLength) {
                for (tok in parsed.phoneticTokens) {
                    if (tok is InputToken.ExactSymbol) append(tok.symbol)
                }
            }
            if (phoneticStr.length == parsed.phoneticLength) {
                // 1a. Direct O(1) exact phonetic lookup (zero 9-grid collision!)
                exactPhoneticIndex[phoneticStr]?.let { entries ->
                    for (entry in entries) {
                        if (parsed.matchesEntryAt(entry, 0, parsed.phoneticLength)) {
                            consider(
                                entry = entry,
                                tier = MatchTier.EXACT,
                                score = computeUnigramScore(entry, previousCommittedWord, bonus = 10_000L),
                                consumedRawCount = fullRawCount
                            )
                        }
                    }
                }
                // 1b. Exact phonetic Viterbi segmentation for continuous 41-key sentences
                val exactSentences = decodeExactPhoneticViterbi(
                    snapshot = snapshot,
                    phonetic = phoneticStr,
                    parsed = parsed,
                    previousCommittedWord = previousCommittedWord
                )
                for ((segments, score) in exactSentences) {
                    if (segments.size < 2) continue
                    val combinedWord = buildString { for (s in segments) append(s.word) }
                    val combinedZhuyin = buildString { for (s in segments) append(s.zhuyin) }
                    val combinedPhonetic = buildString { for (s in segments) append(s.phoneticOnly) }
                    val combinedT9 = buildString { for (s in segments) append(s.t9Key) }
                    val combinedInitials = buildString { for (s in segments) append(s.initialsKey) }
                    val combinedSyls = segments.flatMap { it.syllables }
                    val combinedEntry = DictEntry(
                        word = combinedWord,
                        zhuyin = combinedZhuyin,
                        phoneticOnly = combinedPhonetic,
                        t9Key = combinedT9,
                        initialsKey = combinedInitials,
                        syllables = combinedSyls,
                        lastTone = segments.last().lastTone,
                        baseFreq = segments.minOf { it.baseFreq }
                    )
                    consider(
                        entry = combinedEntry,
                        tier = MatchTier.VITERBI_SENTENCE,
                        score = score,
                        consumedRawCount = fullRawCount,
                        segments = segments
                    )
                }
                // 1c. Partial-prefix exact phonetic matches for incremental selection
                if (parsed.phoneticLength >= 2) {
                    val maxLen = minOf(parsed.phoneticLength - 1, exactMaxPhoneticLen)
                    for (end in maxLen downTo 1) {
                        if (!autoSegment && !parsed.hardBreaks[end]) continue
                        val prefixEntries = exactPhoneticIndex[phoneticStr.substring(0, end)] ?: continue
                        val consumedRaw = parsed.rawCountAfterPhonetic[end]
                        var added = 0
                        for (entry in prefixEntries) {
                            if (!parsed.matchesEntryAt(entry, 0, end)) continue
                            consider(
                                entry = entry,
                                tier = MatchTier.PARTIAL_PREFIX,
                                score = computeUnigramScore(entry, previousCommittedWord, bonus = 0L),
                                consumedRawCount = consumedRaw
                            )
                            added++
                            if (added >= 18) break
                        }
                    }
                }
            }
        }

        // 1. Direct exact Trie match covering the entire phonetic input
        val exactEntries = snapshot.trie.findExact(parsed.digitString)
        for (entry in exactEntries) {
            if (parsed.matchesEntryAt(entry, 0, parsed.phoneticLength)) {
                consider(
                    entry = entry,
                    tier = MatchTier.EXACT,
                    score = computeUnigramScore(entry, previousCommittedWord, bonus = 5_000L),
                    consumedRawCount = fullRawCount
                )
            }
        }

        // 2. DAG + Viterbi Beam Search Top-K continuous sentence decoding
        val decodedSentences = snapshot.decoder.decodeTopK(
            parsed = parsed,
            previousCommittedWord = previousCommittedWord
        )
        for (decoded in decodedSentences) {
            if (decoded.segments.size < 2) continue
            val scaledScore = (decoded.score * 1000.0).toLong()
            consider(
                entry = decoded.combinedEntry,
                tier = MatchTier.VITERBI_SENTENCE,
                score = scaledScore,
                consumedRawCount = fullRawCount,
                segments = decoded.segments
            )
        }

        // 3. Partial-prefix exact matches for incremental selection (逐步選字)
        val hasTrailingToneAnchor = parsed.toneAnchors[parsed.phoneticLength] != null
        val allowPartialPrefix = parsed.phoneticLength >= 2 &&
            (!hasTrailingToneAnchor || parsed.phoneticLength >= 4 || parsed.hardBreaks.drop(1).dropLast(1).any { it })
        if (allowPartialPrefix) {
            snapshot.trie.walkMatchesFrom(
                parsed.digits,
                start = 0,
                maxLength = parsed.phoneticLength - 1
            ) { prefixEnd, subEntries ->
                if (!autoSegment && !parsed.hardBreaks[prefixEnd]) return@walkMatchesFrom
                val consumedRaw = parsed.rawCountAfterPhonetic[prefixEnd]
                var addedForLen = 0
                for (entry in subEntries) {
                    if (!parsed.matchesEntryAt(entry, 0, prefixEnd)) continue
                    consider(
                        entry = entry,
                        tier = MatchTier.PARTIAL_PREFIX,
                        score = computeUnigramScore(entry, previousCommittedWord, bonus = 0L),
                        consumedRawCount = consumedRaw
                    )
                    addedForLen++
                    if (addedForLen >= 24) break
                }
            }
        }

        // 4. Trie prefix completions (predictive completion when mid-syllable)
        if (!parsed.hasAnyBreak && parsed.phoneticLength <= 10) {
            val maxCompletions = if (exactEntries.isEmpty() && decodedSentences.isEmpty()) 60 else 25
            val completions = snapshot.trie.findPrefixCompletions(
                keyCodes = parsed.digitString,
                maxEntries = maxCompletions,
                maxPerNode = 5
            ) { entry ->
                (!autoSegment && entry.syllables.size == 1 || autoSegment) &&
                    (!parsed.hasExactSymbolConstraint || matchesPhoneticPrefix(entry, parsed))
            }
            for (entry in completions) {
                val penalty = (entry.t9Key.length - parsed.phoneticLength).coerceAtLeast(0).toLong() * 500L
                consider(
                    entry = entry,
                    tier = MatchTier.PREFIX,
                    score = computeUnigramScore(entry, previousCommittedWord, bonus = -penalty),
                    consumedRawCount = fullRawCount
                )
            }
        }

        // 5. Initials shorthand (簡拼) when autoSegment is on and no breaks are present
        if (autoSegment && !parsed.hasAnyBreak && parsed.phoneticLength in 2..6) {
            val initMatches = snapshot.initialsIndex[parsed.digitString]
            if (initMatches != null) {
                var added = 0
                for (entry in initMatches) {
                    if (entry.t9Key.length > parsed.phoneticLength && matchesInitials(entry, parsed)) {
                        consider(
                            entry = entry,
                            tier = MatchTier.INITIALS,
                            score = computeUnigramScore(entry, previousCommittedWord, bonus = 0L),
                            consumedRawCount = fullRawCount
                        )
                        added++
                        if (added >= 20) break
                    }
                }
            }
        }

        val sortedAll = bestByWordAndReading.values.sortedWith(CANDIDATE_COMPARATOR)

        // Build complete, non-truncated, base-phonetic grouped readings in strict 5-tone order
        val readings = buildGroupedReadings(sortedAll)
        val readingSet = readings.toHashSet()

        val finalCandidates = if (lockedReading != null && lockedReading in readingSet) {
            sortedAll.filter { it.entry.zhuyin == lockedReading }
        } else {
            sortedAll
        }

        val dedupedWords = ArrayList<Candidate>(minOf(finalCandidates.size, maxResults))
        val seenWords = HashSet<String>(maxResults)
        for (cand in finalCandidates) {
            if (seenWords.add(cand.entry.word)) {
                dedupedWords.add(cand)
                if (dedupedWords.size >= maxResults) break
            }
        }

        var result = QueryResult(
            readings = readings,
            candidates = dedupedWords,
            hasFirstToneMatches = hasFirstToneMatches
        )
        if (result.candidates.isEmpty() && enableFuzzyCorrection && lockedReading == null) {
            val fuzzy = tryFuzzyAdjacentCorrection(
                snapshot = snapshot,
                tokens = tokens,
                toneFilter = toneFilter,
                maxResults = maxResults,
                previousCommittedWord = previousCommittedWord,
                autoSegment = autoSegment,
                useFullKeyboard = useFullKeyboard
            )
            if (fuzzy != null && fuzzy.candidates.isNotEmpty()) {
                result = fuzzy
            }
        }
        synchronized(cacheLock) {
            queryCache[cacheKey] = result
        }
        return result
    }

    private fun decodeExactPhoneticViterbi(
        snapshot: CompiledIndex,
        phonetic: String,
        parsed: ParsedInput,
        previousCommittedWord: String?
    ): List<Pair<List<DictEntry>, Long>> {
        val n = phonetic.length
        if (n < 2 || n > 30) return emptyList()
        data class ExactPath(val segments: List<DictEntry>, val score: Long)

        val beamSize = 6
        val dp = Array<MutableList<ExactPath>>(n + 1) { ArrayList(beamSize) }
        dp[0].add(ExactPath(emptyList(), 0L))

        val maxLen = minOf(n, exactMaxPhoneticLen)
        for (start in 0 until n) {
            val states = dp[start]
            if (states.isEmpty()) continue
            val maxEnd = minOf(n, start + maxLen)
            for (end in (start + 1)..maxEnd) {
                val entries = exactPhoneticIndex[phonetic.substring(start, end)] ?: continue
                var matchedCount = 0
                for (entry in entries) {
                    if (!parsed.matchesEntryAt(entry, start, end)) continue
                    val wordLenBonus = if (entry.syllables.size >= 2) entry.syllables.size.toLong() * 80_000L else 0L
                    val entryScore = computeUnigramScore(entry, previousCommittedWord, bonus = wordLenBonus)
                    for (prev in states) {
                        val biBonus = if (prev.segments.isNotEmpty() && userFreqStore.hasBigrams) {
                            userFreqStore.getBigramCount(prev.segments.last().word, entry.word).toLong() * USER_BIGRAM_WEIGHT
                        } else {
                            0L
                        }
                        val nextScore = prev.score + entryScore + biBonus
                        val target = dp[end]
                        target.add(ExactPath(prev.segments + entry, nextScore))
                    }
                    matchedCount++
                    if (matchedCount >= 3) break
                }
            }
            // Keep top beamSize states per position for speed
            for (pos in (start + 1)..maxEnd) {
                val list = dp[pos]
                if (list.size > beamSize) {
                    list.sortByDescending { it.score }
                    while (list.size > beamSize) list.removeAt(list.lastIndex)
                }
            }
        }
        return dp[n].sortedByDescending { it.score }.map { it.segments to it.score }
    }

    private fun tryFuzzyAdjacentCorrection(
        snapshot: CompiledIndex,
        tokens: List<InputToken>,
        toneFilter: ZhuyinTone,
        maxResults: Int,
        previousCommittedWord: String?,
        autoSegment: Boolean,
        useFullKeyboard: Boolean
    ): QueryResult? {
        val phoneticPositions = ArrayList<Int>(tokens.size)
        for (i in tokens.indices) {
            val t = tokens[i]
            if (t is InputToken.Digit || t is InputToken.ExactSymbol) {
                phoneticPositions.add(i)
            }
        }
        if (phoneticPositions.isEmpty() || phoneticPositions.size > MAX_FUZZY_INPUT_LEN) return null

        val gridNeighbors = if (!useFullKeyboard) {
            FullZhuyinLayout.adjacentKeysFor9Grid(snapshot.layout)
        } else {
            emptyMap()
        }

        fun neighborsOf(token: InputToken): List<InputToken> = when {
            useFullKeyboard && token is InputToken.ExactSymbol ->
                FullZhuyinLayout.ADJACENT_SYMBOLS_41[token.symbol]
                    ?.map { InputToken.ExactSymbol(it) }
                    ?: emptyList()
            token is InputToken.Digit ->
                gridNeighbors[token.digit]
                    ?.map { InputToken.Digit(it) }
                    ?: emptyList()
            token is InputToken.ExactSymbol -> {
                val key = token.keyCodeFor(snapshot.layout)
                gridNeighbors[key]
                    ?.map { InputToken.Digit(it) }
                    ?: emptyList()
            }
            else -> emptyList()
        }

        val aggregated = LinkedHashMap<String, Candidate>(64)

        fun collectVariant(variantTokens: List<InputToken>, penalty: Long) {
            val subResult = query(
                tokens = variantTokens,
                toneFilter = toneFilter,
                lockedReading = null,
                maxResults = 16,
                previousCommittedWord = previousCommittedWord,
                autoSegment = autoSegment,
                enableFuzzyCorrection = false,
                useFullKeyboard = useFullKeyboard
            )
            for (cand in subResult.candidates) {
                if (cand.tier != MatchTier.EXACT && cand.tier != MatchTier.VITERBI_SENTENCE) continue
                val key = "${cand.entry.word}\t${cand.entry.zhuyin}"
                val penalizedScore = cand.score - penalty
                val existing = aggregated[key]
                if (existing == null ||
                    cand.tier.priority < existing.tier.priority ||
                    (cand.tier.priority == existing.tier.priority && penalizedScore > existing.score)
                ) {
                    aggregated[key] = cand.copy(score = penalizedScore)
                }
            }
        }

        // Pass 1: 1-key orthogonal adjacent substitution
        val mutable = tokens.toMutableList()
        val neighborCache = ArrayList<List<InputToken>>(phoneticPositions.size)
        for (pos in phoneticPositions) {
            val ns = neighborsOf(tokens[pos])
            neighborCache.add(ns)
            val original = mutable[pos]
            for (alt in ns) {
                mutable[pos] = alt
                collectVariant(mutable, FUZZY_ONE_KEY_PENALTY)
            }
            mutable[pos] = original
        }

        // Pass 2: bounded 2-key orthogonal adjacent substitution (for length 3..8 when 1-key found nothing)
        if (aggregated.isEmpty() && phoneticPositions.size in 3..8) {
            var probes = 0
            outer@ for (i in phoneticPositions.indices) {
                val posI = phoneticPositions[i]
                val origI = mutable[posI]
                for (altI in neighborCache[i]) {
                    mutable[posI] = altI
                    for (j in (i + 1) until phoneticPositions.size) {
                        val posJ = phoneticPositions[j]
                        val origJ = mutable[posJ]
                        for (altJ in neighborCache[j]) {
                            mutable[posJ] = altJ
                            collectVariant(mutable, FUZZY_TWO_KEY_PENALTY)
                            probes++
                            if (probes >= MAX_FUZZY_TWO_KEY_PROBES) {
                                mutable[posJ] = origJ
                                mutable[posI] = origI
                                break@outer
                            }
                        }
                        mutable[posJ] = origJ
                    }
                }
                mutable[posI] = origI
            }
        }

        if (aggregated.isEmpty()) return null
        val sortedAll = aggregated.values.sortedWith(CANDIDATE_COMPARATOR)
        val readings = buildGroupedReadings(sortedAll)
        val deduped = ArrayList<Candidate>(minOf(sortedAll.size, maxResults))
        val seenWords = HashSet<String>(maxResults)
        for (cand in sortedAll) {
            if (seenWords.add(cand.entry.word)) {
                deduped.add(cand)
                if (deduped.size >= maxResults) break
            }
        }
        return QueryResult(
            readings = readings,
            candidates = deduped,
            hasFirstToneMatches = sortedAll.any { it.entry.lastTone == ZhuyinTone.FIRST },
            isFuzzyCorrected = true
        )
    }

    /**
     * Groups readings cleanly so users never see missing 4th tones or jumping tone order:
     * 1. Category 0: ALL valid single-syllable exact matches (NEVER truncated).
     * 2. Category 1: Multi-syllable combinations (EXACT + VITERBI_SENTENCE + PARTIAL_PREFIX).
     * Within each category:
     * - Grouped by toneless base phonetic (e.g., ㄔㄨ, ㄔㄤ, ㄧㄤ).
     * - Groups sorted descending by group's highest candidate score.
     * - Inside each group, strictly ordered by 5-tone order: FIRST -> SECOND -> THIRD -> FOURTH -> NEUTRAL.
     */
    private fun buildGroupedReadings(sortedAll: List<Candidate>): List<String> {
        data class ReadingInfo(
            val zhuyin: String,
            val basePhonetic: String,
            val syllables: List<ZhuyinSyllable>,
            var bestScore: Long,
            var bestFreq: Int
        )

        val singleGroups = HashMap<String, HashMap<String, ReadingInfo>>()
        val multiGroups = HashMap<String, HashMap<String, ReadingInfo>>()

        fun record(
            target: HashMap<String, HashMap<String, ReadingInfo>>,
            cand: Candidate
        ) {
            val entry = cand.entry
            val base = entry.phoneticOnly
            val bucket = target.getOrPut(base) { HashMap(6) }
            val existing = bucket[entry.zhuyin]
            if (existing == null) {
                bucket[entry.zhuyin] = ReadingInfo(
                    zhuyin = entry.zhuyin,
                    basePhonetic = base,
                    syllables = entry.syllables,
                    bestScore = cand.score,
                    bestFreq = entry.baseFreq
                )
            } else {
                if (cand.score > existing.bestScore) existing.bestScore = cand.score
                if (entry.baseFreq > existing.bestFreq) existing.bestFreq = entry.baseFreq
            }
        }

        for (cand in sortedAll) {
            val sylCount = cand.entry.syllables.size
            when {
                cand.tier == MatchTier.EXACT && sylCount == 1 -> record(singleGroups, cand)
                sylCount >= 2 && (cand.tier == MatchTier.EXACT || cand.tier == MatchTier.VITERBI_SENTENCE) ->
                    record(multiGroups, cand)
            }
        }

        // If no exact/viterbi readings exist yet (e.g. mid-syllable prefix), fall back to prefix/partial readings
        if (singleGroups.isEmpty() && multiGroups.isEmpty()) {
            for (cand in sortedAll) {
                if (cand.entry.syllables.size == 1) {
                    record(singleGroups, cand)
                } else {
                    record(multiGroups, cand)
                }
            }
        }

        fun compareReadingTones(a: ReadingInfo, b: ReadingInfo): Int {
            val len = minOf(a.syllables.size, b.syllables.size)
            for (i in 0 until len) {
                val diff = toneSortRank(a.syllables[i].tone).compareTo(toneSortRank(b.syllables[i].tone))
                if (diff != 0) return diff
            }
            val sizeDiff = a.syllables.size.compareTo(b.syllables.size)
            if (sizeDiff != 0) return sizeDiff
            return b.bestScore.compareTo(a.bestScore)
        }

        val ordered = ArrayList<String>(32)

        // Category 0: ALL single-syllable readings (never truncated!)
        val sortedSingleGroups = singleGroups.values.sortedWith(
            compareByDescending<HashMap<String, ReadingInfo>> { grp -> grp.values.maxOf { it.bestFreq } }
                .thenByDescending { grp -> grp.values.maxOf { it.bestScore } }
        )
        for (group in sortedSingleGroups) {
            val inToneOrder = group.values.sortedWith(::compareReadingTones)
            for (info in inToneOrder) {
                ordered.add(info.zhuyin)
            }
        }

        // Category 1: Multi-syllable combinations
        val sortedMultiGroups = multiGroups.values.sortedWith(
            compareByDescending<HashMap<String, ReadingInfo>> { grp -> grp.values.maxOf { it.bestScore } }
                .thenByDescending { grp -> grp.values.maxOf { it.bestFreq } }
        )
        var multiAdded = 0
        for (group in sortedMultiGroups) {
            val inToneOrder = group.values.sortedWith(::compareReadingTones)
            for (info in inToneOrder) {
                ordered.add(info.zhuyin)
                multiAdded++
                if (multiAdded >= MAX_MULTI_SYLLABLE_READINGS) break
            }
            if (multiAdded >= MAX_MULTI_SYLLABLE_READINGS) break
        }

        return ordered
    }

    private fun toneSortRank(tone: ZhuyinTone): Int = when (tone) {
        ZhuyinTone.FIRST -> 0
        ZhuyinTone.SECOND -> 1
        ZhuyinTone.THIRD -> 2
        ZhuyinTone.FOURTH -> 3
        ZhuyinTone.NEUTRAL -> 4
        ZhuyinTone.ANY -> 5
    }

    private fun buildQueryCacheKey(
        layout: ZhuyinLayoutPreset,
        tokens: List<InputToken>,
        toneFilter: ZhuyinTone,
        lockedReading: String?,
        maxResults: Int,
        previousCommittedWord: String?,
        autoSegment: Boolean,
        enableFuzzyCorrection: Boolean,
        useFullKeyboard: Boolean
    ): String {
        val sb = StringBuilder(52)
        sb.append(layout.ordinal).append('|')
        for (t in tokens) {
            when (t) {
                is InputToken.Digit -> sb.append('D').append(t.digit)
                is InputToken.ExactSymbol -> sb.append('E').append(t.symbol)
                is InputToken.ToneAnchor -> sb.append('T').append(t.tone.ordinal)
                InputToken.SyllableBreak -> sb.append('B')
            }
        }
        sb.append('|').append(toneFilter.ordinal)
            .append('|').append(lockedReading.orEmpty())
            .append('|').append(maxResults)
            .append('|').append(previousCommittedWord.orEmpty())
            .append('|').append(if (autoSegment) '1' else '0')
            .append('|').append(if (enableFuzzyCorrection) '1' else '0')
            .append('|').append(if (useFullKeyboard) '1' else '0')
        return sb.toString()
    }

    private fun checkHasFirstToneMatches(snapshot: CompiledIndex, parsed: ParsedInput): Boolean {
        val exact = snapshot.trie.findExact(parsed.digitString)
        for (entry in exact) {
            if (entry.lastTone == ZhuyinTone.FIRST &&
                parsed.matchesEntryAt(entry, 0, parsed.phoneticLength)
            ) {
                return true
            }
        }
        val n = parsed.phoneticLength
        for (len in 1..minOf(3, n)) {
            val start = n - len
            val suffix = parsed.digitString.substring(start, n)
            val entries = snapshot.trie.findExact(suffix)
            for (entry in entries) {
                if (entry.syllables.size == 1 && entry.lastTone == ZhuyinTone.FIRST) {
                    var ok = true
                    if (parsed.hasExactSymbolConstraint) {
                        for (k in 0 until len) {
                            if (!parsed.phoneticTokens[start + k].matchesSymbol(entry.phoneticOnly[k], snapshot.layout)) {
                                ok = false
                                break
                            }
                        }
                    }
                    if (ok) return true
                }
            }
        }
        return false
    }

    private fun computeUnigramScore(
        entry: DictEntry,
        previousCommittedWord: String?,
        bonus: Long
    ): Long {
        val unigramBoost = userFreqStore.getUnigramCount(entry.word, entry.zhuyin).toLong() * USER_UNIGRAM_WEIGHT
        val bigramBoost = if (!previousCommittedWord.isNullOrEmpty()) {
            userFreqStore.getBigramCount(previousCommittedWord, entry.word).toLong() * USER_BIGRAM_WEIGHT
        } else {
            0L
        }
        val phraseBonus = if (entry.syllables.size >= 2) 5_000L else 0L
        return entry.baseFreq.toLong() + unigramBoost + bigramBoost + phraseBonus + bonus
    }

    private fun matchesPhoneticPrefix(entry: DictEntry, parsed: ParsedInput): Boolean {
        if (entry.phoneticOnly.length < parsed.phoneticLength) return false
        for (i in 0 until parsed.phoneticLength) {
            if (!parsed.phoneticTokens[i].matchesSymbol(entry.phoneticOnly[i], parsed.layout)) return false
        }
        return true
    }

    private fun matchesInitials(entry: DictEntry, parsed: ParsedInput): Boolean {
        if (entry.syllables.size != parsed.phoneticLength) return false
        for (i in 0 until parsed.phoneticLength) {
            if (!parsed.phoneticTokens[i].matchesSymbol(entry.syllables[i].phonetic[0], parsed.layout)) return false
        }
        return true
    }

    companion object {
        private const val USER_UNIGRAM_WEIGHT = 250_000L
        private const val USER_BIGRAM_WEIGHT = 350_000L
        private const val QUERY_CACHE_CAPACITY = 256
        private const val MAX_ASSOCIATIONS_PER_PREFIX = 16
        private const val MAX_MULTI_SYLLABLE_READINGS = 32
        private const val MAX_FUZZY_INPUT_LEN = 10
        private const val MAX_FUZZY_TWO_KEY_PROBES = 64
        private const val FUZZY_ONE_KEY_PENALTY = 50_000L
        private const val FUZZY_TWO_KEY_PENALTY = 120_000L

        /**
         * Renders input tokens as human-readable Zhuyin symbols only — NEVER emits internal
         * keypad digit codes ('0'..'9', 'A') into composingText or commitText.
         */
        fun formatSafeZhuyinPreview(
            tokens: List<InputToken>,
            layout: ZhuyinLayoutPreset
        ): String {
            if (tokens.isEmpty()) return ""
            val sb = StringBuilder(tokens.size)
            for (token in tokens) {
                when (token) {
                    is InputToken.ExactSymbol -> sb.append(token.symbol)
                    is InputToken.ToneAnchor -> sb.append(token.tone.mark ?: 'ˉ')
                    InputToken.SyllableBreak -> sb.append(' ')
                    is InputToken.Digit -> {
                        val slot = layout.gridSlots.firstOrNull { it?.keyCode == token.digit }
                        val firstSym = slot?.symbols?.firstOrNull()
                        if (firstSym != null) {
                            sb.append(firstSym)
                        }
                    }
                }
            }
            return sb.toString()
        }

        private val CANDIDATE_COMPARATOR = Comparator<Candidate> { a, b ->
            val tierDiff = a.tier.priority.compareTo(b.tier.priority)
            if (tierDiff != 0) return@Comparator tierDiff
            if (a.tier == MatchTier.PARTIAL_PREFIX) {
                val consumedDiff = b.consumedTokenCount.compareTo(a.consumedTokenCount)
                if (consumedDiff != 0) return@Comparator consumedDiff
            }
            val scoreDiff = b.score.compareTo(a.score)
            if (scoreDiff != 0) return@Comparator scoreDiff
            val lenDiff = a.entry.word.length.compareTo(b.entry.word.length)
            if (lenDiff != 0) return@Comparator lenDiff
            a.entry.word.compareTo(b.entry.word)
        }

        fun consumeCandidateTokens(
            tokens: List<InputToken>,
            candidate: Candidate
        ): List<InputToken> {
            val consume = candidate.consumedTokenCount.coerceIn(0, tokens.size)
            return if (consume >= tokens.size) {
                emptyList()
            } else {
                tokens.subList(consume, tokens.size).toList()
            }
        }

        fun splitSyllables(
            zhuyin: String,
            expectedCount: Int,
            layout: ZhuyinLayoutPreset = ZhuyinLayoutPreset.DEFAULT
        ): List<ZhuyinSyllable>? {
            if (zhuyin.isEmpty() || expectedCount <= 0) return null
            for (ch in zhuyin) {
                if (!ZhuyinLayout.isValidBopomofoChar(ch)) return null
            }

            val result = ArrayList<ZhuyinSyllable>(expectedCount)

            fun backtrack(pos: Int, remaining: Int): Boolean {
                if (remaining == 0) return pos == zhuyin.length
                if (pos >= zhuyin.length) return false

                var maxPhoneticEnd = pos
                var lastRank = -1
                while (maxPhoneticEnd < zhuyin.length && maxPhoneticEnd - pos < 3) {
                    val ch = zhuyin[maxPhoneticEnd]
                    val rank = ZhuyinLayout.symbolClassRank(ch)
                    if (rank <= lastRank) break
                    lastRank = rank
                    maxPhoneticEnd++
                }
                if (maxPhoneticEnd == pos) return false

                for (phoneticEnd in maxPhoneticEnd downTo (pos + 1)) {
                    val hasToneAtEnd =
                        phoneticEnd < zhuyin.length && zhuyin[phoneticEnd] in ZhuyinLayout.TONE_MARKS
                    val nextPos = if (hasToneAtEnd) phoneticEnd + 1 else phoneticEnd

                    if (!hasToneAtEnd && nextPos < zhuyin.length && zhuyin[nextPos] in ZhuyinLayout.TONE_MARKS) {
                        continue
                    }

                    val phonetic = zhuyin.substring(pos, phoneticEnd)
                    if (!ValidSyllables.isValidSyllable(phonetic)) {
                        continue
                    }
                    val tone =
                        if (hasToneAtEnd) ZhuyinTone.fromMark(zhuyin[phoneticEnd]) else ZhuyinTone.FIRST
                    val full = zhuyin.substring(pos, nextPos)
                    val t9Key = layout.encodeZhuyin(phonetic)

                    result.add(ZhuyinSyllable(full, phonetic, t9Key, tone))
                    if (backtrack(nextPos, remaining - 1)) {
                        return true
                    }
                    result.removeAt(result.lastIndex)
                }
                return false
            }

            return if (backtrack(0, expectedCount)) result else null
        }
    }
}
