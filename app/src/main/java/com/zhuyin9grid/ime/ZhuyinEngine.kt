package com.zhuyin9grid.ime

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

/**
 * Standard Taiwan 9-grid Zhuyin key layout and tone definitions.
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

    fun matchesSymbol(symbol: Char): Boolean = when (this) {
        is Digit -> ZhuyinLayout.SYMBOL_TO_KEY[symbol] == digit
        is ExactSymbol -> this.symbol == symbol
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
    val baseFreq: Int
)

enum class MatchTier(val priority: Int) {
    EXACT(0),
    PARTIAL_PREFIX(1),
    PREFIX(2),
    INITIALS(3),
    SYLLABLE_FUZZY(4)
}

data class Candidate(
    val entry: DictEntry,
    val tier: MatchTier,
    val score: Long,
    val consumedTokenCount: Int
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
    fun getBoostCount(key: String): Int
    fun incrementBoostCount(key: String): Int
}

class InMemoryUserFrequencyStore : UserFrequencyStore {
    private val map = HashMap<String, Int>()

    override fun getBoostCount(key: String): Int = map[key] ?: 0

    override fun incrementBoostCount(key: String): Int {
        val next = (map[key] ?: 0) + 1
        map[key] = next
        return next
    }
}

/**
 * Core 9-grid Zhuyin lookup engine supporting:
 * - Exact T9 full-key lookup (e.g. 2038 -> 你好, 40830937 -> 九宮格)
 * - Incremental / partial-prefix selection (selecting a leading phrase/char retains remaining tokens)
 * - Prefix completion & initials shorthand (簡拼)
 * - Syllable-aligned fuzzy T9 matching
 * - Five-tone filtering, exact long-press symbol constraints, reading locking, and user-frequency memory
 */
class ZhuyinEngine(
    private val userFreqStore: UserFrequencyStore = InMemoryUserFrequencyStore()
) {
    private val exactT9Index = HashMap<String, MutableList<DictEntry>>(32768)
    private val initialsIndex = HashMap<String, MutableList<DictEntry>>(16384)
    private val multiSyllableByFirstDigit: Array<MutableList<DictEntry>> =
        Array(10) { ArrayList() }
    private var sortedT9Keys: List<String> = emptyList()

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
        exactT9Index.clear()
        initialsIndex.clear()
        for (bucket in multiSyllableByFirstDigit) {
            bucket.clear()
        }

        var totalEntries = 0
        var singleCharEntries = 0
        var phraseEntries = 0
        var malformedLines = 0
        val uniqueSingles = HashSet<String>(16384)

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

            exactT9Index.getOrPut(entry.t9Key) { ArrayList(4) }.add(entry)
            if (codePointCount == 1) {
                singleCharEntries++
                uniqueSingles.add(word)
            } else {
                phraseEntries++
                initialsIndex.getOrPut(entry.initialsKey) { ArrayList(4) }.add(entry)
                val firstIdx = entry.t9Key[0] - '0'
                if (firstIdx in 0..9) {
                    multiSyllableByFirstDigit[firstIdx].add(entry)
                }
            }
            totalEntries++
        }

        for (list in exactT9Index.values) {
            list.sortByDescending { it.baseFreq }
        }
        for (list in initialsIndex.values) {
            list.sortByDescending { it.baseFreq }
        }
        for (bucket in multiSyllableByFirstDigit) {
            bucket.sortByDescending { it.baseFreq }
        }
        sortedT9Keys = exactT9Index.keys.sorted()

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

    fun recordSelection(entry: DictEntry) {
        recordSelection(entry.word, entry.zhuyin)
    }

    fun recordSelection(word: String, zhuyin: String) {
        userFreqStore.incrementBoostCount(userFreqKey(word, zhuyin))
    }

    fun queryDigits(
        digits: String,
        toneFilter: ZhuyinTone = ZhuyinTone.ANY,
        lockedReading: String? = null,
        maxResults: Int = 80
    ): QueryResult {
        val tokens = digits.map { ch ->
            require(ch in '0'..'9') { "Invalid T9 digit: $ch" }
            InputToken.Digit(ch)
        }
        return query(tokens, toneFilter, lockedReading, maxResults)
    }

    fun query(
        tokens: List<InputToken>,
        toneFilter: ZhuyinTone = ZhuyinTone.ANY,
        lockedReading: String? = null,
        maxResults: Int = 80
    ): QueryResult {
        if (tokens.isEmpty() || !isLoaded) {
            return QueryResult(emptyList(), emptyList(), hasFirstToneMatches = false)
        }

        val digitString = buildString(tokens.size) {
            for (token in tokens) append(token.digit)
        }
        val hasExactSymbolConstraint = tokens.any { it is InputToken.ExactSymbol }

        val bestByWordAndReading = LinkedHashMap<String, Candidate>(160)

        fun consider(entry: DictEntry, tier: MatchTier, consumedCount: Int) {
            val score = computeScore(entry, tier, tokens.size)
            val key = "${entry.word}\t${entry.zhuyin}"
            val existing = bestByWordAndReading[key]
            if (existing == null ||
                tier.priority < existing.tier.priority ||
                (tier.priority == existing.tier.priority && consumedCount > existing.consumedTokenCount) ||
                (tier.priority == existing.tier.priority &&
                    consumedCount == existing.consumedTokenCount &&
                    score > existing.score)
            ) {
                bestByWordAndReading[key] = Candidate(entry, tier, score, consumedCount)
            }
        }

        // 1. Exact T9 key match (consumes all tokens)
        val exactMatches = exactT9Index[digitString]
        if (exactMatches != null) {
            for (entry in exactMatches) {
                if (!hasExactSymbolConstraint || matchesTokensRange(entry, tokens, tokens.size)) {
                    consider(entry, MatchTier.EXACT, tokens.size)
                }
            }
        }

        // 2. Partial-prefix exact matches for incremental selection (逐步選字):
        //    Match leading sub-sequences (longest first) so selecting a front phrase/character
        //    retains the remaining tokens in the composing buffer.
        if (tokens.size >= 2) {
            for (prefixLen in (tokens.size - 1) downTo 1) {
                val subKey = digitString.substring(0, prefixLen)
                val subMatches = exactT9Index[subKey] ?: continue
                var addedForLen = 0
                for (entry in subMatches) {
                    if (toneFilter != ZhuyinTone.ANY && entry.lastTone != toneFilter) continue
                    if (!hasExactSymbolConstraint || matchesTokensRange(entry, tokens, prefixLen)) {
                        consider(entry, MatchTier.PARTIAL_PREFIX, prefixLen)
                        addedForLen++
                        if (addedForLen >= 24) break
                    }
                }
            }
        }

        // 3. Prefix T9 key completion (longer dictionary entries starting with current tokens)
        val prefixStart = lowerBound(sortedT9Keys, digitString)
        var prefixEntriesAdded = 0
        val maxPrefixCandidates = if (exactMatches.isNullOrEmpty()) 80 else 40
        var idx = prefixStart
        while (idx < sortedT9Keys.size && prefixEntriesAdded < maxPrefixCandidates) {
            val key = sortedT9Keys[idx]
            if (!key.startsWith(digitString)) break
            if (key.length > digitString.length) {
                val list = exactT9Index[key]
                if (list != null) {
                    var perKey = 0
                    for (entry in list) {
                        if (!hasExactSymbolConstraint || matchesTokensPrefix(entry, tokens)) {
                            consider(entry, MatchTier.PREFIX, tokens.size)
                            prefixEntriesAdded++
                            perKey++
                            if (perKey >= 6 || prefixEntriesAdded >= maxPrefixCandidates) break
                        }
                    }
                }
            }
            idx++
        }

        // 4. Initials-only multi-syllable shorthand match (簡拼)
        if (tokens.size >= 2) {
            val initMatches = initialsIndex[digitString]
            if (initMatches != null) {
                var added = 0
                for (entry in initMatches) {
                    if (entry.t9Key.length > tokens.size && matchesInitials(entry, tokens)) {
                        consider(entry, MatchTier.INITIALS, tokens.size)
                        added++
                        if (added >= 30) break
                    }
                }
            }
        }

        // 5. Syllable-aligned fuzzy T9 fallback (for abbreviated multi-syllable input)
        if (tokens.size >= 3) {
            val firstIdx = digitString[0] - '0'
            if (firstIdx in 0..9) {
                var fuzzyAdded = 0
                for (entry in multiSyllableByFirstDigit[firstIdx]) {
                    if (entry.t9Key.length <= tokens.size) continue
                    if (entry.syllables.size > tokens.size) continue
                    if (matchesTokensSyllableFuzzy(entry, tokens)) {
                        consider(entry, MatchTier.SYLLABLE_FUZZY, tokens.size)
                        fuzzyAdded++
                        if (fuzzyAdded >= 40) break
                    }
                }
            }
        }

        val allMatched = bestByWordAndReading.values.toList()
        val hasFirstToneMatches = allMatched.any { it.entry.lastTone == ZhuyinTone.FIRST }

        val toneFiltered = if (toneFilter == ZhuyinTone.ANY) {
            allMatched
        } else {
            allMatched.filter { it.entry.lastTone == toneFilter }
        }

        val sortedAll = toneFiltered.sortedWith(CANDIDATE_COMPARATOR)

        // Extract top readings for the upper reading filter bar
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

        // Deduplicate displayed words while preserving highest-ranked candidate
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

    private fun computeScore(entry: DictEntry, tier: MatchTier, inputLen: Int): Long {
        val userBoost = userFreqStore.getBoostCount(userFreqKey(entry.word, entry.zhuyin))
        val boostBonus = userBoost.toLong() * USER_BOOST_WEIGHT
        val lengthPenalty = if (tier == MatchTier.PREFIX) {
            (entry.t9Key.length - inputLen).coerceAtLeast(0).toLong() * 500L
        } else {
            0L
        }
        val phraseBonus = if (tier == MatchTier.EXACT && entry.syllables.size >= 2) 5000L else 0L
        return entry.baseFreq.toLong() + boostBonus + phraseBonus - lengthPenalty
    }

    private fun matchesTokensRange(entry: DictEntry, tokens: List<InputToken>, count: Int): Boolean {
        if (entry.phoneticOnly.length != count) return false
        for (i in 0 until count) {
            if (!tokens[i].matchesSymbol(entry.phoneticOnly[i])) return false
        }
        return true
    }

    private fun matchesTokensPrefix(entry: DictEntry, tokens: List<InputToken>): Boolean {
        if (entry.phoneticOnly.length < tokens.size) return false
        for (i in tokens.indices) {
            if (!tokens[i].matchesSymbol(entry.phoneticOnly[i])) return false
        }
        return true
    }

    private fun matchesInitials(entry: DictEntry, tokens: List<InputToken>): Boolean {
        if (entry.syllables.size != tokens.size) return false
        for (i in tokens.indices) {
            if (!tokens[i].matchesSymbol(entry.syllables[i].phonetic[0])) return false
        }
        return true
    }

    private fun matchesTokensSyllableFuzzy(entry: DictEntry, tokens: List<InputToken>): Boolean {
        val syllables = entry.syllables
        val nSyl = syllables.size
        val nTok = tokens.size
        if (nTok < nSyl || nTok > entry.phoneticOnly.length) return false

        fun dfs(sylIdx: Int, tokIdx: Int): Boolean {
            if (sylIdx == nSyl) return tokIdx == nTok
            val remainingSyls = nSyl - sylIdx
            val remainingToks = nTok - tokIdx
            if (remainingToks < remainingSyls) return false

            val phonetic = syllables[sylIdx].phonetic
            if (!tokens[tokIdx].matchesSymbol(phonetic[0])) return false

            val maxConsume = minOf(phonetic.length, remainingToks - (remainingSyls - 1))
            if (maxConsume >= 3 && phonetic.length == 3) {
                if (tokens[tokIdx + 1].matchesSymbol(phonetic[1]) &&
                    tokens[tokIdx + 2].matchesSymbol(phonetic[2]) &&
                    dfs(sylIdx + 1, tokIdx + 3)
                ) {
                    return true
                }
            }
            if (maxConsume >= 2 && phonetic.length >= 2) {
                val secondMatches = tokens[tokIdx + 1].matchesSymbol(phonetic[1]) ||
                    (phonetic.length == 3 && tokens[tokIdx + 1].matchesSymbol(phonetic[2]))
                if (secondMatches && dfs(sylIdx + 1, tokIdx + 2)) {
                    return true
                }
            }
            return dfs(sylIdx + 1, tokIdx + 1)
        }

        return dfs(0, 0)
    }

    companion object {
        private const val USER_BOOST_WEIGHT = 250_000L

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

        private fun userFreqKey(word: String, zhuyin: String): String = "$word|$zhuyin"

        private fun lowerBound(sortedList: List<String>, prefix: String): Int {
            var low = 0
            var high = sortedList.size
            while (low < high) {
                val mid = (low + high) ushr 1
                if (sortedList[mid] < prefix) {
                    low = mid + 1
                } else {
                    high = mid
                }
            }
            return low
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
