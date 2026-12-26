package com.zhuyin9grid.ime

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

/**
 * Standard Taiwan 9-grid Zhuyin key layout, flick directions, and tone definitions.
 */
object ZhuyinLayout {
    val KEY_TO_SYMBOLS: Map<Char, String> = linkedMapOf(
        '1' to "ㄅㄆㄇㄈ",
        '2' to "ㄉㄊㄋㄌ",
        '3' to "ㄍㄎㄏ",
        '4' to "ㄐㄑㄒ",
        '5' to "ㄓㄔㄕㄖ",
        '6' to "ㄗㄘㄙ",
        '7' to "ㄚㄛㄜㄝ",
        '8' to "ㄞㄟㄠㄡ",
        '9' to "ㄢㄣㄤㄥ",
        '0' to "ㄧㄨㄩㄦ"
    )

    val SYMBOL_TO_KEY: Map<Char, Char> = buildMap {
        for ((key, symbols) in KEY_TO_SYMBOLS) {
            for (symbol in symbols) {
                put(symbol, key)
            }
        }
    }

    val INITIALS: Set<Char> = "ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙ".toSet()
    val MEDIALS: Set<Char> = "ㄧㄨㄩ".toSet()
    val RIMES: Set<Char> = "ㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄦ".toSet()
    val TONE_MARKS: Set<Char> = setOf('ˊ', 'ˇ', 'ˋ', '˙')

    val QUICK_PUNCTUATIONS: List<String> = listOf("，", "。", "？", "！", "、", "：", "（", "）", "～")

    enum class FlickDirection(val symbolIndex: Int) {
        LEFT(0),
        UP(1),
        RIGHT(2),
        DOWN(3)
    }

    fun symbolForFlick(digit: Char, direction: FlickDirection): Char? {
        val symbols = KEY_TO_SYMBOLS[digit] ?: return null
        if (symbols.isEmpty()) return null
        val index = direction.symbolIndex.coerceAtMost(symbols.lastIndex)
        return symbols[index]
    }

    fun symbolClassRank(ch: Char): Int = when (ch) {
        in INITIALS -> 0
        in MEDIALS -> 1
        in RIMES -> 2
        else -> -1
    }

    fun isZhuyinSymbol(ch: Char): Boolean = ch in SYMBOL_TO_KEY

    fun isValidBopomofoChar(ch: Char): Boolean = ch in SYMBOL_TO_KEY || ch in TONE_MARKS

    fun toT9Digits(zhuyin: String): String {
        val sb = StringBuilder(zhuyin.length)
        for (ch in zhuyin) {
            val digit = SYMBOL_TO_KEY[ch]
            if (digit != null) {
                sb.append(digit)
            }
        }
        return sb.toString()
    }
}

enum class ZhuyinTone(val mark: Char?, val label: String) {
    ANY(null, ""),
    FIRST(null, "一聲"),
    SECOND('ˊ', "ˊ"),
    THIRD('ˇ', "ˇ"),
    FOURTH('ˋ', "ˋ"),
    NEUTRAL('˙', "˙");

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
    abstract val digit: Char
    abstract val displayText: String

    data class Digit(override val digit: Char) : InputToken() {
        override val displayText: String get() = digit.toString()
    }

    data class ExactSymbol(val symbol: Char) : InputToken() {
        override val digit: Char = ZhuyinLayout.SYMBOL_TO_KEY[symbol]
            ?: throw IllegalArgumentException("Not a valid Zhuyin symbol: $symbol")
        override val displayText: String get() = symbol.toString()
    }

    /**
     * Hard tone & syllable boundary anchor inserted when pressing ˊ/ˇ/ˋ/˙ or Space (一聲).
     * Locks the preceding syllable's tone and boundary while allowing continuous typing afterwards.
     */
    data class ToneAnchor(val tone: ZhuyinTone) : InputToken() {
        init {
            require(tone != ZhuyinTone.ANY) { "ToneAnchor requires a concrete tone" }
        }

        override val digit: Char get() = ' '
        override val displayText: String get() = tone.mark?.toString() ?: "ˉ"
    }

    fun matchesSymbol(symbol: Char): Boolean = when (this) {
        is Digit -> ZhuyinLayout.SYMBOL_TO_KEY[symbol] == digit
        is ExactSymbol -> this.symbol == symbol
        is ToneAnchor -> false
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
    val hasFirstToneMatches: Boolean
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
}

/**
 * High-performance anti-collision 9-grid Zhuyin engine combining:
 * - [ValidSyllables] (416 Taiwan Mandarin legal syllables)
 * - [ZhuyinTrie] (10-way prefix Trie for < 5ms queries)
 * - [ViterbiDecoder] (DAG + Beam Search Top-K continuous sentence decoding)
 * - Hard tone & syllable boundary anchors ([InputToken.ToneAnchor])
 * - Incremental selection ([consumeCandidateTokens])
 * - Personal unigram + bigram frequency learning ([UserFrequencyStore])
 */
class ZhuyinEngine(
    private val userFreqStore: UserFrequencyStore = InMemoryUserFrequencyStore()
) {
    val trie: ZhuyinTrie = ZhuyinTrie()
    private val viterbiDecoder = ViterbiDecoder(trie, userFreqStore)
    private val initialsIndex = HashMap<String, MutableList<DictEntry>>(16384)

    @Volatile
    var stats: DictionaryStats = DictionaryStats(0, 0, 0, 0, 0)
        private set

    val isLoaded: Boolean
        get() = stats.totalEntries > 0

    fun loadFromStream(inputStream: InputStream): DictionaryStats {
        BufferedReader(InputStreamReader(inputStream, StandardCharsets.UTF_8)).use { reader ->
            return loadFromReader(reader)
        }
    }

    fun loadFromReader(reader: BufferedReader): DictionaryStats {
        trie.clear()
        initialsIndex.clear()

        var totalEntries = 0
        var singleCharEntries = 0
        var phraseEntries = 0
        var malformedLines = 0
        val uniqueSingles = HashSet<String>(20000)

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
            val syllables = splitSyllables(zhuyin, codePointCount)
            if (syllables == null || syllables.isEmpty()) {
                malformedLines++
                return@forEachLine
            }
            if (!syllables.all { ValidSyllables.isValidSyllable(it.phonetic) }) {
                malformedLines++
                return@forEachLine
            }

            val phoneticBuilder = StringBuilder(zhuyin.length)
            val t9Builder = StringBuilder(zhuyin.length)
            val initialsBuilder = StringBuilder(syllables.size)
            for (syl in syllables) {
                phoneticBuilder.append(syl.phonetic)
                t9Builder.append(syl.t9Key)
                initialsBuilder.append(syl.t9Key[0])
            }

            val entry = DictEntry(
                word = word,
                zhuyin = zhuyin,
                phoneticOnly = phoneticBuilder.toString(),
                t9Key = t9Builder.toString(),
                initialsKey = initialsBuilder.toString(),
                syllables = syllables,
                lastTone = syllables.last().tone,
                baseFreq = freq
            )

            trie.insert(entry)
            if (codePointCount == 1) {
                singleCharEntries++
                uniqueSingles.add(word)
            } else {
                phraseEntries++
                initialsIndex.getOrPut(entry.initialsKey) { ArrayList(4) }.add(entry)
            }
            totalEntries++
        }

        trie.finalizeOrder()
        for (list in initialsIndex.values) {
            list.sortByDescending { it.baseFreq }
        }

        val loadedStats = DictionaryStats(
            totalEntries = totalEntries,
            singleCharEntries = singleCharEntries,
            uniqueSingleChars = uniqueSingles.size,
            phraseEntries = phraseEntries,
            malformedLines = malformedLines
        )
        stats = loadedStats
        return loadedStats
    }

    fun recordSelection(entry: DictEntry, previousCommittedWord: String? = null) {
        userFreqStore.incrementUnigramCount(entry.word, entry.zhuyin)
        if (!previousCommittedWord.isNullOrEmpty()) {
            userFreqStore.incrementBigramCount(previousCommittedWord, entry.word)
        }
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
    }

    fun queryDigits(
        digits: String,
        toneFilter: ZhuyinTone = ZhuyinTone.ANY,
        lockedReading: String? = null,
        maxResults: Int = 80,
        previousCommittedWord: String? = null
    ): QueryResult {
        val tokens = digits.map { ch ->
            require(ch in '0'..'9') { "Invalid T9 digit: $ch" }
            InputToken.Digit(ch)
        }
        return query(tokens, toneFilter, lockedReading, maxResults, previousCommittedWord)
    }

    fun query(
        tokens: List<InputToken>,
        toneFilter: ZhuyinTone = ZhuyinTone.ANY,
        lockedReading: String? = null,
        maxResults: Int = 80,
        previousCommittedWord: String? = null
    ): QueryResult {
        if (tokens.isEmpty() || !isLoaded) {
            return QueryResult(emptyList(), emptyList(), hasFirstToneMatches = false)
        }

        val parsed = ParsedInput.parse(tokens, trailingToneFilter = toneFilter)
        if (parsed.phoneticLength == 0) {
            return QueryResult(emptyList(), emptyList(), hasFirstToneMatches = false)
        }

        // Check whether 1st tone matches exist if trailing tone isn't locked yet
        val hasFirstToneMatches = checkHasFirstToneMatches(parsed)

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

        // 1. Direct exact Trie match covering the entire phonetic input
        val exactEntries = trie.findExact(parsed.digitString)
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

        // 2. DAG + Viterbi Beam Search Top-K continuous sentence decoding (handles 2~10+ chars cleanly)
        val decodedSentences = viterbiDecoder.decodeTopK(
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

        // 3. Partial-prefix exact matches for incremental selection (逐步選字):
        //    Selecting a leading phrase/character commits it and retains remaining tokens.
        if (parsed.phoneticLength >= 2) {
            trie.walkMatchesFrom(parsed.digits, start = 0, maxLength = parsed.phoneticLength - 1) { prefixEnd, subEntries ->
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

        // 4. Trie prefix completions (predictive completion when mid-syllable or no trailing anchor)
        if (!parsed.hasAnyAnchor && parsed.phoneticLength <= 10) {
            val maxCompletions = if (exactEntries.isEmpty() && decodedSentences.isEmpty()) 60 else 25
            val completions = trie.findPrefixCompletions(
                digits = parsed.digitString,
                maxEntries = maxCompletions,
                maxPerNode = 5
            ) { entry ->
                !parsed.hasExactSymbolConstraint || matchesPhoneticPrefix(entry, parsed)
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

        // 5. Initials shorthand (簡拼) when no tone anchors are present
        if (!parsed.hasAnyAnchor && parsed.phoneticLength in 2..6) {
            val initMatches = initialsIndex[parsed.digitString]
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

        // Extract top distinct readings for the upper reading filter bar
        val readingOrder = LinkedHashMap<String, Candidate>(32)
        for (cand in sortedAll) {
            if (cand.entry.zhuyin !in readingOrder) {
                readingOrder[cand.entry.zhuyin] = cand
                if (readingOrder.size >= 24) break
            }
        }
        val readings = readingOrder.keys.toList()

        // Apply optional locked reading filter
        val finalCandidates = if (lockedReading != null && lockedReading in readingOrder) {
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

        return QueryResult(
            readings = readings,
            candidates = dedupedWords,
            hasFirstToneMatches = hasFirstToneMatches
        )
    }

    private fun checkHasFirstToneMatches(parsed: ParsedInput): Boolean {
        val exact = trie.findExact(parsed.digitString)
        for (entry in exact) {
            if (entry.lastTone == ZhuyinTone.FIRST &&
                parsed.matchesEntryAt(entry, 0, parsed.phoneticLength)
            ) {
                return true
            }
        }
        // Check trailing syllable suffix (1..3 digits) for continuous typing 1st-tone anchor check
        val n = parsed.phoneticLength
        for (len in 1..minOf(3, n)) {
            val start = n - len
            val suffix = parsed.digitString.substring(start, n)
            val entries = trie.findExact(suffix)
            for (entry in entries) {
                if (entry.syllables.size == 1 && entry.lastTone == ZhuyinTone.FIRST) {
                    var ok = true
                    if (parsed.hasExactSymbolConstraint) {
                        for (k in 0 until len) {
                            if (!parsed.phoneticTokens[start + k].matchesSymbol(entry.phoneticOnly[k])) {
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
            if (!parsed.phoneticTokens[i].matchesSymbol(entry.phoneticOnly[i])) return false
        }
        return true
    }

    private fun matchesInitials(entry: DictEntry, parsed: ParsedInput): Boolean {
        if (entry.syllables.size != parsed.phoneticLength) return false
        for (i in 0 until parsed.phoneticLength) {
            if (!parsed.phoneticTokens[i].matchesSymbol(entry.syllables[i].phonetic[0])) return false
        }
        return true
    }

    companion object {
        private const val USER_UNIGRAM_WEIGHT = 250_000L
        private const val USER_BIGRAM_WEIGHT = 350_000L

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

        fun splitSyllables(zhuyin: String, expectedCount: Int): List<ZhuyinSyllable>? {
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
                    val t9Key = ZhuyinLayout.toT9Digits(phonetic)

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
