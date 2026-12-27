package com.zhuyin9grid.ime

/**
 * Parsed phonetic sequence and hard-anchor metadata shared by [ZhuyinEngine] and [ViterbiDecoder].
 */
data class ParsedInput(
    val layout: ZhuyinLayoutPreset,
    val phoneticTokens: List<InputToken>,
    val digitString: String,
    val digits: CharArray,
    val phoneticString: String,
    val toneAnchors: Array<ZhuyinTone?>,
    val hardBreaks: BooleanArray,
    /** Subset of [hardBreaks] from explicit manual syllable breaks only (not tone anchors). */
    val manualBreaks: BooleanArray,
    val rawCountAfterPhonetic: IntArray,
    val hasAnyBreak: Boolean,
    val hasExactSymbolConstraint: Boolean
) {
    val phoneticLength: Int get() = phoneticTokens.size

    /**
     * True when a hard break (manual syllable break or tone anchor) lies
     * strictly inside the span [start, end). Such a span must never become a
     * single decoded segment: the user explicitly segmented there.
     * Breaks exactly at [start] or [end] are segment boundaries and are fine.
     */
    fun crossesHardBreak(start: Int, end: Int): Boolean {
        for (pos in (start + 1) until end) {
            if (pos in hardBreaks.indices && hardBreaks[pos]) return true
        }
        return false
    }

    /** Like [crossesHardBreak] but only for explicit manual breaks. */
    fun crossesManualBreak(start: Int, end: Int): Boolean {
        for (pos in (start + 1) until end) {
            if (pos in manualBreaks.indices && manualBreaks[pos]) return true
        }
        return false
    }

    fun matchesEntryAt(entry: DictEntry, start: Int, end: Int): Boolean {
        if (end - start != entry.phoneticOnly.length) return false
        for (i in 0 until entry.phoneticOnly.length) {
            if (!phoneticTokens[start + i].matchesSymbol(entry.phoneticOnly[i], layout)) {
                return false
            }
        }
        // Validate any interior/trailing tone anchors against syllable boundaries
        var cursor = start
        for (syl in entry.syllables) {
            val nextCursor = cursor + syl.phonetic.length
            val anchor = toneAnchors.getOrNull(nextCursor)
            if (anchor != null && anchor != ZhuyinTone.ANY && syl.tone != anchor) {
                return false
            }
            cursor = nextCursor
        }
        return true
    }

    companion object {
        fun parse(
            rawTokens: List<InputToken>,
            layout: ZhuyinLayoutPreset,
            trailingToneFilter: ZhuyinTone = ZhuyinTone.ANY
        ): ParsedInput {
            val phoneticTokens = ArrayList<InputToken>(rawTokens.size)
            val digitBuf = StringBuilder(rawTokens.size)
            val phoneticBuf = StringBuilder(rawTokens.size)
            val anchorsList = ArrayList<ZhuyinTone?>(rawTokens.size + 1).apply { add(null) }
            val breaksList = ArrayList<Boolean>(rawTokens.size + 1).apply { add(true) }
            val manualBreaksList = ArrayList<Boolean>(rawTokens.size + 1).apply { add(false) }
            val rawAfterList = ArrayList<Int>(rawTokens.size + 1).apply { add(0) }
            var hasAnyBreak = false
            var hasExact = false

            for (idx in rawTokens.indices) {
                val tok = rawTokens[idx]
                when (tok) {
                    is InputToken.Digit -> {
                        phoneticTokens.add(tok)
                        digitBuf.append(tok.digit)
                        anchorsList.add(null)
                        breaksList.add(false)
                        manualBreaksList.add(false)
                        rawAfterList.add(idx + 1)
                    }
                    is InputToken.ExactSymbol -> {
                        hasExact = true
                        phoneticTokens.add(tok)
                        digitBuf.append(tok.keyCodeFor(layout))
                        phoneticBuf.append(tok.symbol)
                        anchorsList.add(null)
                        breaksList.add(false)
                        manualBreaksList.add(false)
                        rawAfterList.add(idx + 1)
                    }
                    is InputToken.ToneAnchor -> {
                        val lastPos = anchorsList.lastIndex
                        anchorsList[lastPos] = tok.tone
                        breaksList[lastPos] = true
                        rawAfterList[lastPos] = idx + 1
                        hasAnyBreak = true
                    }
                    InputToken.SyllableBreak -> {
                        val lastPos = breaksList.lastIndex
                        breaksList[lastPos] = true
                        manualBreaksList[lastPos] = true
                        rawAfterList[lastPos] = idx + 1
                        hasAnyBreak = true
                    }
                }
            }

            if (trailingToneFilter != ZhuyinTone.ANY && anchorsList.isNotEmpty()) {
                anchorsList[anchorsList.lastIndex] = trailingToneFilter
                breaksList[breaksList.lastIndex] = true
                hasAnyBreak = true
            }
            if (breaksList.isNotEmpty()) {
                breaksList[breaksList.lastIndex] = true
            }

            val digitsStr = digitBuf.toString()
            return ParsedInput(
                layout = layout,
                phoneticTokens = phoneticTokens,
                digitString = digitsStr,
                digits = digitsStr.toCharArray(),
                phoneticString = phoneticBuf.toString(),
                toneAnchors = anchorsList.toTypedArray(),
                hardBreaks = breaksList.toBooleanArray(),
                manualBreaks = manualBreaksList.toBooleanArray(),
                rawCountAfterPhonetic = rawAfterList.toIntArray(),
                hasAnyBreak = hasAnyBreak,
                hasExactSymbolConstraint = hasExact
            )
        }
    }
}

data class DecodedSentence(
    val segments: List<DictEntry>,
    val combinedEntry: DictEntry,
    val score: Double
)

/**
 * Lightweight on-demand DAG + Viterbi Beam Search decoder querying [DictLookup]
 * directly without holding the full dictionary in JVM memory.
 */
class ViterbiDecoder(
    private val lookup: DictLookup,
    private val userFreqStore: UserFrequencyStore,
    private val entryBuilder: (DictHit, ZhuyinLayoutPreset) -> DictEntry?
) {
    private data class BeamState(
        val segments: List<DictEntry>,
        val score: Double
    )

    fun decodeTopK(
        parsed: ParsedInput,
        previousCommittedWord: String? = null,
        exactMode: Boolean = false,
        beamSize: Int = DEFAULT_BEAM_SIZE,
        maxEdgeLen: Int = MAX_EDGE_LEN
    ): List<DecodedSentence> {
        val n = parsed.phoneticLength
        if (n < 2 || n > MAX_DECODE_LEN) return emptyList()

        val dp = Array<MutableList<BeamState>>(n + 1) { ArrayList(beamSize) }
        dp[0].add(BeamState(emptyList(), 0.0))

        for (start in 0 until n) {
            val states = dp[start]
            if (states.isEmpty()) continue
            val maxEnd = minOf(n, start + maxEdgeLen)

            for (end in (start + 1)..maxEnd) {
                // Never build an edge across a manual break / tone anchor:
                // segmentation the user asked for wins over the language model.
                if (parsed.crossesHardBreak(start, end)) continue
                val subHits = if (exactMode) {
                    val subPhon = parsed.phoneticString.substring(start, end)
                    lookup.queryByBaseReading(subPhon, EDGE_QUERY_LIMIT)
                } else {
                    val subCode = parsed.digitString.substring(start, end)
                    lookup.queryByGridCode(subCode, EDGE_QUERY_LIMIT)
                }
                if (subHits.isEmpty()) continue

                var matchedForSpan = 0
                for (hit in subHits) {
                    val entry = entryBuilder(hit, parsed.layout) ?: continue
                    if (!parsed.matchesEntryAt(entry, start, end)) continue

                    val wordLenBonus = if (entry.syllables.size >= 2) {
                        entry.syllables.size * MULTI_CHAR_BONUS
                    } else {
                        0.0
                    }
                    val unigramBoost = if (userFreqStore.hasUnigrams) {
                        userFreqStore.getUnigramCount(entry.word, entry.zhuyin) * USER_UNIGRAM_SCORE
                    } else {
                        0.0
                    }
                    val nodeScore = entry.logBaseProb + wordLenBonus + unigramBoost

                    val target = dp[end]
                    for (prev in states) {
                        val prevWord = prev.segments.lastOrNull()?.word ?: previousCommittedWord
                        val bigramBoost = if (!prevWord.isNullOrEmpty() && userFreqStore.hasBigrams) {
                            userFreqStore.getBigramCount(prevWord, entry.word) * USER_BIGRAM_SCORE
                        } else {
                            0.0
                        }
                        target.add(BeamState(prev.segments + entry, prev.score + nodeScore + bigramBoost))
                    }
                    matchedForSpan++
                    if (matchedForSpan >= MAX_ENTRIES_PER_EDGE) break
                }
            }

            // Prune reachable forward states at each step to bound runtime and memory
            val pruneEnd = minOf(n, start + maxEdgeLen)
            for (pos in (start + 1)..pruneEnd) {
                val list = dp[pos]
                if (list.size > beamSize) {
                    list.sortByDescending { it.score }
                    while (list.size > beamSize) list.removeAt(list.lastIndex)
                }
            }
        }

        val finals = dp[n]
        if (finals.isEmpty()) return emptyList()
        finals.sortByDescending { it.score }

        val out = ArrayList<DecodedSentence>(minOf(finals.size, beamSize))
        for (state in finals) {
            if (state.segments.isEmpty()) continue
            val segs = state.segments
            val combinedWord = buildString { for (s in segs) append(s.word) }
            val combinedZhuyin = buildString { for (s in segs) append(s.zhuyin) }
            val combinedPhonetic = buildString { for (s in segs) append(s.phoneticOnly) }
            val combinedT9 = buildString { for (s in segs) append(s.t9Key) }
            val combinedInitials = buildString { for (s in segs) append(s.initialsKey) }
            val combinedSyls = segs.flatMap { it.syllables }
            val combined = DictEntry(
                word = combinedWord,
                zhuyin = combinedZhuyin,
                phoneticOnly = combinedPhonetic,
                t9Key = combinedT9,
                initialsKey = combinedInitials,
                syllables = combinedSyls,
                lastTone = segs.last().lastTone,
                baseFreq = segs.minOf { it.baseFreq }
            )
            out.add(DecodedSentence(segs, combined, state.score))
        }
        return out
    }

    companion object {
        private const val DEFAULT_BEAM_SIZE = 5
        private const val MAX_EDGE_LEN = 12
        private const val MAX_DECODE_LEN = 30
        private const val EDGE_QUERY_LIMIT = 12
        private const val MAX_ENTRIES_PER_EDGE = 4
        private const val MULTI_CHAR_BONUS = 3.8
        private const val USER_UNIGRAM_SCORE = 8.0
        private const val USER_BIGRAM_SCORE = 12.0
    }
}
