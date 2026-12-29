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

    /**
     * True when [entry] is a longer word whose reading starts with
     * everything typed so far (prefix completion / incremental
     * prediction). Typed symbols must match the entry's leading symbols;
     * tone anchors at syllable boundaries inside the typed span must
     * match that syllable's tone.
     */
    fun matchesEntryPrefix(entry: DictEntry): Boolean {
        if (entry.phoneticOnly.length <= phoneticLength) return false
        for (i in 0 until phoneticLength) {
            if (!phoneticTokens[i].matchesSymbol(entry.phoneticOnly[i], layout)) {
                return false
            }
        }
        var cursor = 0
        for (syl in entry.syllables) {
            val nextCursor = cursor + syl.phonetic.length
            if (nextCursor > phoneticLength) break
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
    // Parent-pointer chain instead of copying the whole segment list on
    // every transition: a burst decode creates hundreds of states, and
    // list copies were pure GC pressure. Segments are materialized only
    // for the final top-K.
    private class BeamState(
        val entry: DictEntry?,
        val parent: BeamState?,
        val depth: Int,
        val score: Double
    ) {
        fun segments(): List<DictEntry> {
            val out = ArrayList<DictEntry>(depth)
            var cur: BeamState? = this
            while (cur != null) {
                cur.entry?.let { out.add(it) }
                cur = cur.parent
            }
            out.reverse()
            return out
        }
    }

    fun decodeTopK(
        parsed: ParsedInput,
        previousCommittedWord: String? = null,
        previousPreviousCommittedWord: String? = null,
        exactMode: Boolean = false,
        beamSize: Int = DEFAULT_BEAM_SIZE,
        maxEdgeLen: Int = MAX_EDGE_LEN,
        shouldContinue: () -> Boolean = { true }
    ): List<DecodedSentence> {
        val n = parsed.phoneticLength
        if (n < 2 || n > MAX_DECODE_LEN) return emptyList()

        val dp = Array<MutableList<BeamState>>(n + 1) { ArrayList(beamSize) }
        dp[0].add(BeamState(null, null, 0, 0.0))

        // Prefetch every span's hits in one batch query instead of up to
        // n*maxEdgeLen individual SQL round-trips per keystroke.
        // Dedupe span codes: repeated syllables in a burst produce the
        // same span string many times; each duplicate was a wasted
        // UNION branch / cache probe in the batch query.
        val spanCodes = LinkedHashSet<String>(n * 4)
        for (start in 0 until n) {
            for (end in (start + 1)..minOf(n, start + maxEdgeLen)) {
                if (parsed.crossesHardBreak(start, end)) continue
                spanCodes.add(
                    if (exactMode) parsed.phoneticString.substring(start, end)
                    else parsed.digitString.substring(start, end)
                )
            }
        }
        // 41-key spans batch too: per-span queryByBaseReading was up to
        // ~78 cursor round-trips on a long exact-symbol burst.
        val prefetched: Map<String, List<DictHit>> = if (exactMode) {
            lookup.queryByBaseReadings(spanCodes, EDGE_QUERY_LIMIT)
        } else {
            lookup.queryByGridCodes(spanCodes, EDGE_QUERY_LIMIT)
        }
        val neuralScoreCache = HashMap<String, HashMap<String, Double>>()
        val bigramScoreCache = HashMap<String, HashMap<String, Double>>()

        for (start in 0 until n) {
            // Rapid typing: a stale decode aborts between positions
            // instead of finishing work whose result will be discarded.
            if (!shouldContinue()) return emptyList()
            val states = dp[start]
            if (states.isEmpty()) continue
            if (states.size > beamSize) {
                states.sortByDescending { it.score }
                while (states.size > beamSize) states.removeAt(states.lastIndex)
            }
            val maxEnd = minOf(n, start + maxEdgeLen)

            for (end in (start + 1)..maxEnd) {
                // Never build an edge across a manual break / tone anchor:
                // segmentation the user asked for wins over the language model.
                if (parsed.crossesHardBreak(start, end)) continue
                val spanKey = if (exactMode) {
                    parsed.phoneticString.substring(start, end)
                } else {
                    parsed.digitString.substring(start, end)
                }
                val subHits = prefetched[spanKey] ?: emptyList()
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
                    // Log-scaled learning: first selections matter most,
                    // repeated selection saturates instead of dominating.
                    val unigramBoost = if (userFreqStore.hasUnigrams) {
                        (userFreqStore.personalUnigramScore(entry.word, entry.zhuyin) *
                            USER_UNIGRAM_SCORE).coerceAtMost(PERSONAL_SCORE_CAP)
                    } else {
                        0.0
                    }
                    val nodeScore = entry.logBaseProb + wordLenBonus

                    val target = dp[end]
                    for (prev in states) {
                        val prevWord = prev.entry?.word ?: previousCommittedWord
                        // Word before prevWord, for personal trigram context:
                        // inside the decode it is the second-last segment,
                        // at the boundary it is the committed context.
                        val prev2Word = when {
                            prev.depth >= 2 -> prev.parent?.entry?.word
                            prev.depth == 1 -> previousCommittedWord
                            else -> previousPreviousCommittedWord
                        }
                        var bigramBoost = 0.0
                        // Total personal influence per transition is
                        // capped as a whole: uni+bi+tri each capped at
                        // 6.0 let learned junk add up to +18 log units
                        // and wash out common words （輸入 -> 路在也）.
                        var personalBoost = unigramBoost
                        if (!prevWord.isNullOrEmpty()) {
                            if (userFreqStore.hasBigrams) {
                                personalBoost += (userFreqStore.personalBigramScore(
                                    prevWord, entry.word
                                ) * USER_BIGRAM_SCORE).coerceAtMost(PERSONAL_SCORE_CAP)
                            }
                            if (!prev2Word.isNullOrEmpty() && userFreqStore.hasTrigrams) {
                                personalBoost += (userFreqStore.personalTrigramScore(
                                    prev2Word, prevWord, entry.word
                                ) * USER_TRIGRAM_SCORE).coerceAtMost(PERSONAL_SCORE_CAP)
                            }
                            bigramBoost += personalBoost.coerceAtMost(PERSONAL_TOTAL_CAP)
                            // Guardrails: corpus/model terms are clamped so
                            // big-data statistics rerank plausible segments
                            // without washing out common-word readings.
                            // Corpus lookup is an in-memory index probe now
                            // (no SQL, no key-string allocation per
                            // transition); only the neural dot product is
                            // cached, keyed without building a pair string.
                            // Total corpus+neural transition boost is
                            // capped as a whole: PMI (<=4) + neural
                            // (<=1.5) could add +5.5 log and let a rare
                            // word （遮陽 471) outrank an everyday word
                            // （這樣 82k, log-freq gap 5.2).
                            val corpusNeural = (
                                bigramScoreCache
                                    .getOrPut(prevWord) { HashMap() }
                                    .getOrPut(entry.word) {
                                        lookup.bigramScore(prevWord, entry.word)
                                    }.coerceIn(0.0, CORPUS_PMI_CLAMP) *
                                    CORPUS_BIGRAM_WEIGHT +
                                neuralScoreCache
                                    .getOrPut(prevWord) { HashMap() }
                                    .getOrPut(entry.word) {
                                        lookup.neuralScore(prevWord, entry.word)
                                    }.coerceIn(-NEURAL_SCORE_CLAMP, NEURAL_SCORE_CLAMP) *
                                    NEURAL_WEIGHT
                                ).coerceAtMost(CORPUS_NEURAL_TOTAL_CAP)
                            bigramBoost += corpusNeural
                        } else {
                            bigramBoost += unigramBoost.coerceAtMost(PERSONAL_TOTAL_CAP)
                        }
                        target.add(
                            BeamState(entry, prev, prev.depth + 1, prev.score + nodeScore + bigramBoost)
                        )
                    }
                    matchedForSpan++
                    if (matchedForSpan >= MAX_ENTRIES_PER_EDGE) break
                }
            }

            // Bound forward lists without re-sorting every position on
            // every step (viterbi tail): only trim lists that grew
            // well past the beam; each position is pruned to beamSize
            // once, when it becomes the current start.
            val pruneEnd = minOf(n, start + maxEdgeLen)
            for (pos in (start + 1)..pruneEnd) {
                val list = dp[pos]
                if (list.size > beamSize * 4) {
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
            if (state.depth == 0) continue
            val segs = state.segments()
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
        // Benchmarked on eval/sentences.txt (481) + eval/sentences_v2.txt (first 800):
        // b=5, m=4, nw=0.3 -> s1=62.6%, v2=30.9%
        // b=8, m=6, nw=0.5 -> s1=64.2%, v2=32.3%
        private const val DEFAULT_BEAM_SIZE = 8
        private const val MAX_EDGE_LEN = 12
        private const val MAX_DECODE_LEN = 30
        private const val EDGE_QUERY_LIMIT = 12
        private const val MAX_ENTRIES_PER_EDGE = 6
        // Tuned on eval/sentences.txt (481 sentences, scripts/eval_decoder.py):
        // bonus 3.8 -> top1 22.0%, bonus 0.0 -> 47.2%. The log-probability
        // sum already prefers fewer, longer segments; an extra per-syllable
        // bonus double-counts and lets long phrases swamp correct splits.
        private const val MULTI_CHAR_BONUS = 0.0
        private const val USER_UNIGRAM_SCORE = 2.0
        private const val USER_BIGRAM_SCORE = 2.5
        // Personal trigram: only fires on the user's own repeated word
        // triples, so it can outweigh the generic bigram terms.
        private const val USER_TRIGRAM_SCORE = 3.0
        // Corpus bigram weight: eval-neutral at 0.5, harmful at >=2.
        // Tuned on eval/sentences.txt with libchewing chewing_v4 corpus bigrams:
        // bw=1.0 -> 57.6% top-1 (bw=0.5 -> 54.9%, bw=1.5 -> 52.4%).
        private const val CORPUS_BIGRAM_WEIGHT = 1.0
        // On-device neural embedding model (see NeuralModel): raised from 0.3
        // to 0.5 alongside beam=8 / per_edge=6 after sweep on both eval sets.
        private const val NEURAL_WEIGHT = 0.5
        private const val CORPUS_PMI_CLAMP = 4.0
        private const val NEURAL_SCORE_CLAMP = 3.0
        private const val PERSONAL_SCORE_CAP = 6.0
        private const val PERSONAL_TOTAL_CAP = 4.0
        private const val CORPUS_NEURAL_TOTAL_CAP = 3.0
    }
}
