package com.zhuyin9grid.ime

/**
 * Shared Zhuyin phonology tables, flick directions, and default layout helpers.
 */
object ZhuyinLayout {
    val INITIALS: Set<Char> = "ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙ".toSet()
    val MEDIALS: Set<Char> = "ㄧㄨㄩ".toSet()
    val RIMES: Set<Char> = "ㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄦ".toSet()
    val TONE_MARKS: Set<Char> = setOf('ˊ', 'ˇ', 'ˋ', '˙')

    val ALL_37_SYMBOLS: Set<Char> = INITIALS + MEDIALS + RIMES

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

    data class ExactSymbol(
        val symbol: Char,
        val alternatives: List<WeightedSymbol> = emptyList()
    ) : InputToken() {
        init {
            require(ZhuyinLayout.isZhuyinSymbol(symbol)) { "Not a valid Zhuyin symbol: $symbol" }
        }

        val hasSoftNeighbor: Boolean
            get() = alternatives.size > 1

        fun toSoftKeystroke(): SoftKeystroke =
            if (alternatives.isNotEmpty() && alternatives[0].symbol == symbol) {
                SoftKeystroke(symbol, alternatives)
            } else {
                SoftKeystroke(symbol, listOf(WeightedSymbol(symbol, 0.0)))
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
    val logBaseProb: Double = UnifiedLogProb.calibrate(baseFreq, word.length)
) {
    companion object {
        const val CORPUS_TOTAL_MASS = 50_000_000.0
    }
}

enum class MatchTier(val priority: Int) {
    EXACT(0),
    VITERBI_SENTENCE(1),

    // Prefix completions (predicted longer words) rank above partial
    // segments: while the user is still typing a word, the predicted
    // completion is the TouchPal-style candidate they reach for first;
    // partial segments remain available further down the list.
    PREFIX(2),
    PARTIAL_PREFIX(3),
    INITIALS(4),

    // Order-tolerant matches (adjacent Zhuyin symbols typed in the wrong
    // order inside a syllable, e.g. ㄛㄨˇ for ㄨㄛˇ 我): always below every
    // correctly-ordered tier, plus a score penalty, so a transposed
    // reading can never steal the top spot from what was actually typed.
    ORDER_TOLERANT(5)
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

interface UserFrequencyStore {
    val hasUnigrams: Boolean get() = true
    val hasBigrams: Boolean get() = true
    val hasTrigrams: Boolean get() = false
    fun getUnigramCount(word: String, zhuyin: String): Int
    fun incrementUnigramCount(word: String, zhuyin: String): Int

    /**
     * Weighted learning: picking a non-top candidate is a stronger signal
     * than accepting the top one, so the engine passes weight > 1 there.
     */
    fun incrementUnigramCount(word: String, zhuyin: String, weight: Int): Int {
        var next = 0
        repeat(weight.coerceAtLeast(1)) { next = incrementUnigramCount(word, zhuyin) }
        return next
    }

    fun getBigramCount(prevWord: String, nextWord: String): Int
    fun incrementBigramCount(prevWord: String, nextWord: String): Int

    fun incrementBigramCount(prevWord: String, nextWord: String, weight: Int): Int {
        var next = 0
        repeat(weight.coerceAtLeast(1)) { next = incrementBigramCount(prevWord, nextWord) }
        return next
    }

    fun getBigramsAfter(prevWord: String, limit: Int = 8): List<Pair<String, Int>> = emptyList()

    fun getTrigramCount(prev2Word: String, prevWord: String, nextWord: String): Int = 0

    fun incrementTrigramCount(
        prev2Word: String,
        prevWord: String,
        nextWord: String,
        weight: Int = 1
    ): Int = 0

    fun getTrigramsAfter(
        prev2Word: String,
        prevWord: String,
        limit: Int = 8
    ): List<Pair<String, Int>> = emptyList()

    fun decrementUnigramCount(word: String, zhuyin: String, weight: Int = 1): Boolean = false
    fun decrementBigramCount(prevWord: String, nextWord: String, weight: Int = 1): Boolean = false
    fun decrementTrigramCount(
        prev2Word: String,
        prevWord: String,
        nextWord: String,
        weight: Int = 1
    ): Boolean = false

    /**
     * Personal scores in log-count units. Defaults reproduce the original
     * fixed ln(1+count) behaviour exactly; the persistent store overrides
     * them with share-adaptive weighting and a recency term.
     */
    fun personalUnigramScore(word: String, zhuyin: String): Double =
        gentleUnigramScore(getUnigramCount(word, zhuyin).toDouble())

    /**
     * Personal words eligible for mid-typing prefix completion:
     * (word, zhuyin, effectiveCount) with count >= [minCount], most
     * used first. Empty by default; persistent/in-memory stores override.
     */
    fun personalCompletions(minCount: Int = 2, limit: Int = 300): List<Triple<String, String, Int>> =
        emptyList()

    fun personalBigramScore(prevWord: String, nextWord: String): Double =
        kotlin.math.ln(1.0 + getBigramCount(prevWord, nextWord))

    fun personalTrigramScore(prev2Word: String, prevWord: String, nextWord: String): Double =
        kotlin.math.ln(1.0 + getTrigramCount(prev2Word, prevWord, nextWord))

    val hasDemotions: Boolean get() = false
    fun demotionPenalty(word: String): Double = 0.0
    fun isWordDemoted(word: String): Boolean = demotionPenalty(word) > 0.0
    fun demoteWord(word: String, penalty: Double = UnifiedLogProb.DEMOTION_PENALTY) {}
    fun clearDemotion(word: String): Boolean = false

    /**
     * Records a committed word selection with explicit-correction weighting:
     * - Passive #1 acceptance (`isExplicitCorrection = false`): gentle +1 increment.
     * - Explicit user correction (`isExplicitCorrection = true`, e.g., rank > 0,
     *   in-place Node Override, or reading switch): stronger +2 increment, clears
     *   any prior demotion, and records contextual bigram `(prevWord -> word)`.
     */
    fun recordSelection(
        word: String,
        reading: String,
        prevWord: String? = null,
        isExplicitCorrection: Boolean = false,
        prev2Word: String? = null
    ) {
        if (word.isEmpty()) return
        val weight = if (isExplicitCorrection) 2 else 1
        if (isExplicitCorrection) clearDemotion(word)
        incrementUnigramCount(word, reading, weight)
        if (!prevWord.isNullOrEmpty()) {
            incrementBigramCount(prevWord, word, weight)
            if (!prev2Word.isNullOrEmpty()) {
                incrementTrigramCount(prev2Word, prevWord, word, weight)
            }
        }
    }
    fun deleteUserWord(word: String): Boolean = false
    fun hasUserWord(word: String): Boolean = false
}

/**
 * Gentle user-learning curve: a single accidental tap (effective count
 * <= 1) earns only a mild bounded boost that cannot hijack ultra-common
 * core words （的/他/這樣）; repeated personal words (count >= 2) rise
 * smoothly on the log curve up to the existing caps.
 */
internal fun gentleUnigramScore(effectiveCount: Double): Double {
    if (effectiveCount <= 0.0) return 0.0
    val base = kotlin.math.ln(1.0 + effectiveCount)
    return if (effectiveCount <= 1.0) base * 0.15 else base
}

class InMemoryUserFrequencyStore : UserFrequencyStore {
    private val unigrams = HashMap<String, Int>()
    private val bigrams = HashMap<String, Int>()
    private val trigrams = HashMap<String, Int>()
    private val demotedWords = HashMap<String, Double>()

    override val hasUnigrams: Boolean get() = unigrams.isNotEmpty()
    override val hasBigrams: Boolean get() = bigrams.isNotEmpty()
    override val hasTrigrams: Boolean get() = trigrams.isNotEmpty()
    override val hasDemotions: Boolean get() = demotedWords.isNotEmpty()

    override fun demotionPenalty(word: String): Double = demotedWords[word] ?: 0.0

    override fun demoteWord(word: String, penalty: Double) {
        if (word.isBlank()) return
        demotedWords[word] = penalty.coerceIn(1.0, 20.0)
        unigrams.keys.removeIf { it.startsWith("$word|") }
    }

    override fun clearDemotion(word: String): Boolean = demotedWords.remove(word) != null

    override fun deleteUserWord(word: String): Boolean {
        val removed = unigrams.keys.removeIf { it.startsWith("$word|") }
        return removed
    }

    override fun hasUserWord(word: String): Boolean =
        unigrams.keys.any { it.startsWith("$word|") }

    override fun getUnigramCount(word: String, zhuyin: String): Int =
        if (unigrams.isEmpty()) 0 else (unigrams["$word|$zhuyin"] ?: 0)

    override fun incrementUnigramCount(word: String, zhuyin: String): Int {
        demotedWords.remove(word)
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

    override fun getTrigramCount(prev2Word: String, prevWord: String, nextWord: String): Int =
        if (trigrams.isEmpty()) 0
        else (trigrams["$prev2Word>$prevWord>$nextWord"] ?: 0)

    override fun incrementTrigramCount(
        prev2Word: String,
        prevWord: String,
        nextWord: String,
        weight: Int
    ): Int {
        if (prev2Word.isEmpty() || prevWord.isEmpty() || nextWord.isEmpty()) return 0
        val key = "$prev2Word>$prevWord>$nextWord"
        val next = (trigrams[key] ?: 0) + weight.coerceAtLeast(1)
        trigrams[key] = next
        return next
    }

    override fun decrementUnigramCount(word: String, zhuyin: String, weight: Int): Boolean {
        val key = "$word|$zhuyin"
        val cur = unigrams[key] ?: return false
        val next = cur - weight.coerceAtLeast(1)
        if (next <= 0) unigrams.remove(key) else unigrams[key] = next
        return true
    }

    override fun decrementBigramCount(prevWord: String, nextWord: String, weight: Int): Boolean {
        val key = "$prevWord>$nextWord"
        val cur = bigrams[key] ?: return false
        val next = cur - weight.coerceAtLeast(1)
        if (next <= 0) bigrams.remove(key) else bigrams[key] = next
        return true
    }

    override fun decrementTrigramCount(
        prev2Word: String,
        prevWord: String,
        nextWord: String,
        weight: Int
    ): Boolean {
        val key = "$prev2Word>$prevWord>$nextWord"
        val cur = trigrams[key] ?: return false
        val next = cur - weight.coerceAtLeast(1)
        if (next <= 0) trigrams.remove(key) else trigrams[key] = next
        return true
    }

    override fun personalCompletions(
        minCount: Int,
        limit: Int
    ): List<Triple<String, String, Int>> =
        unigrams.entries
            .filter { it.value >= minCount }
            .sortedByDescending { it.value }
            .take(limit)
            .map { (key, count) ->
                val sep = key.lastIndexOf('|')
                Triple(key.substring(0, sep), key.substring(sep + 1), count)
            }

    override fun getTrigramsAfter(
        prev2Word: String,
        prevWord: String,
        limit: Int
    ): List<Pair<String, Int>> {
        if (trigrams.isEmpty() || prev2Word.isEmpty() || prevWord.isEmpty()) return emptyList()
        val prefix = "$prev2Word>$prevWord>"
        return trigrams.entries
            .filter { it.key.startsWith(prefix) }
            .sortedByDescending { it.value }
            .take(limit)
            .map { it.key.substring(prefix.length) to it.value }
    }
}

/**
 * Lightweight SQLite-backed Zhuyin engine (< 5 MB RAM).
 * Holds zero full-table structures in memory; delegates all lookups to [DictLookup]
 * with a tiny bounded 128-entry LRU query cache.
 */
class ZhuyinEngine(
    private val userFreqStore: UserFrequencyStore = InMemoryUserFrequencyStore(),
    initialLayout: ZhuyinLayoutPreset = ZhuyinLayoutPreset.DEFAULT,
    private val dictLookup: DictLookup
) {
    @Volatile
    var currentLayout: ZhuyinLayoutPreset = initialLayout
        private set

    @Volatile
    private var dagDecoder: DagGridDecoder = DagGridDecoder(dictLookup, userFreqStore, ::buildEntryFromHit)

    private val overrideLock = Any()
    private val nodeOverrides = LinkedHashMap<Int, NodeOverride>()

    fun getNodeOverrides(): Map<Int, NodeOverride> = synchronized(overrideLock) {
        if (nodeOverrides.isEmpty()) emptyMap() else LinkedHashMap(nodeOverrides)
    }

    fun clearNodeOverrides() {
        val changed = synchronized(overrideLock) {
            val had = nodeOverrides.isNotEmpty()
            nodeOverrides.clear()
            had
        }
        if (changed) invalidateCache()
    }

    fun trimNodeOverridesAfter(phoneticLength: Int) {
        val changed = synchronized(overrideLock) {
            nodeOverrides.entries.removeIf { it.value.endPos > phoneticLength }
        }
        if (changed) invalidateCache()
    }

    /**
     * Locks a replacement [word] starting at syllable/character index [charIndex]
     * spanning [spanChars] syllables in the active composing sentence. Surrounding
     * segments automatically re-segment via DAG-DP on the next query.
     */
    fun overrideNode(
        charIndex: Int,
        spanChars: Int,
        word: String,
        tokens: List<InputToken>,
        useFullKeyboard: Boolean = false,
        activeSentence: Candidate? = null,
        chosenEntry: DictEntry? = null
    ): Boolean {
        if (charIndex < 0 || spanChars <= 0 || word.isEmpty() || tokens.isEmpty()) return false
        val sentence = activeSentence ?: query(
            tokens = tokens,
            useFullKeyboard = useFullKeyboard,
            enableFuzzyCorrection = false
        ).candidates.firstOrNull() ?: return false
        val syls = sentence.entry.syllables
        if (charIndex >= syls.size || charIndex + spanChars > syls.size) return false
        var startPos = 0
        for (k in 0 until charIndex) startPos += syls[k].phonetic.length
        var endPos = startPos
        for (k in charIndex until (charIndex + spanChars)) endPos += syls[k].phonetic.length
        val zhuyin = chosenEntry?.zhuyin ?: buildString {
            for (k in charIndex until (charIndex + spanChars)) append(syls[k].full)
        }
        val fallbackEntry = chosenEntry ?: buildEntryFromHit(DictHit(word, zhuyin, 50_000), currentLayout)
        synchronized(overrideLock) {
            nodeOverrides.entries.removeIf { it.value.startPos < endPos && it.value.endPos > startPos }
            nodeOverrides[startPos] = NodeOverride(
                startPos = startPos,
                endPos = endPos,
                word = word,
                zhuyin = zhuyin,
                charIndex = charIndex,
                spanChars = spanChars,
                entry = fallbackEntry
            )
        }
        invalidateCache()
        return true
    }

    /**
     * Returns valid replacement candidates starting at syllable/character index [charIndex]
     * in [activeSentence]: multi-character words covering `[charIndex, charIndex + k)` first,
     * followed by single-character homophones at `[charIndex, charIndex + 1)`, sorted by
     * unified log-probability + personal habit - demotion penalty.
     */
    fun queryCandidatesAtPosition(
        tokens: List<InputToken>,
        charIndex: Int,
        activeSentence: Candidate,
        useFullKeyboard: Boolean = false,
        maxResults: Int = 24
    ): List<Candidate> {
        val syls = activeSentence.entry.syllables
        if (charIndex !in syls.indices || tokens.isEmpty()) return emptyList()
        val layout = currentLayout
        val parsed = ParsedInput.parse(tokens, layout)
        val isExactMode = useFullKeyboard ||
            (parsed.phoneticString.length == parsed.phoneticLength && parsed.hasExactSymbolConstraint)

        val sylStarts = IntArray(syls.size + 1)
        for (k in syls.indices) sylStarts[k + 1] = sylStarts[k] + syls[k].phonetic.length
        val startPos = sylStarts[charIndex]
        if (startPos >= parsed.phoneticLength) return emptyList()

        val maxSpanChars = minOf(4, syls.size - charIndex)
        val spanKeys = LinkedHashMap<Int, String>(maxSpanChars)
        for (span in maxSpanChars downTo 1) {
            val endPos = sylStarts[charIndex + span]
            if (endPos > parsed.phoneticLength) continue
            val key = if (isExactMode) {
                parsed.phoneticString.substring(startPos, endPos)
            } else {
                parsed.digitString.substring(startPos, endPos)
            }
            spanKeys[span] = key
        }
        if (spanKeys.isEmpty()) return emptyList()

        val batch = if (isExactMode) {
            dictLookup.queryByBaseReadings(spanKeys.values, 40)
        } else {
            dictLookup.queryByGridCodes(spanKeys.values, 40)
        }
        val hasUnigrams = userFreqStore.hasUnigrams
        val hasDemotions = userFreqStore.hasDemotions
        val multiOut = ArrayList<Candidate>()
        val singleOut = ArrayList<Candidate>()
        val seenWords = HashSet<String>()

        for ((span, key) in spanKeys) {
            val endPos = sylStarts[charIndex + span]
            val hits = batch[key] ?: continue
            for (hit in hits) {
                if (hit.word.length != span) continue
                val entry = buildEntryFromHit(hit, layout) ?: continue
                if (!parsed.matchesEntryAt(entry, startPos, endPos)) continue
                if (!seenWords.add(entry.word)) continue
                val demotion = if (hasDemotions) userFreqStore.demotionPenalty(entry.word) else 0.0
                val personal = if (demotion <= 0.0 && hasUnigrams) {
                    (userFreqStore.personalUnigramScore(entry.word, entry.zhuyin) * 2.0).coerceAtMost(4.0)
                } else 0.0
                val unifiedScore = ((entry.logBaseProb + personal - demotion) * 1000.0).toLong()
                val cand = Candidate(entry, MatchTier.EXACT, unifiedScore, span, listOf(entry))
                if (span >= 2) multiOut.add(cand) else singleOut.add(cand)
            }
        }
        multiOut.sortWith(compareByDescending<Candidate> { it.consumedTokenCount }.thenByDescending { it.score })
        singleOut.sortByDescending { it.score }
        return (multiOut + singleOut).take(maxResults)
    }

    private val cacheLock = Any()
    private val queryCache = object : LinkedHashMap<String, QueryResult>(384, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, QueryResult>?): Boolean =
            size > QUERY_CACHE_CAPACITY
    }

    // buildEntryFromHit re-splits syllables (backtracking + validity checks)
    // for every hit of every stage; the same word+reading recurs across
    // exact/Viterbi spans/partial/initials and across keystrokes. Keyed by
    // the DictHit itself (data-class hash over cached string hashes, no
    // key-string allocation per hit), one LRU per layout.
    private val entryCaches: List<LinkedHashMap<DictHit, DictEntry?>> =
        ZhuyinLayoutPreset.entries.map {
            object : LinkedHashMap<DictHit, DictEntry?>(384, 0.75f, true) {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<DictHit, DictEntry?>?
                ): Boolean = size > 384
            }
        }

    // Corpus context map for the last committed word: queryBigramNext +
    // toMap rebuilt the same ~62-entry map on every keystroke of a burst.
    // Corpus data is static; benign race between query/prefetch threads
    // only recomputes. Cleared with the query cache (derived rebuild).
    @Volatile
    private var ctxBigramCacheWord: String? = null

    @Volatile
    private var ctxBigramCache: Map<String, Double> = emptyMap()

    // Next-word associations repeat for the same committed word pair
    // (commit -> idle -> commit same word); the full computation scans
    // the neural vocabulary. Personal learning invalidates via
    // invalidateCache, which recordCandidateSelection always calls.
    private val associationCache =
        object : LinkedHashMap<String, List<String>>(128, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, List<String>>?
            ): Boolean = size > 128
        }

    val loadedEntryCount: Int
        get() = dictLookup.totalCount()

    val isLoaded: Boolean
        get() = loadedEntryCount > 0

    fun setLayout(newLayout: ZhuyinLayoutPreset) {
        currentLayout = newLayout
        invalidateCache()
    }

    fun invalidateCache() {
        synchronized(cacheLock) {
            queryCache.clear()
            associationCache.clear()
        }
        ctxBigramCacheWord = null
        ctxBigramCache = emptyMap()
    }

    /**
     * Records a selection into personal unigram/bigram/trigram counts.
     * [selectedRank] is the candidate's position in the list the user saw:
     * overriding the model's top pick (rank >= 1) is a stronger preference
     * signal and learns at double weight. Callers must only invoke this
     * when learning is allowed (not password / no-personalized-learning).
     */
    fun recordCandidateSelection(
        candidate: Candidate,
        previousCommittedWord: String? = null,
        previousPreviousCommittedWord: String? = null,
        selectedRank: Int = 0,
        isExplicitCorrection: Boolean = selectedRank >= 1
    ) {
        val weight = if (isExplicitCorrection) 2 else 1
        var prev2 = previousPreviousCommittedWord
        var prev = previousCommittedWord
        for (segment in candidate.segments) {
            if (isExplicitCorrection) {
                userFreqStore.clearDemotion(segment.word)
            }
            userFreqStore.incrementUnigramCount(segment.word, segment.zhuyin, weight)
            if (!prev.isNullOrEmpty()) {
                userFreqStore.incrementBigramCount(prev, segment.word, weight)
                if (!prev2.isNullOrEmpty()) {
                    userFreqStore.incrementTrigramCount(prev2, prev, segment.word, weight)
                }
            }
            prev2 = prev
            prev = segment.word
        }
        if (isExplicitCorrection && candidate.segments.size >= 2) {
            val fullWord = candidate.entry.word
            val fullLen = fullWord.codePointCount(0, fullWord.length)
            if (fullLen in 2..6) {
                userFreqStore.recordSelection(
                    word = fullWord,
                    reading = candidate.entry.zhuyin,
                    prevWord = previousCommittedWord,
                    isExplicitCorrection = true,
                    prev2Word = previousPreviousCommittedWord
                )
            }
        }
        invalidateCache()
    }

    /**
     * Exact inverse of [recordCandidateSelection]: decrements every segment's
     * unigram, bigram, and trigram counts by [weight] and invalidates caches.
     */
    fun rollbackCandidateSelection(
        segments: List<DictEntry>,
        previousCommittedWord: String? = null,
        previousPreviousCommittedWord: String? = null,
        weight: Int = 1
    ) {
        if (segments.isEmpty() || weight <= 0) return
        var prev2 = previousPreviousCommittedWord
        var prev = previousCommittedWord
        for (segment in segments) {
            userFreqStore.decrementUnigramCount(segment.word, segment.zhuyin, weight)
            if (!prev.isNullOrEmpty()) {
                userFreqStore.decrementBigramCount(prev, segment.word, weight)
                if (!prev2.isNullOrEmpty()) {
                    userFreqStore.decrementTrigramCount(prev2, prev, segment.word, weight)
                }
            }
            prev2 = prev
            prev = segment.word
        }
        invalidateCache()
    }

    /**
     * Next-word associations shown right after a commit, before the user
     * types anything: personal trigram/bigram habits first, then corpus
     * bigram + neural-model predicted next words reranked with candidate
     * frequency (scripts/eval_predict.py: next-word top-14 on
     * eval/sentences_v2.txt 2.4% suffix-only -> 19.3% predicted), then
     * continuation suffixes of compounds starting with the committed
     * word's first/last char as filler. Runs off the main thread.
     */
    fun getNextWordAssociations(
        previousWord: String,
        maxResults: Int = 14,
        previousPreviousWord: String? = null,
        shouldContinue: () -> Boolean = { true }
    ): List<String> {
        if (previousWord.isEmpty() || !isLoaded) return emptyList()
        val cacheKey = "$previousPreviousWord\t$previousWord\t$maxResults"
        synchronized(cacheLock) { associationCache[cacheKey]?.let { return it } }
        val computed = computeNextWordAssociations(
            previousWord, maxResults, previousPreviousWord, shouldContinue
        )
        // Do not cache an aborted scan (empty from shouldContinue) or an
        // empty result while derived data may still be building.
        if (computed.isNotEmpty()) {
            synchronized(cacheLock) { associationCache[cacheKey] = computed }
        }
        return computed
    }

    private fun computeNextWordAssociations(
        previousWord: String,
        maxResults: Int,
        previousPreviousWord: String?,
        shouldContinue: () -> Boolean
    ): List<String> {
        val result = ArrayList<String>(maxResults)
        val seen = HashSet<String>(maxResults * 2)
        seen.add(previousWord)

        // High-confidence only (user: recommendations kept suggesting
        // words he did not want): personal habits need repetition,
        // corpus/neural predictions need real evidence, and there is
        // no suffix filler. At most NEXT_WORD_MAX_SUGGESTIONS words.
        val cap = minOf(maxResults, NEXT_WORD_MAX_SUGGESTIONS)
        fun offerCapped(word: String): Boolean {
            if (word.isNotEmpty() && seen.add(word)) result.add(word)
            return result.size >= cap
        }
        if (!previousPreviousWord.isNullOrEmpty() && userFreqStore.hasTrigrams) {
            for ((nextWord, count) in userFreqStore.getTrigramsAfter(
                previousPreviousWord, previousWord, cap
            )) {
                if (count >= NEXT_WORD_PERSONAL_MIN_COUNT && offerCapped(nextWord)) return result
            }
        }
        if (userFreqStore.hasBigrams) {
            for ((nextWord, count) in userFreqStore.getBigramsAfter(previousWord, cap * 2)) {
                if (count >= NEXT_WORD_PERSONAL_MIN_COUNT && offerCapped(nextWord)) {
                    return result
                }
            }
        }

        // Corpus bigram + neural predicted next words, reranked:
        // score = bigram PMI + 0.3 * neural + 0.4 * ln(freq + 1)
        // (freq weight tuned in scripts/eval_predict.py).
        val predicted = HashMap<String, Double>()
        for ((nextWord, pmi) in dictLookup.queryBigramNext(previousWord, 80)) {
            predicted[nextWord] = (predicted[nextWord] ?: 0.0) + pmi
        }
        for ((nextWord, neural) in dictLookup.neuralTopNext(previousWord, 60, shouldContinue)) {
            // Clamp the model term: associations are suggestions, and an
            // unbounded model score must not wash a rare word above the
            // common follow-ups the frequency term is there to protect.
            var score = (predicted[nextWord] ?: 0.0) +
                NEURAL_ASSOC_WEIGHT * neural.coerceIn(-NEURAL_SCORE_CLAMP, NEURAL_SCORE_CLAMP)
            if (nextWord !in predicted) {
                score += dictLookup.bigramScore(previousWord, nextWord)
                    .coerceIn(0.0, CORPUS_PMI_CLAMP)
            }
            predicted[nextWord] = score
        }
        if (predicted.isNotEmpty()) {
            // One batch frequency lookup instead of up to ~140 point
            // queries (one per predicted word) after every commit.
            val freqs = dictLookup.queryWordFreqs(predicted.keys)
            val ranked = predicted.entries
                .filter { (word, evidence) ->
                    evidence >= NEXT_WORD_EVIDENCE_MIN &&
                        (freqs[word] ?: 0) >= NEXT_WORD_FREQ_MIN
                }
                .map { (word, score) ->
                    word to score + ASSOC_FREQ_ALPHA *
                        kotlin.math.ln((freqs[word] ?: 0) + 1.0)
                }
                .sortedByDescending { it.second }
            for ((word, _) in ranked) {
                if (offerCapped(word)) return result
            }
        }

        // No continuation-suffix filler (觸 -> 寶/控): low-confidence
        // suggestions are exactly what annoyed the user. Empty is fine;
        // the toolbar stays visible.
        return result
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

    fun query(
        tokens: List<InputToken>,
        toneFilter: ZhuyinTone = ZhuyinTone.ANY,
        lockedReading: String? = null,
        maxResults: Int = 80,
        previousCommittedWord: String? = null,
        autoSegment: Boolean = true,
        enableFuzzyCorrection: Boolean = false,
        previousPreviousCommittedWord: String? = null,
        /** Trailing CJK before cursor (<=3 chars); "" in password/no-learning fields. */
        prevContext: String = "",
        useFullKeyboard: Boolean = false,
        shouldContinue: () -> Boolean = { true },
        /**
         * Two-phase candidates: when the basic stages (exact / Viterbi /
         * partial) already took a while, their result is delivered here
         * before the prediction stages run, so basic candidates are never
         * blocked behind prefix prediction. Only invoked on slow queries.
         */
        onPartialResult: ((QueryResult) -> Unit)? = null,
        /** Per-stage elapsed microseconds for latency diagnostics; null = no timing. */
        onStageTiming: ((String, Long) -> Unit)? = null,
        /**
         * Fuzzy-correction sub-queries only keep EXACT / VITERBI_SENTENCE
         * candidates, so running partial/prefix/initials/order stages for
         * every variant was pure waste (device fuzzy p95 15.75ms vs
         * p50 0.00ms: dozens of full recursive queries per correction).
         * Lightweight mode runs exact + Viterbi only and neither reads
         * nor writes the shared query cache, so variant results cannot
         * evict real keystroke queries.
         */
        lightweightExactViterbiOnly: Boolean = false,
        enable41KeyAbbreviation: Boolean = true
    ): QueryResult {
        if (tokens.isEmpty() || !isLoaded) {
            return QueryResult(emptyList(), emptyList(), hasFirstToneMatches = false)
        }

        val layout = currentLayout
        // Fuzzy correction never runs with a locked reading, so the flag
        // must not split the cache key there.
        val effectiveFuzzy = enableFuzzyCorrection && lockedReading == null
        val cacheKey = buildQueryCacheKey(
            layout = layout,
            tokens = tokens,
            toneFilter = toneFilter,
            lockedReading = lockedReading,
            maxResults = maxResults,
            previousCommittedWord = previousCommittedWord,
            autoSegment = autoSegment,
            enableFuzzyCorrection = effectiveFuzzy,
            useFullKeyboard = useFullKeyboard,
            previousPreviousCommittedWord = previousPreviousCommittedWord,
            prevContext = prevContext,
            enable41KeyAbbreviation = enable41KeyAbbreviation
        )
        if (!lightweightExactViterbiOnly) synchronized(cacheLock) {
            queryCache[cacheKey]?.let { return it }
            // Fuzzy on/off equivalence (9-grid): the correction stage only
            // runs when the base result is empty, so a non-empty fuzzy-off
            // result is bit-identical to the fuzzy-on result, and a
            // fuzzy-on result that needed no correction equals fuzzy-off.
            // This is what makes idle next-key prefetch (fuzzy off, burst
            // parameters) actually hit after a pause, when the real query
            // runs with fuzzy on -- previously the cache keys differed and
            // every prefetched result was recomputed.
            val exactModeApprox = useFullKeyboard ||
                (tokens.any { it is InputToken.ExactSymbol } &&
                    tokens.none { it is InputToken.Digit })
            if (!exactModeApprox && lockedReading == null) {
                val altKey = buildQueryCacheKey(
                    layout = layout,
                    tokens = tokens,
                    toneFilter = toneFilter,
                    lockedReading = lockedReading,
                    maxResults = maxResults,
                    previousCommittedWord = previousCommittedWord,
                    autoSegment = autoSegment,
                    enableFuzzyCorrection = !effectiveFuzzy,
                    useFullKeyboard = useFullKeyboard,
                    previousPreviousCommittedWord = previousPreviousCommittedWord,
                    prevContext = prevContext,
                    enable41KeyAbbreviation = enable41KeyAbbreviation
                )
                val alt = queryCache[altKey]
                if (alt != null && alt.candidates.isNotEmpty() && !alt.isFuzzyCorrected) {
                    return alt
                }
            }
        }

        // autoSegment only gates partial-prefix candidates below; ParsedInput
        // itself always records explicit hard breaks (tone anchors / manual
        // syllable breaks) and the decoder must never cross them.
        val parsed = ParsedInput.parse(
            rawTokens = tokens,
            layout = layout,
            trailingToneFilter = toneFilter
        )
        if (parsed.phoneticLength == 0) {
            return QueryResult(emptyList(), emptyList(), hasFirstToneMatches = false)
        }

        val isExactMode = useFullKeyboard ||
            (parsed.phoneticString.length == parsed.phoneticLength && parsed.hasExactSymbolConstraint)

        val queryStartedNs = System.nanoTime()
        var stageStartedNs = queryStartedNs
        fun markStage(name: String) {
            if (onStageTiming != null) {
                val now = System.nanoTime()
                onStageTiming(name, (now - stageStartedNs) / 1_000)
                stageStartedNs = now
            }
        }

        // Snapshot personal-data presence once per query: the store's has*
        // getters take its lock, and computeUnigramScore runs per hit.
        val hasUnigrams = userFreqStore.hasUnigrams
        val hasBigrams = userFreqStore.hasBigrams
        val hasTrigrams = userFreqStore.hasTrigrams

        // Corpus-bigram context for this keystroke, fetched once as a map
        // (one indexed query) instead of a SQL point query per candidate.
        // Left-context anchors (last 2-char word + last 1-char token),
        // falling back to the last committed word. Corpus context merges
        // every anchor's bigram map taking the max score per next word,
        // so 怎麼會 boosts 這樣 via both 麼會 and 會.
        val contextAnchors = LeftContext.anchors(prevContext, previousCommittedWord)
        val effectivePrevWord = contextAnchors.firstOrNull()
        val ctxBigram: Map<String, Double> = if (contextAnchors.isEmpty()) {
            emptyMap()
        } else {
            val merged = HashMap<String, Double>()
            for (anchor in contextAnchors) {
                val map = if (ctxBigramCacheWord == anchor) {
                    ctxBigramCache
                } else {
                    dictLookup.queryBigramNext(anchor, 256).toMap().also {
                        ctxBigramCacheWord = anchor
                        ctxBigramCache = it
                    }
                }
                for ((word, score) in map) {
                    val prev = merged[word]
                    if (prev == null || score > prev) merged[word] = score
                }
            }
            merged
        }
        val scoreCache = QueryScoreCache()

        // word -> reading -> best candidate. Nested maps avoid a
        // "word\treading" key-string allocation for every considered hit
        // (~250 per query, desktop ~0.07ms/query of pure GC pressure).
        val bestByWordAndReading =
            LinkedHashMap<String, LinkedHashMap<String, Candidate>>(128)
        var bestCandidateCount = 0

        fun consider(
            entry: DictEntry,
            tier: MatchTier,
            score: Long,
            consumedRawCount: Int,
            segments: List<DictEntry> = listOf(entry)
        ) {
            val byReading = bestByWordAndReading.getOrPut(entry.word) {
                LinkedHashMap(2)
            }
            val existing = byReading[entry.zhuyin]
            // A strong initials reading must not be swallowed by the
            // same word's prefix-completion identity （可能 on 9-grid
            // ㄎㄋ was PREFIX, so it missed the reserved initials
            // slots and ranked 10th behind 前面/去年）.
            val initialsUpgrade = existing != null &&
                tier == MatchTier.INITIALS &&
                existing.tier != MatchTier.EXACT &&
                existing.tier != MatchTier.VITERBI_SENTENCE &&
                score >= INITIALS_RESERVE_MIN_SCORE
            if (existing == null || initialsUpgrade ||
                tier.priority < existing.tier.priority ||
                (tier.priority == existing.tier.priority && consumedRawCount > existing.consumedTokenCount) ||
                (tier.priority == existing.tier.priority &&
                    consumedRawCount == existing.consumedTokenCount &&
                    score > existing.score)
            ) {
                if (existing == null) bestCandidateCount++
                byReading[entry.zhuyin] =
                    Candidate(entry, tier, score, consumedRawCount, segments)
            }
        }

        fun allCandidates(): List<Candidate> =
            bestByWordAndReading.values.flatMap { it.values }

        val fullRawCount = tokens.size

        var bestExactMultiFreq = 0
        var topExactMultiScore = Long.MIN_VALUE
        var hasViterbiFullSpan = false

        // 1. Direct indexed SQLite exact match (base_reading for 41-key, grid_code for 9-grid)
        // Protected by TrustedDictNeuralGate: evaluate pure statistical scores first and
        // forbid neural scores from flipping confident trusted-dict hits or learned/locked words.
        val exactHits = if (isExactMode) {
            dictLookup.queryByBaseReading(parsed.phoneticString, SQL_EXACT_QUERY_LIMIT)
        } else {
            dictLookup.queryByGridCode(parsed.digitString, SQL_EXACT_QUERY_LIMIT)
        }
        val matchedExact = ArrayList<Pair<DictEntry, Long>>(exactHits.size)
        if (!parsed.crossesManualBreak(0, parsed.phoneticLength)) {
            for (hit in exactHits) {
                val entry = buildEntryFromHit(hit, layout) ?: continue
                if (parsed.matchesEntryAt(entry, 0, parsed.phoneticLength)) {
                    val statScore = computeUnigramScore(
                        entry, previousCommittedWord, bonus = 10_000L,
                        previousPreviousCommittedWord, ctxBigram,
                        hasUnigrams, hasBigrams, hasTrigrams, scoreCache, contextAnchors,
                        prevContext = prevContext,
                        includeNeural = false
                    )
                    matchedExact.add(entry to statScore)
                }
            }
        }
        if (matchedExact.isNotEmpty()) {
            var top1Idx = 0
            var top1Stat = matchedExact[0].second
            var top2Stat: Long? = null
            for (idx in 1 until matchedExact.size) {
                val sc = matchedExact[idx].second
                if (sc > top1Stat) {
                    top2Stat = top1Stat
                    top1Stat = sc
                    top1Idx = idx
                } else if (top2Stat == null || sc > top2Stat) {
                    top2Stat = sc
                }
            }
            val top1Entry = matchedExact[top1Idx].first
            val top1UserLearned = hasUnigrams &&
                userFreqStore.personalUnigramScore(top1Entry.word, top1Entry.zhuyin) > 0.0
            val suppressNeural = TrustedDictNeuralGate.shouldSuppressExactUnigramNeural(
                top1StatScore = top1Stat,
                top2StatScore = top2Stat,
                top1BaseFreq = top1Entry.baseFreq,
                top1UserLearned = top1UserLearned,
                isReadingLocked = lockedReading != null
            )
            val top1FinalScore = if (suppressNeural) {
                top1Stat
            } else {
                computeUnigramScore(
                    top1Entry, previousCommittedWord, bonus = 10_000L,
                    previousPreviousCommittedWord, ctxBigram,
                    hasUnigrams, hasBigrams, hasTrigrams, scoreCache, contextAnchors,
                    prevContext = prevContext,
                    includeNeural = true
                )
            }
            for (idx in matchedExact.indices) {
                val (entry, statScore) = matchedExact[idx]
                val exactScore = if (suppressNeural) {
                    statScore
                } else if (idx == top1Idx) {
                    top1FinalScore
                } else {
                    val neuralCandidateScore = computeUnigramScore(
                        entry, previousCommittedWord, bonus = 10_000L,
                        previousPreviousCommittedWord, ctxBigram,
                        hasUnigrams, hasBigrams, hasTrigrams, scoreCache, contextAnchors,
                        prevContext = prevContext,
                        includeNeural = true
                    )
                    if (neuralCandidateScore > top1FinalScore &&
                        !TrustedDictNeuralGate.passesExactNeuralSwapMargin(
                            neuralCandidateScore, top1FinalScore
                        )
                    ) {
                        minOf(statScore, top1FinalScore - 1L)
                    } else {
                        neuralCandidateScore
                    }
                }
                if (entry.syllables.size >= 2) {
                    if (entry.baseFreq > bestExactMultiFreq) bestExactMultiFreq = entry.baseFreq
                    if (exactScore > topExactMultiScore) topExactMultiScore = exactScore
                }
                consider(
                    entry = entry,
                    tier = MatchTier.EXACT,
                    score = exactScore,
                    consumedRawCount = fullRawCount
                )
            }
        }

        // 1b. 41-key single-syllable out-of-order canonicalization (e.g. ㄛㄨˇ->ㄨㄛˇ 我, ㄠㄏˇ->ㄏㄠˇ 好, ㄊㄢㄧ->ㄊㄧㄢ 天)
        if (isExactMode && parsed.phoneticLength in 2..3 && !parsed.crossesHardBreak(0, parsed.phoneticLength)) {
            val canon = ValidSyllables.canonicalizeOutOfOrder(parsed.phoneticString)
            if (canon != null) {
                val canonHits = dictLookup.queryByBaseReading(canon, SQL_EXACT_QUERY_LIMIT)
                for (hit in canonHits) {
                    val entry = buildEntryFromHit(hit, layout) ?: continue
                    if (entry.phoneticOnly != canon || entry.syllables.size != 1) continue
                    val anchor = parsed.toneAnchors.getOrNull(parsed.phoneticLength)
                    if (anchor != null && anchor != ZhuyinTone.ANY && entry.syllables[0].tone != anchor) continue
                    val exactScore = computeUnigramScore(
                        entry, previousCommittedWord, bonus = 9_500L,
                        previousPreviousCommittedWord, ctxBigram,
                        hasUnigrams, hasBigrams, hasTrigrams, scoreCache, contextAnchors,
                        prevContext = prevContext
                    )
                    consider(
                        entry = entry,
                        tier = MatchTier.ORDER_TOLERANT,
                        score = exactScore,
                        consumedRawCount = fullRawCount
                    )
                }
            }
        }

        // Only a genuinely common exact phrase suppresses abbreviation
        // decoding. A rare homophone word （嗷嗷 478 for 謝謝's keys,
        // 惡搞 897 for 沒關係's) must not block 首音簡拼.
        val hasExactMultiFullSpan = bestExactMultiFreq >= STRONG_EXACT_MULTI_MIN_FREQ
        markStage("exact")
        // Stale keystroke query: bail before the expensive stages so rapid
        // typing does not queue obsolete decodes competing for CPU.
        if (!shouldContinue()) return QueryResult(emptyList(), emptyList(), false)

        // 2. Continuous DAG + Viterbi Beam Search via DictLookup
        // In 41-key mode with fuzzy correction ON and at least one border soft-key,
        // run spatial soft-key Viterbi so multi-syllable sentences rescue valid-syllable
        // typos via LM + spatial penalty, while safeguarding valid single-syllable taps.
        val activeOverrides = getNodeOverrides()
        val useSoftViterbi = isExactMode && enableFuzzyCorrection && parsed.hasSoftNeighbors
        if (parsed.phoneticLength >= 2) {
            val sentences = dagDecoder.decodeTopK(
                parsed = parsed,
                previousCommittedWord = previousCommittedWord,
                previousPreviousCommittedWord = previousPreviousCommittedWord,
                prevContext = prevContext,
                exactMode = isExactMode,
                softKeyMode = useSoftViterbi,
                overrides = activeOverrides,
                beamSize = if (useSoftViterbi) 10 else 8,
                shouldContinue = shouldContinue
            )
            if (useSoftViterbi) {
                val hasValidPrimarySingleSyl = parsed.phoneticLength <= 3 &&
                    bestByWordAndReading.isNotEmpty() &&
                    bestExactMultiFreq == 0
                val topMultiSoft = sentences.firstOrNull { it.combinedEntry.syllables.size >= 2 }
                for (decoded in sentences) {
                    val sylCount = decoded.combinedEntry.syllables.size
                    if (sylCount < 2) {
                        if (hasValidPrimarySingleSyl) continue
                        if (decoded.totalSpatialPenalty < 0.0) {
                            consider(
                                entry = decoded.combinedEntry,
                                tier = MatchTier.VITERBI_SENTENCE,
                                score = (decoded.score * 1000.0).toLong(),
                                consumedRawCount = fullRawCount,
                                segments = decoded.segments
                            )
                        }
                        continue
                    }
                    hasViterbiFullSpan = true
                    val promoteOverExact = (activeOverrides.isNotEmpty() && decoded === topMultiSoft) ||
                        (topExactMultiScore != Long.MIN_VALUE &&
                            decoded === topMultiSoft &&
                            decoded.totalSpatialPenalty < 0.0)
                    consider(
                        entry = decoded.combinedEntry,
                        tier = if (promoteOverExact) MatchTier.EXACT else MatchTier.VITERBI_SENTENCE,
                        score = if (promoteOverExact) {
                            maxOf(topExactMultiScore, 100_000L) + 1_000L
                        } else {
                            (decoded.score * 1000.0).toLong()
                        },
                        consumedRawCount = fullRawCount,
                        segments = decoded.segments
                    )
                }
            } else {
                val topOverridden = if (activeOverrides.isNotEmpty()) sentences.firstOrNull() else null
                val hasMultiSegCompetitor = sentences.any { it.segments.size >= 2 }
                for (decoded in sentences) {
                    val keepOutOfOrder = isExactMode &&
                        decoded.totalSpatialPenalty < 0.0 &&
                        (decoded.combinedEntry.syllables.size >= 2 || hasMultiSegCompetitor)
                    if (activeOverrides.isEmpty() && decoded.segments.size < 2 && !keepOutOfOrder) continue
                    hasViterbiFullSpan = true
                    val promoteOverride = decoded === topOverridden
                    consider(
                        entry = decoded.combinedEntry,
                        tier = if (promoteOverride) MatchTier.EXACT else MatchTier.VITERBI_SENTENCE,
                        score = if (promoteOverride) {
                            maxOf(topExactMultiScore, 100_000L) + 1_000L
                        } else {
                            (decoded.score * 1000.0).toLong()
                        },
                        consumedRawCount = fullRawCount,
                        segments = decoded.segments
                    )
                }
            }
        }

        markStage("viterbi")
        if (!shouldContinue()) return QueryResult(emptyList(), emptyList(), false)

        // 3. Partial-prefix exact matches for incremental selection (逐步選字)
        val deterministicExactSpans = if (isExactMode) {
            ValidSyllables.segmentGreedyLongest(parsed.phoneticString) { s, e ->
                parsed.crossesHardBreak(s, e)
            }
        } else {
            null
        }
        val deterministicExactBoundarySet: BooleanArray? = if (deterministicExactSpans != null) {
            BooleanArray(parsed.phoneticLength + 1).apply {
                this[0] = true
                for (sp in deterministicExactSpans) this[sp.end] = true
            }
        } else {
            null
        }
        if (!lightweightExactViterbiOnly && parsed.phoneticLength >= 2) {
            val maxPrefix = minOf(parsed.phoneticLength - 1, 8)
            // One batch round-trip for all prefixes instead of up to 8
            // separate SQL queries per keystroke, both modes.
            val prefixEnds = (1..maxPrefix).filter { end ->
                deterministicExactBoundarySet == null || deterministicExactBoundarySet[end]
            }
            val prefixBatch: Map<String, List<DictHit>> = if (prefixEnds.isEmpty()) {
                emptyMap()
            } else if (isExactMode) {
                dictLookup.queryByBaseReadings(
                    prefixEnds.map { parsed.phoneticString.substring(0, it) }, 24
                )
            } else {
                dictLookup.queryByGridCodes(
                    prefixEnds.map { parsed.digitString.substring(0, it) }, 24
                )
            }
            for (prefixEnd in maxPrefix downTo 1) {
                if (deterministicExactBoundarySet != null && !deterministicExactBoundarySet[prefixEnd]) continue
                if (!autoSegment && !parsed.hardBreaks[prefixEnd]) continue
                if (parsed.crossesManualBreak(0, prefixEnd)) continue
                val subHits = if (isExactMode) {
                    prefixBatch[parsed.phoneticString.substring(0, prefixEnd)] ?: emptyList()
                } else {
                    prefixBatch[parsed.digitString.substring(0, prefixEnd)] ?: emptyList()
                }
                val consumedRaw = parsed.rawCountAfterPhonetic[prefixEnd]
                var added = 0
                for (hit in subHits) {
                    val entry = buildEntryFromHit(hit, layout) ?: continue
                    if (!parsed.matchesEntryAt(entry, 0, prefixEnd)) continue
                    consider(
                        entry = entry,
                        tier = MatchTier.PARTIAL_PREFIX,
                        score = computeUnigramScore(
                            entry, previousCommittedWord, bonus = 0L,
                            previousPreviousCommittedWord, ctxBigram,
                            hasUnigrams, hasBigrams, hasTrigrams, scoreCache, contextAnchors,
                            prevContext = prevContext
                        ),
                        consumedRawCount = consumedRaw
                    )
                    added++
                    // First-syllable single chars get a deeper pool (top
                    // 15-20) so common chars stay reachable in multi-
                    // syllable composing; prefix words cap at 10.
                    if (added >= if (entry.syllables.size == 1) 20 else 10) break
                }
            }
        }

        markStage("partial")
        // Two-phase delivery on slow queries only: basic candidates go out
        // now, prediction stages merge in afterwards. Fast queries skip
        // this entirely so the candidate bar renders once, not twice.
        if (!lightweightExactViterbiOnly && onPartialResult != null && lockedReading == null &&
            (System.nanoTime() - queryStartedNs) / 1_000_000 >= PARTIAL_RESULT_MIN_MS &&
            shouldContinue()
        ) {
            onPartialResult(buildQueryResult(allCandidates(), lockedReading, maxResults, fullRawCount))
        }
        if (!shouldContinue()) return QueryResult(emptyList(), emptyList(), false)

        // 3.5 Safe mid-typing prefix completions （打字中前綴長詞補全）:
        // ONLY when >= 2 syllables are being composed -- never on
        // 1-syllable input like ㄉㄜ/ㄊㄚ, where completions hijacked
        // everyday single characters （電腦 over 的, 台北 over 他).
        // At most 2 completions, word length (syllables+1)..5, personal
        // habits (count >= 2) first, then high-frequency everyday core
        // words (freq >= COMPLETION_FREQ_MIN). Final ordering keeps the
        // exact-length Viterbi candidate at #1 and completions at #2-#3
        // (see reorderWithSafeCompletions). Selecting a completion
        // consumes all typed tokens and commits the full word.
        // Sole exception: exact-symbol single-symbol input may still
        // complete a single character （打 ㄨ 補 ㄨㄛˇ 我, 打一半補全）.
        val (composingSyllables, partialSyllable) =
            composingSyllableCount(parsed, isExactMode, allCandidates(), fullRawCount)
        val singleCharHalfCompletion = isExactMode && parsed.phoneticLength == 1
        if (!lightweightExactViterbiOnly && lockedReading == null &&
            (composingSyllables >= 2 || singleCharHalfCompletion) &&
            !parsed.crossesManualBreak(0, parsed.phoneticLength)
        ) {
            val completionWords = HashSet<String>()
            var completionCount = 0
            fun offerCompletion(entry: DictEntry, score: Long) {
                if (completionCount >= MAX_SAFE_COMPLETIONS) return
                if (!completionWords.add(entry.word)) return
                consider(entry, MatchTier.PREFIX, score, fullRawCount)
                completionCount++
            }
            fun lengthOk(entry: DictEntry): Boolean =
                if (singleCharHalfCompletion) entry.syllables.size == 1
                else {
                    // Complete-syllable input: strictly longer words
                    // (n+1)..5. Partial last syllable （打一半）: the word
                    // being finished has n syllables, allow n..5.
                    val minLen = if (partialSyllable) composingSyllables
                        else composingSyllables + 1
                    entry.syllables.size in minLen..5
                }

            // Source 1: personal habits first (count >= 2).
            if (!singleCharHalfCompletion && hasUnigrams) {
                for ((word, zhuyin, count) in userFreqStore.personalCompletions(
                    minCount = 2, limit = 300
                )) {
                    if (completionCount >= MAX_SAFE_COMPLETIONS) break
                    val syllables = splitSyllables(
                        zhuyin, word.codePointCount(0, word.length), layout
                    ) ?: continue
                    val phonetic = syllables.joinToString("") { it.phonetic }
                    val entry = DictEntry(
                        word = word,
                        zhuyin = zhuyin,
                        phoneticOnly = phonetic,
                        t9Key = syllables.joinToString("") { it.t9Key },
                        initialsKey = syllables.joinToString("") { it.t9Key.take(1) },
                        syllables = syllables,
                        lastTone = syllables.last().tone,
                        baseFreq = dictLookup.queryWordFreq(word)
                    )
                    if (!lengthOk(entry) || !parsed.matchesEntryPrefix(entry)) continue
                    offerCompletion(entry, PERSONAL_COMPLETION_SCORE + count * 1_000L)
                }
            }

            // Source 2: high-frequency everyday core words via the
            // indexed prefix range scan (ORDER BY freq DESC LIMIT).
            if (completionCount < MAX_SAFE_COMPLETIONS) {
                val completionHits = if (isExactMode) {
                    dictLookup.queryByBaseReadingPrefix(parsed.phoneticString, PREFIX_QUERY_LIMIT)
                } else {
                    dictLookup.queryByGridCodePrefix(parsed.digitString, PREFIX_QUERY_LIMIT)
                }
                val scored = ArrayList<Pair<DictEntry, Long>>(completionHits.size)
                for (hit in completionHits) {
                    val entry = buildEntryFromHit(hit, layout) ?: continue
                    if (!lengthOk(entry) || !parsed.matchesEntryPrefix(entry)) continue
                    if (!singleCharHalfCompletion && entry.baseFreq < COMPLETION_FREQ_MIN) continue
                    var score = kotlin.math.ln(entry.baseFreq + 1.0)
                    if (contextAnchors.isNotEmpty()) {
                        var ctx = (ctxBigram[entry.word] ?: 0.0)
                            .coerceIn(0.0, CORPUS_PMI_CLAMP) +
                            NEURAL_ASSOC_WEIGHT * contextAnchors.maxOf { anchor ->
                                dictLookup.neuralScore(anchor, entry.word)
                            }.coerceIn(-NEURAL_SCORE_CLAMP, NEURAL_SCORE_CLAMP)
                        if (hasBigrams) {
                            ctx += contextAnchors.maxOf { anchor ->
                                userFreqStore.personalBigramScore(anchor, entry.word)
                            }.coerceAtMost(PERSONAL_CTX_SCORE_CAP)
                        }
                        score += ctx.coerceAtMost(COMPLETION_CTX_CAP)
                    }
                    if (hasUnigrams) {
                        score += userFreqStore.personalUnigramScore(entry.word, entry.zhuyin)
                            .coerceAtMost(PERSONAL_CTX_SCORE_CAP)
                    }
                    score -= COMPLETION_REMAINING_KEY_PENALTY *
                        (entry.phoneticOnly.length - parsed.phoneticLength)
                    scored.add(entry to (score * 1000.0).toLong())
                }
                scored.sortByDescending { it.second }
                for ((entry, score) in scored) {
                    if (completionCount >= MAX_SAFE_COMPLETIONS) break
                    offerCompletion(entry, score)
                }
            }
        }


        markStage("prefix")
        if (!shouldContinue()) return QueryResult(emptyList(), emptyList(), false)

        // 4. Initials-only （首音簡拼）: one key per syllable, e.g.
        // ㄅㄓㄉ -> 不知道, ㄋㄏ -> 你好. A tone anchor after an initial
        // filters that syllable's tone （ㄅㄓㄉˋ still finds 不知道）.
        // Skipped only when a full exact multi-syllable word already
        // matches the whole input: complete input always wins and pays
        // no abbreviation cost. Otherwise this is one indexed lookup;
        // strong initials candidates get reserved slots in
        // buildQueryResult so prefix/partial fillers cannot bury them
        // below the 22-slot candidate pool (9-grid ㄅㄓㄉ was rank 57).
        // 9-grid: initials abbreviation is DISABLED entirely (user spec
        // 2026-12-29). Every 9-grid key mixes initials and rimes, so an
        // initials reading collides with almost every common single
        // syllable: ㄉㄜ keys are also 電腦/必買 initials, ㄊㄚ keys are
        // also 台北/淘寶 initials, and the phrase hijacked #1.
        // 41-key: only when the input cannot be segmented into legal
        // complete syllables （ㄊㄅ -> 台北， ㄅㄓㄉ -> 不知道）, never for
        // ㄊㄚ which is already a complete syllable.
        if (!lightweightExactViterbiOnly && lockedReading == null &&
            enable41KeyAbbreviation && isExactMode &&
            parsed.phoneticLength in 2..6 && !hasExactMultiFullSpan &&
            !isSingleValidFullSyllable(parsed) &&
            deterministicExactSpans == null
        ) {
            val initialsHits = dictLookup.queryByInitialsReading(parsed.phoneticString, 40)
            for (hit in initialsHits) {
                val entry = buildEntryFromHit(hit, layout) ?: continue
                if (!matchesInitialsEntry(entry, parsed, 0, parsed.phoneticLength)) continue
                consider(
                    entry = entry,
                    tier = MatchTier.INITIALS,
                    score = computeUnigramScore(
                        entry, previousCommittedWord, bonus = 0L,
                        previousPreviousCommittedWord, ctxBigram,
                        hasUnigrams, hasBigrams, hasTrigrams, scoreCache, contextAnchors,
                        prevContext = prevContext
                    ),
                    consumedRawCount = fullRawCount
                )
            }
        }

        // 4.5 Compositional abbreviation decoding （混合簡拼）: segments
        // may mix full syllables and initials-only syllables, e.g.
        // ㄨㄅㄓㄉ / ㄨㄛˇㄅㄓㄉ -> 我不知道, ㄅㄓㄉㄚˋ -> 不知道啊.
        // Bounded DP over exact + initials span edges (two batched
        // indexed lookups), at least one abbreviated syllable required
        // so it never duplicates the exact/Viterbi path.
        if (!lightweightExactViterbiOnly && lockedReading == null &&
            enable41KeyAbbreviation &&
            shouldRunAbbreviationDecode(
                parsed, isExactMode, hasExactMultiFullSpan, hasViterbiFullSpan
            ) && shouldContinue()
        ) {
            addAbbreviationCandidates(
                parsed = parsed,
                layout = layout,
                isExactMode = isExactMode,
                previousCommittedWord = previousCommittedWord,
                previousPreviousCommittedWord = previousPreviousCommittedWord,
                ctxBigram = ctxBigram,
                hasUnigrams = hasUnigrams,
                hasBigrams = hasBigrams,
                hasTrigrams = hasTrigrams,
                fullRawCount = fullRawCount,
                shouldContinue = shouldContinue,
                consider = { entry, tier, score, consumed, segments ->
                    consider(entry, tier, score, consumed, segments)
                }
            )
        }

        // 5. Order-tolerant matches （順序容錯）: adjacent symbols typed in
        // the wrong order inside a syllable (ㄛㄨˇ -> ㄨㄛˇ 我）, Gboard-style.
        // One batched exact lookup for all transposed variants, lowest
        // tier plus a score penalty, so correctly-ordered candidates
        // always win and rapid typing pays at most one extra indexed query.
        if (!lightweightExactViterbiOnly && lockedReading == null &&
            parsed.phoneticLength in 2..MAX_ORDER_TOLERANT_LEN &&
            shouldContinue()
        ) {
            addOrderTolerantCandidates(
                tokens = tokens,
                parsed = parsed,
                layout = layout,
                isExactMode = isExactMode,
                previousCommittedWord = previousCommittedWord,
                previousPreviousCommittedWord = previousPreviousCommittedWord,
                ctxBigram = ctxBigram,
                hasUnigrams = hasUnigrams,
                hasBigrams = hasBigrams,
                hasTrigrams = hasTrigrams,
                scoreCache = scoreCache,
                fullRawCount = fullRawCount,
                consider = { entry, tier, score, consumed ->
                    consider(entry, tier, score, consumed)
                }
            )
        }
        markStage("initials+order")

        var result = reorderWithSafeCompletions(
            buildQueryResult(
                allCandidates(), lockedReading, maxResults, fullRawCount,
                reserveInitials = lockedReading == null && !hasExactMultiFullSpan &&
                    isExactMode && enable41KeyAbbreviation
            ),
            fullRawCount
        )
        markStage("finalize")

        // Adjacent-key / structural correction （誤觸鄰鍵智慧糾錯）: run
        // when nothing matched the full input exactly -- including the
        // common mistyped-syllable case where partial candidates exist
        // but the intended word does not. Corrected candidates merge in
        // the lowest tier with their penalty, below everything the user
        // actually typed correctly, so they can never wash out a common
        // exact candidate. A wrong syllable therefore still yields
        // reasonable candidates instead of a blank/dead keyboard.
        if (!lightweightExactViterbiOnly && enableFuzzyCorrection && lockedReading == null &&
            (isExactMode || result.candidates.isEmpty()) &&
            result.candidates.none {
                it.tier == MatchTier.EXACT || it.tier == MatchTier.VITERBI_SENTENCE
            } &&
            // A strong abbreviation candidate already explains the
            // input; adjacent-key correction would only add tail
            // latency (the fuzzy p95 lesson) below it.
            result.candidates.none {
                it.tier == MatchTier.INITIALS && it.score >= INITIALS_RESERVE_MIN_SCORE
            }
        ) {
            val fuzzy = tryFuzzyAdjacentCorrection(
                layout = layout,
                tokens = tokens,
                toneFilter = toneFilter,
                maxResults = maxResults,
                previousCommittedWord = previousCommittedWord,
                autoSegment = autoSegment,
                useFullKeyboard = useFullKeyboard,
                previousPreviousCommittedWord = previousPreviousCommittedWord,
                shouldContinue = shouldContinue
            )
            if (fuzzy != null && fuzzy.candidates.isNotEmpty()) {
                val existingWords = result.candidates.mapTo(HashSet()) { it.entry.word }
                val corrected = fuzzy.candidates
                    .filter { it.entry.word !in existingWords }
                    .map { it.copy(tier = MatchTier.ORDER_TOLERANT) }
                if (corrected.isNotEmpty()) {
                    result = QueryResult(
                        readings = (result.readings + fuzzy.readings).distinct(),
                        candidates = (result.candidates + corrected).take(maxResults),
                        hasFirstToneMatches = result.hasFirstToneMatches ||
                            fuzzy.hasFirstToneMatches,
                        isFuzzyCorrected = true
                    )
                }
            }
        }

        markStage("fuzzy")
        // Never cache empty results: cold-start or background index build
        // (e.g. initials_reading warming up) must not permanently poison
        // queryCache with 「無符合候選」.
        if (!lightweightExactViterbiOnly && result.candidates.isNotEmpty()) synchronized(cacheLock) {
            queryCache[cacheKey] = result
        }
        return result
    }

    /**
     * Sorts, dedupes and truncates the accumulated candidates. Shared by
     * the final result and the two-phase partial delivery.
     */

    /**
     * Syllables currently being composed. Exact-symbol input segments
     * into valid syllables (a trailing valid prefix counts as one more);
     * 9-grid key sequences are ambiguous, so use the longest full-span
     * exact/Viterbi candidate, falling back to ceil(keys/2) -- ㄉㄜ/ㄊㄚ
     * (2 keys) are 1 syllable and never trigger completions.
     */
    private fun composingSyllableCount(
        parsed: ParsedInput,
        isExactMode: Boolean,
        candidates: Collection<Candidate>,
        fullRawCount: Int
    ): Pair<Int, Boolean> {
        if (isExactMode && parsed.phoneticString.length == parsed.phoneticLength) {
            val str = parsed.phoneticString
            val dp = IntArray(str.length + 1) { -1 }
            dp[0] = 0
            for (i in str.indices) {
                if (dp[i] < 0) continue
                for (len in 1..3) {
                    val end = i + len
                    if (end <= str.length && str.substring(i, end) in ValidSyllables.ALL) {
                        dp[end] = maxOf(dp[end], dp[i] + 1)
                    }
                }
            }
            if (dp[str.length] >= 0) return dp[str.length] to false
            for (end in str.length - 1 downTo 1) {
                if (dp[end] >= 0 && ValidSyllables.isValidPrefix(str.substring(end))) {
                    return (dp[end] + 1) to true
                }
            }
            return 1 to true
        }
        val fullSpanMax = candidates
            .filter {
                (it.tier == MatchTier.EXACT || it.tier == MatchTier.VITERBI_SENTENCE) &&
                    it.consumedTokenCount >= fullRawCount
            }
            .maxOfOrNull { it.entry.syllables.size } ?: 0
        return when {
            fullSpanMax >= 2 -> fullSpanMax to false
            // >= 3 keys with no full-span multi-syllable match: the user
            // is mid-word （你好少打一鍵）; completions may finish it at
            // #2-#3 only. 2-key input （ㄉㄜ/ㄊㄚ) never triggers.
            parsed.phoneticLength >= 3 -> 2 to true
            else -> 1 to false
        }
    }

    /**
     * Ranking iron rule for safe completions: #1 is always the
     * exact-length top candidate, at most 2 prefix completions sit at
     * #2-#3, everything else keeps its existing relative order.
     */
    private fun reorderWithSafeCompletions(result: QueryResult, fullRawCount: Int): QueryResult {
        val completions = result.candidates.filter { it.tier == MatchTier.PREFIX }
        if (completions.isEmpty()) return result
        val topExact = result.candidates.firstOrNull {
            (it.tier == MatchTier.EXACT || it.tier == MatchTier.VITERBI_SENTENCE) &&
                it.consumedTokenCount >= fullRawCount
        } ?: return result
        val chosen = completions.take(MAX_SAFE_COMPLETIONS)
        val rest = result.candidates.filter { it !== topExact && it !in chosen }
        return result.copy(candidates = listOf(topExact) + chosen + rest)
    }

    private fun buildQueryResult(
        candidates: Collection<Candidate>,
        lockedReading: String?,
        maxResults: Int,
        fullRawCount: Int = Int.MAX_VALUE,
        reserveInitials: Boolean = false
    ): QueryResult {
        val sortedAll = candidates.sortedWith(CANDIDATE_COMPARATOR)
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
        // Multi-syllable composing order (ㄩˋㄆㄢˋ must not show only
        // 欲判): full-length candidates first (top 3), then prefix words
        // covering leading syllables, then first-syllable single chars by
        // frequency (預/遇/玉/育/欲), then everything else in score
        // order. Without this, prefix completions (tier above partial)
        // fill the 22-slot candidate bar and single chars are unreachable.
        if (lockedReading == null && maxResults >= 8) {
            val allDedupedMulti = ArrayList<Candidate>(finalCandidates.size)
            val seenMulti = HashSet<String>(finalCandidates.size)
            for (cand in finalCandidates) {
                if (seenMulti.add(cand.entry.word)) allDedupedMulti.add(cand)
            }
            val fullSpan = allDedupedMulti.filter {
                (it.tier == MatchTier.EXACT || it.tier == MatchTier.VITERBI_SENTENCE) &&
                    it.consumedTokenCount >= fullRawCount
            }
            val prefixWords = allDedupedMulti.filter {
                it.tier == MatchTier.PARTIAL_PREFIX &&
                    it.entry.syllables.size >= 2 &&
                    it.consumedTokenCount < fullRawCount
            }
            val singleChars = allDedupedMulti.filter {
                it.tier == MatchTier.PARTIAL_PREFIX &&
                    it.entry.syllables.size == 1 &&
                    it.consumedTokenCount < fullRawCount
            }.sortedByDescending { it.entry.baseFreq }
            // Strong abbreviation candidates （簡拼） reserve slots right
            // after the full-span top 3: on 9-grid the same keys also
            // decode as full syllables, and without reservation the
            // initials phrase the user meant （ㄅㄓㄉ -> 不知道） was
            // buried below prefix/partial fillers outside the pool.
            val strongInitials = if (reserveInitials) {
                allDedupedMulti.filter {
                    it.tier == MatchTier.INITIALS &&
                        it.score >= INITIALS_RESERVE_MIN_SCORE &&
                        it.consumedTokenCount >= fullRawCount
                }
            } else {
                emptyList()
            }
            val isMultiSyllable = fullSpan.any { it.entry.syllables.size >= 2 } ||
                strongInitials.isNotEmpty() ||
                (singleChars.isNotEmpty() && allDedupedMulti.any {
                    it.entry.syllables.size >= 2 && it.consumedTokenCount >= fullRawCount
                })
            if (isMultiSyllable &&
                (prefixWords.isNotEmpty() || singleChars.isNotEmpty() ||
                    strongInitials.isNotEmpty())
            ) {
                val ordered = ArrayList<Candidate>(maxResults)
                val used = HashSet<String>()
                fun offer(cands: List<Candidate>, cap: Int) {
                    var n = 0
                    for (c in cands) {
                        if (n >= cap || ordered.size >= maxResults) break
                        if (used.add(c.entry.word)) { ordered.add(c); n++ }
                    }
                }
                // Full-length: top candidate plus genuinely common
                // homophones only; rare homophones （先宰/先載） must not
                // hog slots ahead of completions and single chars.
                val topFreq = fullSpan.firstOrNull()?.entry?.baseFreq ?: 0
                val strongFloor = maxOf(
                    COMMON_HOMOPHONE_MIN_FREQ, topFreq / DOMINANT_HOMOPHONE_RATIO
                )
                val fullCommon = fullSpan.filterIndexed { i, c ->
                    i == 0 || c.entry.baseFreq >= strongFloor
                }
                val completions = allDedupedMulti.filter {
                    it.tier == MatchTier.PREFIX
                }
                // A very common initials phrase （不知道 310k) beats a
                // weak full-span collision reading （但啊/版啊） for the
                // top slot; a strong exact phrase already suppressed
                // initials above, so complete input keeps its top-1.
                val topInitial = strongInitials.firstOrNull()
                // Never promote over any valid exact/DAG full-syllable candidate:
                // abbreviation candidates are only promoted to #1 when the input
                // has no full-syllable match (pure abbreviation like ㄋㄏ / ㄆˊㄧ / ㄅㄓㄉ).
                val promoteInitial = topInitial != null &&
                    topInitial.score >= INITIALS_PROMOTE_MIN_SCORE &&
                    fullSpan.isEmpty()
                if (promoteInitial) offer(strongInitials, 1)
                offer(fullCommon, 3)
                offer(strongInitials, RESERVED_INITIALS_SLOTS)
                offer(prefixWords, 4)
                offer(completions, 3)
                offer(singleChars, 15)
                offer(fullSpan, Int.MAX_VALUE)
                offer(allDedupedMulti, Int.MAX_VALUE)
                return QueryResult(
                    readings = readings,
                    candidates = ordered,
                    hasFirstToneMatches = sortedAll.any { it.entry.lastTone == ZhuyinTone.FIRST }
                )
            }
        }
        // Smart Gboard / TouchPal 9-grid slot interleaving:
        // When a dominant multi-syllable full-span word matches (e.g. 現在 340k),
        // don't let ultra-rare homophone noise (先宰 166, 先載 151, 發癬 1) hog
        // slots #2-#4 ahead of common completions (現在是) and high-frequency
        // incremental-selection prefixes (先/現/線/縣/限). Rare matches stay
        // accessible further right and via reading chips / expanded grid.
        if (lockedReading == null && maxResults >= 8) {
            val allDeduped = ArrayList<Candidate>(finalCandidates.size)
            val allSeen = HashSet<String>(finalCandidates.size)
            for (cand in finalCandidates) {
                if (allSeen.add(cand.entry.word)) {
                    allDeduped.add(cand)
                }
            }
            val topCand = allDeduped.firstOrNull()
            val topIsDominantMulti = topCand != null &&
                (topCand.tier == MatchTier.EXACT || topCand.tier == MatchTier.VITERBI_SENTENCE) &&
                topCand.entry.syllables.size >= 2 &&
                topCand.entry.baseFreq >= DOMINANT_MULTI_FREQ_THRESHOLD

            if (topIsDominantMulti && topCand != null) {
                val topFreq = topCand.entry.baseFreq
                val strongFloor = maxOf(COMMON_HOMOPHONE_MIN_FREQ, topFreq / DOMINANT_HOMOPHONE_RATIO)
                val primary = ArrayList<Candidate>(8)
                val demotedRare = ArrayList<Candidate>(8)
                val completions = ArrayList<Candidate>(RESERVED_COMPLETION_SLOTS)
                val partials = ArrayList<Candidate>(RESERVED_PARTIAL_SLOTS)
                val rest = ArrayList<Candidate>(allDeduped.size)
                val hasUnigrams = userFreqStore.hasUnigrams

                for (i in allDeduped.indices) {
                    val cand = allDeduped[i]
                    when {
                        i == 0 -> primary.add(cand)
                        cand.tier == MatchTier.EXACT || cand.tier == MatchTier.VITERBI_SENTENCE -> {
                            val isLearned = hasUnigrams &&
                                userFreqStore.personalUnigramScore(cand.entry.word, cand.entry.zhuyin) > 0.0
                            val isCommon = cand.entry.baseFreq >= strongFloor || isLearned
                            if (isCommon) primary.add(cand) else demotedRare.add(cand)
                        }
                        cand.tier == MatchTier.PREFIX && completions.size < RESERVED_COMPLETION_SLOTS ->
                            completions.add(cand)
                        cand.tier == MatchTier.PARTIAL_PREFIX &&
                            cand.entry.baseFreq >= PARTIAL_PROMOTE_MIN_FREQ &&
                            partials.size < RESERVED_PARTIAL_SLOTS ->
                            partials.add(cand)
                        else -> rest.add(cand)
                    }
                }
                // Show: #1 dominant word (+ genuinely common homophones) ->
                //       top completions (現在是...) ->
                //       top high-freq prefix chars (先/線/縣/現...) ->
                //       rare homophones (先在/先宰/先載) -> everything else.
                // Sort promoted partials by baseFreq DESC so high-freq chars lead.
                partials.sortByDescending { it.entry.baseFreq }
                val reordered = ArrayList<Candidate>(maxResults)
                for (bucket in listOf(primary, completions, partials, demotedRare, rest)) {
                    for (c in bucket) {
                        reordered.add(c)
                        if (reordered.size >= maxResults) break
                    }
                    if (reordered.size >= maxResults) break
                }
                dedupedWords.clear()
                dedupedWords.addAll(reordered)
            } else if (maxResults >= 12) {
                // Non-dominant fallback: reserve visible slots for prefix completions.
                val shownWords = dedupedWords.mapTo(HashSet()) { it.entry.word }
                val missingCompletions = finalCandidates
                    .filter { it.tier == MatchTier.PREFIX && it.entry.word !in shownWords }
                    .distinctBy { it.entry.word }
                    .take(RESERVED_COMPLETION_SLOTS)
                if (missingCompletions.isNotEmpty()) {
                    val insertAt = dedupedWords.indexOfFirst {
                        it.tier.priority > MatchTier.VITERBI_SENTENCE.priority
                    }.let { if (it < 0) dedupedWords.size else it }
                        .coerceAtMost(10)
                    dedupedWords.addAll(insertAt, missingCompletions)
                    while (dedupedWords.size > maxResults) {
                        dedupedWords.removeAt(dedupedWords.lastIndex)
                    }
                }
            }
        }
        return QueryResult(
            readings = readings,
            candidates = dedupedWords,
            hasFirstToneMatches = sortedAll.any { it.entry.lastTone == ZhuyinTone.FIRST }
        )
    }

    /**
     * True when [entry]'s syllables align one-to-one with input tokens
     * [start, end), each token matching the first symbol of its syllable
     * （首音簡拼）, and any tone anchor after a token matches that
     * syllable's tone.
     */
    private fun matchesInitialsEntry(
        entry: DictEntry,
        parsed: ParsedInput,
        start: Int,
        end: Int
    ): Boolean {
        if (entry.syllables.size != end - start) return false
        for (i in start until end) {
            val syllable = entry.syllables[i - start]
            if (syllable.phonetic.isEmpty()) return false
            if (!parsed.phoneticTokens[i].matchesSymbol(syllable.phonetic[0], parsed.layout)) {
                return false
            }
            val anchor = parsed.toneAnchors.getOrNull(i + 1)
            if (anchor != null && anchor != ZhuyinTone.ANY && syllable.tone != anchor) {
                return false
            }
        }
        return true
    }

    /** True when exact-symbol input segments fully into legal syllables without crossing hard breaks. */
    private fun isLegalCompleteSyllableSequence(parsed: ParsedInput): Boolean {
        val str = parsed.phoneticString
        if (str.isEmpty() || str.length != parsed.phoneticLength) return false
        val reachable = BooleanArray(str.length + 1)
        reachable[0] = true
        for (i in str.indices) {
            if (!reachable[i]) continue
            for (len in 1..3) {
                val end = i + len
                if (end <= str.length &&
                    !parsed.crossesHardBreak(i, end) &&
                    str.substring(i, end) in ValidSyllables.ALL
                ) {
                    reachable[end] = true
                }
            }
        }
        return reachable[str.length]
    }

    /** True when exact-symbol input is a single valid complete syllable (e.g. ㄊㄚ, ㄉㄜ). */
    private fun isSingleValidFullSyllable(parsed: ParsedInput): Boolean {
        val str = parsed.phoneticString
        return parsed.phoneticLength in 1..3 &&
            str.length == parsed.phoneticLength &&
            !parsed.crossesHardBreak(0, parsed.phoneticLength) &&
            str in ValidSyllables.ALL
    }

    private fun shouldRunAbbreviationDecode(
        parsed: ParsedInput,
        isExactMode: Boolean,
        hasExactMultiFullSpan: Boolean,
        hasViterbiFullSpan: Boolean
    ): Boolean {
        val n = parsed.phoneticLength
        if (n !in 2..MAX_ABBREVIATION_INPUT_LEN || hasExactMultiFullSpan) return false
        // 9-grid: no abbreviation decoding at all (see initials stage).
        if (!isExactMode) return false
        if (isLegalCompleteSyllableSequence(parsed)) return false
        if (!hasViterbiFullSpan) return true
        // Exact symbols: abbreviation input is mostly syllable-initial
        // symbols （ㄅㄓㄉ, ㄨㄛˇㄅㄓㄉ); a long full sentence that already
        // decoded is mostly rimes/medials and skips the extra DP.
        val initialLike = parsed.phoneticTokens.count { tok ->
            tok is InputToken.ExactSymbol &&
                (tok.symbol in ZhuyinLayout.INITIALS || tok.symbol in ZhuyinLayout.MEDIALS)
        }
        return initialLike * 2 >= n
    }

    /**
     * Compositional abbreviation DP （混合簡拼）: dictionary segments
     * that are either exact full readings or initials-only readings,
     * combined across the whole input, with at least one abbreviated
     * syllable. Two batched indexed lookups (exact spans + initials
     * spans), beam-bounded, context/personal terms capped like the
     * Viterbi guardrails so statistics cannot wash out common words.
     */
    private fun addAbbreviationCandidates(
        parsed: ParsedInput,
        layout: ZhuyinLayoutPreset,
        isExactMode: Boolean,
        previousCommittedWord: String?,
        previousPreviousCommittedWord: String?,
        ctxBigram: Map<String, Double>,
        hasUnigrams: Boolean,
        hasBigrams: Boolean,
        hasTrigrams: Boolean,
        fullRawCount: Int,
        shouldContinue: () -> Boolean,
        consider: (DictEntry, MatchTier, Long, Int, List<DictEntry>) -> Unit
    ) {
        val n = parsed.phoneticLength
        fun spanCode(start: Int, end: Int): String =
            if (isExactMode) parsed.phoneticString.substring(start, end)
            else parsed.digitString.substring(start, end)

        val exactCodes = LinkedHashSet<String>()
        val initialsCodes = LinkedHashSet<String>()
        for (start in 0 until n) {
            for (end in (start + 1)..minOf(n, start + MAX_ABBREVIATION_EXACT_SPAN)) {
                exactCodes.add(spanCode(start, end))
            }
            for (end in (start + 1)..minOf(n, start + MAX_ABBREVIATION_INITIALS_SPAN)) {
                initialsCodes.add(spanCode(start, end))
            }
        }
        val exactHitsByCode = if (isExactMode) {
            dictLookup.queryByBaseReadings(exactCodes, ABBREVIATION_EXACT_EDGE_LIMIT)
        } else {
            dictLookup.queryByGridCodes(exactCodes, ABBREVIATION_EXACT_EDGE_LIMIT)
        }
        val initialsHitsByCode = if (isExactMode) {
            dictLookup.queryByInitialsReadings(initialsCodes, ABBREVIATION_INITIALS_EDGE_LIMIT)
        } else {
            dictLookup.queryByInitialsCodes(initialsCodes, ABBREVIATION_INITIALS_EDGE_LIMIT)
        }

        data class Edge(val entry: DictEntry, val end: Int, val abbreviatedSyllables: Int)
        val edgesByStart = Array(n) { ArrayList<Edge>() }
        for (start in 0 until n) {
            val edges = edgesByStart[start]
            for (end in (start + 1)..minOf(n, start + MAX_ABBREVIATION_EXACT_SPAN)) {
                if (parsed.crossesManualBreak(start, end)) continue
                for (hit in exactHitsByCode[spanCode(start, end)] ?: emptyList()) {
                    val entry = buildEntryFromHit(hit, layout) ?: continue
                    if (entry.phoneticOnly.length != end - start) continue
                    if (!parsed.matchesEntryAt(entry, start, end)) continue
                    edges.add(Edge(entry, end, 0))
                }
            }
            for (end in (start + 1)..minOf(n, start + MAX_ABBREVIATION_INITIALS_SPAN)) {
                for (hit in initialsHitsByCode[spanCode(start, end)] ?: emptyList()) {
                    val entry = buildEntryFromHit(hit, layout) ?: continue
                    // Not abbreviated at all (every syllable is one
                    // symbol): the exact edge already covers it.
                    if (entry.phoneticOnly.length <= end - start) continue
                    if (!matchesInitialsEntry(entry, parsed, start, end)) continue
                    edges.add(Edge(entry, end, entry.syllables.size))
                }
            }
            // Bound transitions per position; frequency order is the
            // guardrail against rare-word washout.
            edges.sortByDescending { it.entry.baseFreq }
            while (edges.size > ABBREVIATION_EDGES_PER_POSITION) {
                edges.removeAt(edges.lastIndex)
            }
        }

        class State(
            val entry: DictEntry?,
            val parent: State?,
            val depth: Int,
            val logProbSum: Double,
            val syllableCount: Int,
            val bonus: Double,
            val hasAbbreviation: Boolean
        ) {
            fun segments(): List<DictEntry> {
                val out = ArrayList<DictEntry>(depth)
                var cur: State? = this
                while (cur != null) {
                    cur.entry?.let { out.add(it) }
                    cur = cur.parent
                }
                out.reverse()
                return out
            }
            // Total log-probability for beam pruning at one position;
            // per-syllable average for final ranking across paths with
            // different segment counts. Geometric-mean frequency alone
            // let junk compositions （不+之+的） ride the ultra-frequent
            // 的 and outrank the real phrase 不知道.
            fun beamScore(): Double = logProbSum + bonus
            fun rankScore(): Double =
                if (syllableCount == 0) 0.0 else (logProbSum + bonus) / syllableCount
        }

        val dp = Array(n + 1) { ArrayList<State>() }
        dp[0].add(State(null, null, 0, 0.0, 0, 0.0, false))
        val neuralCache = HashMap<String, HashMap<String, Double>>()
        for (start in 0 until n) {
            if (!shouldContinue()) return
            val states = dp[start]
            if (states.isEmpty()) continue
            for (edge in edgesByStart[start]) {
                val entry = edge.entry
                val demotion = if (userFreqStore.hasDemotions) {
                    userFreqStore.demotionPenalty(entry.word)
                } else {
                    0.0
                }
                val personalUni = if (demotion <= 0.0 && hasUnigrams) {
                    (userFreqStore.personalUnigramScore(entry.word, entry.zhuyin) *
                        ABBREVIATION_PERSONAL_UNI_WEIGHT)
                        .coerceAtMost(ABBREVIATION_PERSONAL_CAP)
                } else {
                    0.0
                }
                for (prev in states) {
                    val prevWord = prev.entry?.word ?: previousCommittedWord
                    val prev2Word = when {
                        prev.depth >= 2 -> prev.parent?.entry?.word
                        prev.depth == 1 -> previousCommittedWord
                        else -> previousPreviousCommittedWord
                    }
                    var transition = 0.0
                    if (!prevWord.isNullOrEmpty()) {
                        val corpus = if (prev.depth == 0) {
                            ctxBigram[entry.word] ?: 0.0
                        } else {
                            dictLookup.bigramScore(prevWord, entry.word)
                        }
                        val neural = neuralCache.getOrPut(prevWord) { HashMap() }
                            .getOrPut(entry.word) {
                                dictLookup.neuralScore(prevWord, entry.word)
                            }
                        transition += corpus.coerceIn(0.0, CORPUS_PMI_CLAMP) *
                            ABBREVIATION_CORPUS_WEIGHT +
                            neural.coerceIn(-NEURAL_SCORE_CLAMP, NEURAL_SCORE_CLAMP) *
                            ABBREVIATION_NEURAL_WEIGHT
                        if (demotion <= 0.0 && hasBigrams) {
                            transition += (userFreqStore.personalBigramScore(
                                prevWord, entry.word
                            ) * ABBREVIATION_PERSONAL_BI_WEIGHT)
                                .coerceAtMost(ABBREVIATION_PERSONAL_CAP)
                        }
                        if (demotion <= 0.0 && hasTrigrams && !prev2Word.isNullOrEmpty()) {
                            transition += (userFreqStore.personalTrigramScore(
                                prev2Word, prevWord, entry.word
                            ) * ABBREVIATION_PERSONAL_BI_WEIGHT)
                                .coerceAtMost(ABBREVIATION_PERSONAL_CAP)
                        }
                    }
                    transition = transition.coerceIn(
                        -ABBREVIATION_TRANSITION_CAP, ABBREVIATION_TRANSITION_CAP
                    )
                    val bonus = prev.bonus + transition + personalUni - demotion -
                        edge.abbreviatedSyllables * ABBREVIATION_SYLLABLE_PENALTY -
                        if (prev.depth > 0) ABBREVIATION_SEGMENT_PENALTY else 0.0
                    dp[edge.end].add(
                        State(
                            entry = entry,
                            parent = prev,
                            depth = prev.depth + 1,
                            logProbSum = prev.logProbSum + entry.logBaseProb,
                            syllableCount = prev.syllableCount + entry.syllables.size,
                            bonus = bonus,
                            // At least one multi-syllable abbreviated
                            // segment: single-char abbreviation chains
                            // （巴八/芭芭 for ㄅㄚ) are junk, not 簡拼.
                            hasAbbreviation = prev.hasAbbreviation ||
                                edge.abbreviatedSyllables >= 2
                        )
                    )
                }
            }
            for (pos in (start + 1)..n) {
                val list = dp[pos]
                if (list.size > ABBREVIATION_BEAM_SIZE) {
                    list.sortByDescending { it.beamScore() }
                    while (list.size > ABBREVIATION_BEAM_SIZE) {
                        list.removeAt(list.lastIndex)
                    }
                }
            }
        }

        val finals = dp[n]
            .filter { it.depth > 0 && it.hasAbbreviation }
            .sortedByDescending { it.rankScore() }
        val seen = HashSet<String>()
        var added = 0
        for (state in finals) {
            if (added >= ABBREVIATION_MAX_CANDIDATES) break
            val segments = state.segments()
            val combined = DictEntry(
                word = segments.joinToString("") { it.word },
                zhuyin = segments.joinToString("") { it.zhuyin },
                phoneticOnly = segments.joinToString("") { it.phoneticOnly },
                t9Key = segments.joinToString("") { it.t9Key },
                initialsKey = segments.joinToString("") { it.initialsKey },
                syllables = segments.flatMap { it.syllables },
                lastTone = segments.last().lastTone,
                baseFreq = segments.minOf { it.baseFreq }
            )
            if (!seen.add(combined.word + "\t" + combined.zhuyin)) continue
            // Per-syllable average log-probability scaled back to a
            // frequency-like score, comparable to pure-initials scores
            // for the reserved-slot threshold.
            val score = (kotlin.math.exp(state.rankScore()) *
                ABBREVIATION_SCORE_SCALE).toLong().coerceAtLeast(1L)
            consider(combined, MatchTier.INITIALS, score, fullRawCount, segments)
            added++
        }
    }

    /**
     * Order-tolerant candidates （順序容錯）: one adjacent transposition of
     * phonetic tokens, e.g. ㄛㄨˇ typed for ㄨㄛˇ （我）, or the same two
     * 9-grid keys in reverse order. Only variants that recompose into a
     * dictionary reading covering the whole input are offered, in the
     * lowest tier with a score penalty, so correctly-ordered input always
     * ranks first. A tone anchor typed between the two symbols (ㄛˇㄨ) is
     * tolerated too: it stays anchored after the swapped pair.
     *
     * Cost bound: at most phoneticLength-1 variant codes in ONE batched
     * indexed lookup (9-grid) or a few capped exact lookups (41-key,
     * only class-inversion pairs), all served by the store LRU cache.
     */
    private fun addOrderTolerantCandidates(
        tokens: List<InputToken>,
        parsed: ParsedInput,
        layout: ZhuyinLayoutPreset,
        isExactMode: Boolean,
        previousCommittedWord: String?,
        previousPreviousCommittedWord: String?,
        ctxBigram: Map<String, Double>,
        hasUnigrams: Boolean,
        hasBigrams: Boolean,
        hasTrigrams: Boolean,
        scoreCache: QueryScoreCache,
        fullRawCount: Int,
        consider: (DictEntry, MatchTier, Long, Int) -> Unit
    ) {
        // Raw positions of phonetic tokens, in order.
        val phoneticRawPositions = ArrayList<Int>(parsed.phoneticLength)
        for (i in tokens.indices) {
            val t = tokens[i]
            if (t is InputToken.Digit || t is InputToken.ExactSymbol) {
                phoneticRawPositions.add(i)
            }
        }
        if (phoneticRawPositions.size != parsed.phoneticLength) return

        data class Variant(val tokens: List<InputToken>, val code: String)

        val variants = ArrayList<Variant>(parsed.phoneticLength)
        for (i in 0 until parsed.phoneticLength - 1) {
            // Never transpose across a manual syllable break (or any tone boundary
            // anchor in 9-grid mode): the user explicitly segmented there.
            val crossesBreak = if (isExactMode) {
                parsed.manualBreaks.getOrElse(i + 1) { false }
            } else {
                parsed.hardBreaks.getOrElse(i + 1) { false }
            }
            if (crossesBreak) continue
            val a = parsed.phoneticTokens[i]
            val b = parsed.phoneticTokens[i + 1]
            if (isExactMode) {
                val sa = (a as? InputToken.ExactSymbol)?.symbol ?: continue
                val sb = (b as? InputToken.ExactSymbol)?.symbol ?: continue
                // Only fix a genuine class inversion (rime/medial typed
                // before medial/initial) whose swap is class-ascending;
                // normal syllable boundaries are not "errors" to repair.
                if (ZhuyinLayout.symbolClassRank(sa) <= ZhuyinLayout.symbolClassRank(sb)) {
                    continue
                }
            } else {
                // 9-grid: same key twice transposes to itself, skip.
                if (a.keyCodeFor(layout) == b.keyCodeFor(layout)) continue
            }
            val variantTokens = tokens.toMutableList()
            val ra = phoneticRawPositions[i]
            val rb = phoneticRawPositions[i + 1]
            variantTokens[ra] = b
            variantTokens[rb] = a
            // Tone typed between the pair (ㄛˇㄨ): move the anchor after
            // the swapped pair so its tone value is still validated.
            if (rb == ra + 2 && tokens[ra + 1] is InputToken.ToneAnchor) {
                variantTokens[ra + 1] = a
                variantTokens[rb] = tokens[ra + 1]
            }
            val variantParsed = ParsedInput.parse(variantTokens, layout)
            val code = if (isExactMode) variantParsed.phoneticString
            else variantParsed.digitString
            if (code.isEmpty()) continue
            if (!isExactMode && code == parsed.digitString) continue
            if (isExactMode && code == parsed.phoneticString) continue
            variants.add(Variant(variantTokens, code))
        }
        if (variants.isEmpty()) return

        val hitsByCode: Map<String, List<DictHit>> = if (isExactMode) {
            dictLookup.queryByBaseReadings(
                variants.map { it.code }, ORDER_TOLERANT_QUERY_LIMIT
            )
        } else {
            dictLookup.queryByGridCodes(
                variants.map { it.code }, ORDER_TOLERANT_QUERY_LIMIT
            )
        }

        for (variant in variants) {
            val variantParsed = ParsedInput.parse(variant.tokens, layout)
            if (variantParsed.crossesManualBreak(0, variantParsed.phoneticLength)) continue
            for (hit in hitsByCode[variant.code] ?: emptyList()) {
                val entry = buildEntryFromHit(hit, layout) ?: continue
                if (!variantParsed.matchesEntryAt(entry, 0, variantParsed.phoneticLength)) {
                    continue
                }
                consider(
                    entry,
                    MatchTier.ORDER_TOLERANT,
                    computeUnigramScore(
                        entry, previousCommittedWord, bonus = 0L,
                        previousPreviousCommittedWord, ctxBigram,
                        hasUnigrams, hasBigrams, hasTrigrams, scoreCache
                    ) - ORDER_TOLERANT_PENALTY,
                    fullRawCount
                )
            }
        }
    }

    private fun tryFuzzyAdjacentCorrection(
        layout: ZhuyinLayoutPreset,
        tokens: List<InputToken>,
        toneFilter: ZhuyinTone,
        maxResults: Int,
        previousCommittedWord: String?,
        autoSegment: Boolean,
        useFullKeyboard: Boolean,
        previousPreviousCommittedWord: String? = null,
        shouldContinue: () -> Boolean = { true }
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
            FullZhuyinLayout.adjacentKeysFor9Grid(layout)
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
                val key = token.keyCodeFor(layout)
                gridNeighbors[key]
                    ?.map { InputToken.Digit(it) }
                    ?: emptyList()
            }
            else -> emptyList()
        }

        val aggregated = LinkedHashMap<String, Candidate>(64)
        // Budgets bound the correction tail (device fuzzy p95 15.75ms /
        // max 30.37ms while p50 was 0): adjacent-key substitutions run
        // first, structural variants only with budget left. The soft
        // time budget only stops early once a correction is already
        // found, so correction never disappears entirely; the hard
        // variant cap bounds the nothing-found worst case. The service
        // re-runs the full query after a pause (fuzzy fill-in), which
        // is where any budget-truncated remainder gets completed.
        val fuzzyStartedNs = System.nanoTime()
        var variantsRun = 0
        val seenVariants = HashSet<String>()
        val originalKey = tokens.joinToString("") { it.toString() }

        fun budgetExhausted(): Boolean {
            if (variantsRun >= MAX_FUZZY_VARIANTS) return true
            val elapsedMs = (System.nanoTime() - fuzzyStartedNs) / 1_000_000
            // Hard cap even when nothing found yet: the old
            // "no correction, no stop" rule let fuzzy max reach
            // 31.9ms on device. Adjacent-key variants run first, so
            // the most likely correction is already covered; the
            // pause fill-in re-query completes the rest.
            if (elapsedMs >= FUZZY_HARD_TIME_BUDGET_MS) return true
            if (aggregated.isEmpty()) return false
            return elapsedMs >= FUZZY_TIME_BUDGET_MS
        }

        fun collectVariant(variantTokens: List<InputToken>, penalty: Long) {
            // Fuzzy correction runs many sub-queries; a stale keystroke
            // must stop paying for them immediately (rapid typing).
            if (!shouldContinue() || budgetExhausted()) return
            val variantKey = variantTokens.joinToString("") { it.toString() }
            if (variantKey == originalKey || !seenVariants.add(variantKey)) return
            variantsRun++
            val subResult = query(
                tokens = variantTokens,
                toneFilter = toneFilter,
                lockedReading = null,
                maxResults = 16,
                previousCommittedWord = previousCommittedWord,
                autoSegment = autoSegment,
                enableFuzzyCorrection = false,
                useFullKeyboard = useFullKeyboard,
                previousPreviousCommittedWord = previousPreviousCommittedWord,
                shouldContinue = shouldContinue,
                lightweightExactViterbiOnly = true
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

        val mutable = tokens.toMutableList()
        for (pos in phoneticPositions) {
            val ns = neighborsOf(tokens[pos])
            val original = mutable[pos]
            for (alt in ns) {
                mutable[pos] = alt
                collectVariant(mutable, FUZZY_ONE_KEY_PENALTY)
            }
            mutable[pos] = original
        }

        // Deletion （多按一鍵） and transposition （順序顛倒） variants, higher
        // penalty than adjacent-key substitution; bounded variant count.
        if (phoneticPositions.size >= 3) {
            for (pos in phoneticPositions) {
                val variant = tokens.toMutableList().apply { removeAt(pos) }
                collectVariant(variant, FUZZY_STRUCTURAL_PENALTY)
            }
            for (i in 0 until phoneticPositions.size - 1) {
                val a = phoneticPositions[i]
                val b = phoneticPositions[i + 1]
                if (b != a + 1) continue
                val variant = tokens.toMutableList()
                val tmp = variant[a]
                variant[a] = variant[b]
                variant[b] = tmp
                collectVariant(variant, FUZZY_STRUCTURAL_PENALTY)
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

    private fun buildEntryFromHit(hit: DictHit, layout: ZhuyinLayoutPreset): DictEntry? {
        val cache = entryCaches[layout.ordinal]
        synchronized(cache) {
            if (cache.containsKey(hit)) return cache[hit]
        }
        val built = buildEntryFromHitUncached(hit, layout)
        synchronized(cache) { cache[hit] = built }
        return built
    }

    private fun buildEntryFromHitUncached(hit: DictHit, layout: ZhuyinLayoutPreset): DictEntry? {
        val codePointCount = hit.word.codePointCount(0, hit.word.length)
        val syllables = splitSyllables(hit.reading, codePointCount, layout) ?: return null
        val phonetic = buildString(hit.reading.length) {
            for (s in syllables) append(s.phonetic)
        }
        val t9Key = buildString(phonetic.length) {
            for (s in syllables) append(s.t9Key)
        }
        val initials = buildString(syllables.size) {
            for (s in syllables) {
                if (s.t9Key.isNotEmpty()) append(s.t9Key[0])
            }
        }
        return DictEntry(
            word = hit.word,
            zhuyin = hit.reading,
            phoneticOnly = phonetic,
            t9Key = t9Key,
            initialsKey = initials,
            syllables = syllables,
            lastTone = syllables.last().tone,
            baseFreq = ModernTaiwanLexicon.boostFreq(hit.word, hit.freq)
        )
    }

    private fun buildGroupedReadings(sortedAll: List<Candidate>): List<String> {
        data class ReadingInfo(
            val zhuyin: String,
            val syllables: List<ZhuyinSyllable>,
            var bestScore: Long,
            var bestFreq: Int
        )

        val singleGroups = HashMap<String, HashMap<String, ReadingInfo>>()
        val multiGroups = HashMap<String, HashMap<String, ReadingInfo>>()

        fun record(target: HashMap<String, HashMap<String, ReadingInfo>>, cand: Candidate) {
            val entry = cand.entry
            val bucket = target.getOrPut(entry.phoneticOnly) { HashMap(6) }
            val existing = bucket[entry.zhuyin]
            if (existing == null) {
                bucket[entry.zhuyin] = ReadingInfo(
                    zhuyin = entry.zhuyin,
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
        val sortedSingleGroups = singleGroups.values.sortedWith(
            compareByDescending<HashMap<String, ReadingInfo>> { grp -> grp.values.maxOf { it.bestFreq } }
                .thenByDescending { grp -> grp.values.maxOf { it.bestScore } }
        )
        for (group in sortedSingleGroups) {
            for (info in group.values.sortedWith(::compareReadingTones)) {
                ordered.add(info.zhuyin)
            }
        }

        val sortedMultiGroups = multiGroups.values.sortedWith(
            compareByDescending<HashMap<String, ReadingInfo>> { grp -> grp.values.maxOf { it.bestScore } }
                .thenByDescending { grp -> grp.values.maxOf { it.bestFreq } }
        )
        var multiAdded = 0
        for (group in sortedMultiGroups) {
            // For multi-syllable words/phrases, order readings by likelihood
            // (score/frequency DESC) so the #1 highlighted reading chip matches
            // the #1 candidate (e.g. ㄒㄧㄢˋㄗㄞˋ 現在 before ㄒㄧㄢㄗㄞˇ 先宰).
            val sortedMulti = group.values.sortedWith(
                compareByDescending<ReadingInfo> { it.bestScore }
                    .thenByDescending { it.bestFreq }
            )
            for (info in sortedMulti) {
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
        useFullKeyboard: Boolean,
        previousPreviousCommittedWord: String? = null,
        prevContext: String = "",
        enable41KeyAbbreviation: Boolean = true
    ): String {
        val sb = StringBuilder(48)
        sb.append(layout.ordinal).append('|')
        for (t in tokens) {
            when (t) {
                is InputToken.Digit -> sb.append('D').append(t.digit)
                is InputToken.ExactSymbol -> {
                    sb.append('E').append(t.symbol)
                    if (enableFuzzyCorrection && t.hasSoftNeighbor) {
                        val alt = t.alternatives[1]
                        sb.append('~').append(alt.symbol).append((alt.spatialPenalty * 10).toInt())
                    }
                }
                is InputToken.ToneAnchor -> sb.append('T').append(t.tone.ordinal)
                InputToken.SyllableBreak -> sb.append('B')
            }
        }
        sb.append('|').append(toneFilter.ordinal)
            .append('|').append(lockedReading.orEmpty())
            .append('|').append(maxResults)
            .append('|').append(previousCommittedWord.orEmpty())
            .append('|').append(previousPreviousCommittedWord.orEmpty())
            .append('|').append(prevContext)
            .append('|').append(if (autoSegment) '1' else '0')
            .append('|').append(if (enableFuzzyCorrection) '1' else '0')
            .append('|').append(if (useFullKeyboard) '1' else '0')
            .append('|').append(if (enable41KeyAbbreviation) '1' else '0')
        val ovs = getNodeOverrides()
        if (ovs.isNotEmpty()) {
            sb.append('|')
            for (ov in ovs.values) {
                sb.append(ov.startPos).append(':').append(ov.endPos).append('=').append(ov.word).append(',')
            }
        }
        return sb.toString()
    }

    /**
     * Per-query score memo: the same entry recurs across exact / partial /
     * prefix / initials / order-tolerant stages, and each scoring paid
     * synchronized personal-store lookups (key-string allocation + decay
     * pow + ln) plus a 48-dim neural dot product. Context (previous
     * words, ctxBigram) is fixed within one query, so memoizing by entry
     * identity / word is bit-identical. Desktop measure: ~250 scorings
     * per query cost ~0.19ms of neural+personal+key work before this.
     */
    private class QueryScoreCache {
        val unigramBase = java.util.IdentityHashMap<DictEntry, Long>()
        val unigramBaseNoNeural = java.util.IdentityHashMap<DictEntry, Long>()
        val neuralByWord = HashMap<String, Double>()
        val personalUniByEntry = java.util.IdentityHashMap<DictEntry, Double>()
        val personalBigramByWord = HashMap<String, Double>()
    }

    private fun computeUnigramScore(
        entry: DictEntry,
        previousCommittedWord: String?,
        bonus: Long,
        previousPreviousCommittedWord: String? = null,
        ctxBigram: Map<String, Double> = emptyMap(),
        hasUnigrams: Boolean = true,
        hasBigrams: Boolean = true,
        hasTrigrams: Boolean = true,
        scoreCache: QueryScoreCache? = null,
        contextAnchors: List<String> = emptyList(),
        prevContext: String = "",
        includeNeural: Boolean = true
    ): Long {
        val targetCache = if (includeNeural) scoreCache?.unigramBase else scoreCache?.unigramBaseNoNeural
        targetCache?.get(entry)?.let { return it + bonus }
        // Log-scaled: one selection boosts ~55k (visible but not dominating
        // a 700k-frequency word), ten selections ~190k, then saturates.
        // Counts themselves decay with a 30-day half-life in the store, and
        // the store's personal scores add share-adaptive + recency terms.
        // The has* guards skip synchronized store lookups (and their key
        // string allocations) entirely for users with no personal data yet;
        // this runs for every exact/partial hit on every keystroke.
        // Every boost below is capped: personal habit and corpus context
        // may rerank plausible candidates, but must never wash a rare
        // word above a common one typed with the correct reading.
        val unigramBoost = if (hasUnigrams) {
            (userFreqStore.personalUnigramScore(entry.word, entry.zhuyin) *
                USER_UNIGRAM_WEIGHT).toLong().coerceAtMost(USER_UNIGRAM_BOOST_CAP)
        } else {
            0L
        }
        val anchors = contextAnchors.ifEmpty {
            if (previousCommittedWord.isNullOrEmpty()) emptyList()
            else listOf(previousCommittedWord)
        }
        val bigramBoost = if (anchors.isNotEmpty() && hasBigrams) {
            anchors.maxOf { anchor ->
                (userFreqStore.personalBigramScore(anchor, entry.word) *
                    USER_BIGRAM_WEIGHT).toLong().coerceAtMost(USER_BIGRAM_BOOST_CAP)
            }
        } else {
            0L
        }
        val trigramBoost = if (!previousCommittedWord.isNullOrEmpty() &&
            !previousPreviousCommittedWord.isNullOrEmpty() &&
            hasTrigrams
        ) {
            (userFreqStore.personalTrigramScore(
                previousPreviousCommittedWord, previousCommittedWord, entry.word
            ) * USER_TRIGRAM_WEIGHT).toLong().coerceAtMost(USER_TRIGRAM_BOOST_CAP)
        } else {
            0L
        }
        // Corpus context: a homophone that actually follows the previous
        // committed word in real text outranks a merely frequent one.
        // Aligns 41-key Step 1 exact matches with DagGridDecoder by also
        // consulting CorpusTrigramIndex and TaiwanContextScorer under the
        // same bounded cap so common exact words are never washed out.
        val twPrev = anchors.firstOrNull() ?: previousCommittedWord
        val taiwanBonus = TaiwanContextScorer.transitionBonus(twPrev, entry.word)
        val corpusCtxBoost = if (anchors.isNotEmpty() || prevContext.isNotEmpty() || taiwanBonus > 0.0) {
            val neural = if (includeNeural && anchors.isNotEmpty()) {
                anchors.maxOf { anchor -> dictLookup.neuralScore(anchor, entry.word) }
            } else {
                0.0
            }
            val corpusTrigram = maxOf(
                CorpusTrigramIndex.score(
                    previousPreviousCommittedWord, previousCommittedWord, entry.word
                ),
                CorpusTrigramIndex.scoreFromLeftContext(prevContext, entry.word)
            )
            // Only apply POSITIVE neural boost here: rare OOV junk words (e.g.
            // 先宰/先載) return 0.0, so negative neural scores on in-vocab words
            // (e.g. 先在 = -4.05 -> -18,000!) would bury real words under junk.
            // Also bound the linear boost relative to baseFreq so a freq=1 word
            // cannot jump to 25,001 over common homophones.
            val ctx = maxOf(
                (ctxBigram[entry.word] ?: 0.0).coerceIn(0.0, CORPUS_PMI_CLAMP),
                corpusTrigram
            ) + NEURAL_ASSOC_WEIGHT * neural.coerceIn(0.0, NEURAL_SCORE_CLAMP) +
                taiwanBonus
            val freqScaledCap = minOf(
                CORPUS_CTX_BOOST_CAP,
                maxOf(CORPUS_CTX_MIN_CAP, entry.baseFreq.toLong() * 3L)
            )
            (ctx * CORPUS_CTX_WEIGHT).toLong()
                .coerceIn(0L, freqScaledCap)
        } else {
            0L
        }
        val demotion = if (userFreqStore.hasDemotions) userFreqStore.demotionPenalty(entry.word) else 0.0
        val base = if (demotion > 0.0) {
            // Strongly demoted words sink below every normal candidate
            -1_000_000L - (demotion * 100_000.0).toLong() + entry.baseFreq.toLong()
        } else {
            val phraseBonus = if (entry.syllables.size >= 2) 5_000L else 0L
            entry.baseFreq.toLong() + unigramBoost + bigramBoost +
                trigramBoost + corpusCtxBoost + phraseBonus
        }
        targetCache?.put(entry, base)
        return base + bonus
    }

    companion object {
        private const val USER_UNIGRAM_WEIGHT = 80_000.0
        private const val USER_BIGRAM_WEIGHT = 100_000.0
        private const val USER_TRIGRAM_WEIGHT = 130_000.0
        private const val QUERY_CACHE_CAPACITY = 384
        private const val SQL_EXACT_QUERY_LIMIT = 120
        private const val MAX_MULTI_SYLLABLE_READINGS = 32
        private const val MAX_FUZZY_INPUT_LEN = 10
        private const val MAX_FUZZY_VARIANTS = 72
        private const val FUZZY_TIME_BUDGET_MS = 8L
        private const val FUZZY_HARD_TIME_BUDGET_MS = 16L
        private const val FUZZY_ONE_KEY_PENALTY = 50_000L
        private const val FUZZY_STRUCTURAL_PENALTY = 80_000L
        private const val NEURAL_ASSOC_WEIGHT = 0.3
        private const val ASSOC_FREQ_ALPHA = 0.4
        private const val CORPUS_CTX_WEIGHT = 20_000.0
        private const val COMPLETION_REMAINING_KEY_PENALTY = 0.15
        private const val MAX_SAFE_COMPLETIONS = 2
        // Strict everyday-word floor for mid-typing completions:
        // 不知道 310k / 不好意思 320k / 沒關係 300k / 現在是 4.1k pass,
        // rare/obscure phrases never appear as completions.
        private const val COMPLETION_FREQ_MIN = 3_000
        private const val PERSONAL_COMPLETION_SCORE = 1_000_000L
        private const val RESERVED_COMPLETION_SLOTS = 3
        private const val RESERVED_PARTIAL_SLOTS = 5
        private const val DOMINANT_MULTI_FREQ_THRESHOLD = 10_000
        private const val COMMON_HOMOPHONE_MIN_FREQ = 3_000
        private const val DOMINANT_HOMOPHONE_RATIO = 25
        private const val PARTIAL_PROMOTE_MIN_FREQ = 5_000
        private const val PREFIX_QUERY_LIMIT = 48
        private const val PARTIAL_RESULT_MIN_MS = 8L
        private const val MAX_ORDER_TOLERANT_LEN = 16
        private const val ORDER_TOLERANT_PENALTY = 60_000L
        private const val ORDER_TOLERANT_QUERY_LIMIT = 8
        // Ranking guardrails: context/model/personal influence is capped
        // so common words typed correctly cannot be washed out by
        // big-data statistics or runaway learning counts.
        private const val CORPUS_PMI_CLAMP = 4.0
        private const val NEURAL_SCORE_CLAMP = 3.0
        private const val CORPUS_CTX_BOOST_CAP = 25_000L
        private const val CORPUS_CTX_MIN_CAP = 1_500L
        // Personal caps lowered (2026-12-29): with 559 unigram /
        // 1011 bigram habits learned, 240k/200k/260k caps washed
        // common words （輸入 28k) under learned junk （路在也）.
        private const val USER_UNIGRAM_BOOST_CAP = 70_000L
        private const val USER_BIGRAM_BOOST_CAP = 60_000L
        private const val USER_TRIGRAM_BOOST_CAP = 80_000L
        private const val NEXT_WORD_MAX_SUGGESTIONS = 3
        private const val NEXT_WORD_PERSONAL_MIN_COUNT = 3
        private const val NEXT_WORD_EVIDENCE_MIN = 2.5
        private const val NEXT_WORD_FREQ_MIN = 20_000
        private const val STRONG_EXACT_MULTI_MIN_FREQ = 20_000
        private const val INITIALS_PROMOTE_MIN_SCORE = 150_000L
        private const val COMPLETION_CTX_CAP = 3.0
        private const val PERSONAL_CTX_SCORE_CAP = 2.5
        // Abbreviation （簡拼） decoding bounds + ranking guardrails.
        private const val MAX_ABBREVIATION_INPUT_LEN = 12
        private const val MAX_ABBREVIATION_EXACT_SPAN = 12
        private const val MAX_ABBREVIATION_INITIALS_SPAN = 6
        private const val ABBREVIATION_EXACT_EDGE_LIMIT = 8
        private const val ABBREVIATION_INITIALS_EDGE_LIMIT = 16
        private const val ABBREVIATION_EDGES_PER_POSITION = 20
        private const val ABBREVIATION_BEAM_SIZE = 12
        private const val ABBREVIATION_MAX_CANDIDATES = 24
        private const val ABBREVIATION_SYLLABLE_PENALTY = 0.25
        private const val ABBREVIATION_SEGMENT_PENALTY = 0.12
        private const val ABBREVIATION_CORPUS_WEIGHT = 0.5
        private const val ABBREVIATION_NEURAL_WEIGHT = 0.3
        private const val ABBREVIATION_PERSONAL_UNI_WEIGHT = 0.35
        private const val ABBREVIATION_PERSONAL_BI_WEIGHT = 0.5
        private const val ABBREVIATION_PERSONAL_CAP = 1.5
        private const val ABBREVIATION_TRANSITION_CAP = 3.0
        // exp(avg logProb) * corpus mass = geometric-mean frequency,
        // same scale as pure-initials raw-frequency scores.
        private const val ABBREVIATION_SCORE_SCALE = 50_000_000.0
        private const val INITIALS_RESERVE_MIN_SCORE = 15_000L
        private const val RESERVED_INITIALS_SLOTS = 5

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
                        // A digit code foreign to this layout (e.g. 'A'
                        // after switching to a 10-key preset mid-composing)
                        // must still render something: an empty preview
                        // hides the composing state and the backspace tail.
                        sb.append(firstSym ?: '…')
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
