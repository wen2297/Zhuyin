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
    val hasExactSymbolConstraint: Boolean,
    val hasSoftNeighbors: Boolean = false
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
        return matchesToneAnchorsOnly(entry, start, end)
    }

    /**
     * Validates that [entry]'s length matches `[start, end)` and every syllable
     * boundary respects any explicit [toneAnchors], without requiring literal
     * primary symbol equality (used by 41-key spatial soft-key decoding).
     */
    fun matchesToneAnchorsOnly(entry: DictEntry, start: Int, end: Int): Boolean {
        if (end - start != entry.phoneticOnly.length) return false
        var cursor = start
        for (syl in entry.syllables) {
            val nextCursor = cursor + syl.phonetic.length
            // A tone anchor must never fall strictly inside a single syllable
            if (crossesHardBreak(cursor, nextCursor)) return false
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
            var hasSoftNeighbors = false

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
                        if (tok.hasSoftNeighbor) hasSoftNeighbors = true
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
                hasExactSymbolConstraint = hasExact,
                hasSoftNeighbors = hasSoftNeighbors
            )
        }
    }
}

data class DecodedSentence(
    val segments: List<DictEntry>,
    val combinedEntry: DictEntry,
    val score: Double,
    val totalSpatialPenalty: Double = 0.0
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
        val score: Double,
        val spatialPenaltySum: Double = 0.0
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

    private data class WeightedReading(
        val baseReading: String,
        val spatialPenalty: Double
    )

    /**
     * 41-key Spatial Soft-Key Whole-Sentence Viterbi Decoder.
     *
     * Expands each syllable slot (1..3 Bopomofo symbols, <= 2^3 = 8 combinations)
     * into top-4 valid Mandarin syllables with accumulated spatial log-penalties,
     * builds bounded multi-syllable word edges (up to 4 syllables, top-4 readings
     * per span), batches all dictionary lookups into one query, and runs beam search
     * (beam width <= 12) where `totalScore = lmScore + sum(syllableSpatialPenalty)`.
     */
    fun decodeTopKSoft(
        parsed: ParsedInput,
        previousCommittedWord: String? = null,
        previousPreviousCommittedWord: String? = null,
        beamSize: Int = SOFT_BEAM_SIZE,
        maxEdgeLen: Int = MAX_EDGE_LEN,
        shouldContinue: () -> Boolean = { true }
    ): List<DecodedSentence> {
        val n = parsed.phoneticLength
        if (n < 2 || n > MAX_DECODE_LEN) return emptyList()
        val effectiveBeam = beamSize.coerceIn(1, MAX_SOFT_BEAM_SIZE)

        // 1. Expand each 1..3 symbol syllable slot to top-4 valid Mandarin syllables.
        val slotSyllables = Array(n) { Array<List<WeightedReading>>(4) { emptyList() } }
        for (start in 0 until n) {
            val maxSylLen = minOf(3, n - start)
            for (sylLen in 1..maxSylLen) {
                val sylEnd = start + sylLen
                if (parsed.crossesHardBreak(start, sylEnd)) continue
                slotSyllables[start][sylLen] = expandSyllableSlot(parsed, start, sylLen)
            }
        }

        // 2. Build bounded multi-syllable base_reading lattice per span (start, end).
        val spanReadings = Array<HashMap<Int, List<WeightedReading>>?>(n) { null }
        val allSpanCodes = LinkedHashSet<String>(n * 6)

        for (start in 0 until n) {
            if (!shouldContinue()) return emptyList()
            val maxSpanLen = minOf(maxEdgeLen, n - start)
            // offset -> (baseReading -> best spatialPenalty)
            val byOffset = Array<HashMap<String, Double>?>(maxSpanLen + 1) { null }
            var frontier = HashMap<Int, List<WeightedReading>>()

            // 1-syllable seeds
            for (sylLen in 1..minOf(3, maxSpanLen)) {
                val syls = slotSyllables[start][sylLen]
                if (syls.isEmpty()) continue
                val map = HashMap<String, Double>(syls.size * 2)
                for (w in syls) {
                    val prev = map[w.baseReading]
                    if (prev == null || w.spatialPenalty > prev) {
                        map[w.baseReading] = w.spatialPenalty
                    }
                }
                byOffset[sylLen] = map
                frontier[sylLen] = syls
            }

            // Extend up to MAX_SOFT_WORD_SYLLABLES syllables per dictionary word edge
            for (sylCount in 2..MAX_SOFT_WORD_SYLLABLES) {
                if (frontier.isEmpty()) break
                val nextFrontier = HashMap<Int, HashMap<String, Double>>()
                for ((offset, prefixReadings) in frontier) {
                    val pos = start + offset
                    if (pos >= n) continue
                    val rem = minOf(3, maxSpanLen - offset)
                    for (sylLen in 1..rem) {
                        val nextOffset = offset + sylLen
                        if (parsed.crossesManualBreak(start, start + nextOffset)) continue
                        val nextSyls = slotSyllables[pos][sylLen]
                        if (nextSyls.isEmpty()) continue
                        val target = nextFrontier.getOrPut(nextOffset) { HashMap() }
                        for (pr in prefixReadings) {
                            for (ns in nextSyls) {
                                val combinedPen = pr.spatialPenalty + ns.spatialPenalty
                                if (combinedPen < MAX_SPAN_SPATIAL_PENALTY) continue
                                val combinedStr = pr.baseReading + ns.baseReading
                                val prev = target[combinedStr]
                                if (prev == null || combinedPen > prev) {
                                    target[combinedStr] = combinedPen
                                }
                            }
                        }
                    }
                }
                val prunedNext = HashMap<Int, List<WeightedReading>>(nextFrontier.size)
                for ((off, map) in nextFrontier) {
                    val top = map.entries
                        .sortedByDescending { it.value }
                        .take(MAX_SOFT_READINGS_PER_SPAN)
                        .map { WeightedReading(it.key, it.value) }
                    if (top.isEmpty()) continue
                    prunedNext[off] = top
                    val dest = byOffset[off] ?: HashMap<String, Double>(top.size * 2).also { byOffset[off] = it }
                    for (w in top) {
                        val prev = dest[w.baseReading]
                        if (prev == null || w.spatialPenalty > prev) {
                            dest[w.baseReading] = w.spatialPenalty
                        }
                    }
                }
                frontier = prunedNext
            }

            var startMap: HashMap<Int, List<WeightedReading>>? = null
            for (off in 1..maxSpanLen) {
                val map = byOffset[off] ?: continue
                val top = map.entries
                    .sortedByDescending { it.value }
                    .take(MAX_SOFT_READINGS_PER_SPAN)
                    .map { WeightedReading(it.key, it.value) }
                if (top.isEmpty()) continue
                val end = start + off
                if (startMap == null) startMap = HashMap()
                startMap[end] = top
                for (w in top) {
                    allSpanCodes.add(w.baseReading)
                }
            }
            spanReadings[start] = startMap
        }

        if (allSpanCodes.isEmpty()) return emptyList()

        // 3. Single batched dictionary lookup across all soft-key spans.
        val prefetched = lookup.queryByBaseReadings(allSpanCodes, EDGE_QUERY_LIMIT)
        val neuralScoreCache = HashMap<String, HashMap<String, Double>>()
        val bigramScoreCache = HashMap<String, HashMap<String, Double>>()

        val dp = Array<MutableList<BeamState>>(n + 1) { ArrayList(effectiveBeam) }
        dp[0].add(BeamState(null, null, 0, 0.0, 0.0))

        // 4. Viterbi beam search combining LM score + spatial penalty.
        for (start in 0 until n) {
            if (!shouldContinue()) return emptyList()
            val states = dp[start]
            if (states.isEmpty()) continue
            if (states.size > effectiveBeam) {
                states.sortByDescending { it.score }
                while (states.size > effectiveBeam) states.removeAt(states.lastIndex)
            }
            val edgesFromStart = spanReadings[start] ?: continue

            for ((end, weightedReadings) in edgesFromStart) {
                val target = dp[end]
                for (wr in weightedReadings) {
                    val subHits = prefetched[wr.baseReading] ?: continue
                    var matchedForReading = 0
                    for (hit in subHits) {
                        val entry = entryBuilder(hit, parsed.layout) ?: continue
                        if (!parsed.matchesToneAnchorsOnly(entry, start, end)) continue

                        val wordLenBonus = if (entry.syllables.size >= 2) {
                            entry.syllables.size * MULTI_CHAR_BONUS
                        } else {
                            0.0
                        }
                        val unigramBoost = if (userFreqStore.hasUnigrams) {
                            (userFreqStore.personalUnigramScore(entry.word, entry.zhuyin) *
                                USER_UNIGRAM_SCORE).coerceAtMost(PERSONAL_SCORE_CAP)
                        } else {
                            0.0
                        }
                        val nodeScore = entry.logBaseProb + wordLenBonus + wr.spatialPenalty

                        for (prev in states) {
                            val prevWord = prev.entry?.word ?: previousCommittedWord
                            val prev2Word = when {
                                prev.depth >= 2 -> prev.parent?.entry?.word
                                prev.depth == 1 -> previousCommittedWord
                                else -> previousPreviousCommittedWord
                            }
                            var bigramBoost = 0.0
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
                                BeamState(
                                    entry = entry,
                                    parent = prev,
                                    depth = prev.depth + 1,
                                    score = prev.score + nodeScore + bigramBoost,
                                    spatialPenaltySum = prev.spatialPenaltySum + wr.spatialPenalty
                                )
                            )
                        }
                        matchedForReading++
                        if (matchedForReading >= MAX_ENTRIES_PER_EDGE) break
                    }
                }
            }

            val pruneEnd = minOf(n, start + maxEdgeLen)
            for (pos in (start + 1)..pruneEnd) {
                val list = dp[pos]
                if (list.size > effectiveBeam * 4) {
                    list.sortByDescending { it.score }
                    while (list.size > effectiveBeam) list.removeAt(list.lastIndex)
                }
            }
        }

        val finals = dp[n]
        if (finals.isEmpty()) return emptyList()
        finals.sortByDescending { it.score }

        val out = ArrayList<DecodedSentence>(minOf(finals.size, effectiveBeam))
        val seenWords = HashSet<String>(effectiveBeam * 2)
        for (state in finals) {
            if (state.depth == 0) continue
            val segs = state.segments()
            val combinedWord = buildString { for (s in segs) append(s.word) }
            if (!seenWords.add(combinedWord)) continue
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
            out.add(DecodedSentence(segs, combined, state.score, state.spatialPenaltySum))
            if (out.size >= effectiveBeam) break
        }
        return out
    }

    private fun expandSyllableSlot(
        parsed: ParsedInput,
        start: Int,
        sylLen: Int
    ): List<WeightedReading> {
        // Each slot has 1..3 tokens, each with at most 2 alternatives (max 2^3 = 8 combos).
        val alts = Array<List<WeightedSymbol>>(sylLen) { idx ->
            val tok = parsed.phoneticTokens[start + idx]
            if (tok is InputToken.ExactSymbol) {
                if (tok.hasSoftNeighbor) tok.alternatives.take(2)
                else listOf(WeightedSymbol(tok.symbol, 0.0))
            } else {
                emptyList()
            }
        }
        if (alts.any { it.isEmpty() }) return emptyList()

        val bestBySyl = HashMap<String, Double>(8)
        when (sylLen) {
            1 -> {
                for (a0 in alts[0]) {
                    val s = a0.symbol.toString()
                    if (s in ValidSyllables.ALL) {
                        val prev = bestBySyl[s]
                        if (prev == null || a0.spatialPenalty > prev) bestBySyl[s] = a0.spatialPenalty
                    }
                }
            }
            2 -> {
                val buf = CharArray(2)
                for (a0 in alts[0]) {
                    buf[0] = a0.symbol
                    for (a1 in alts[1]) {
                        buf[1] = a1.symbol
                        val s = String(buf)
                        if (s in ValidSyllables.ALL) {
                            val pen = a0.spatialPenalty + a1.spatialPenalty
                            val prev = bestBySyl[s]
                            if (prev == null || pen > prev) bestBySyl[s] = pen
                        }
                    }
                }
            }
            3 -> {
                val buf = CharArray(3)
                for (a0 in alts[0]) {
                    buf[0] = a0.symbol
                    for (a1 in alts[1]) {
                        buf[1] = a1.symbol
                        for (a2 in alts[2]) {
                            buf[2] = a2.symbol
                            val s = String(buf)
                            if (s in ValidSyllables.ALL) {
                                val pen = a0.spatialPenalty + a1.spatialPenalty + a2.spatialPenalty
                                val prev = bestBySyl[s]
                                if (prev == null || pen > prev) bestBySyl[s] = pen
                            }
                        }
                    }
                }
            }
        }
        if (bestBySyl.isEmpty()) return emptyList()
        return bestBySyl.entries
            .sortedByDescending { it.value }
            .take(MAX_SYLLABLES_PER_SLOT)
            .map { WeightedReading(it.key, it.value) }
    }

    companion object {
        // Benchmarked on eval/sentences.txt (481) + eval/sentences_v2.txt (first 800):
        // b=5, m=4, nw=0.3 -> s1=62.6%, v2=30.9%
        // b=8, m=6, nw=0.5 -> s1=64.2%, v2=32.3%
        private const val DEFAULT_BEAM_SIZE = 8
        private const val SOFT_BEAM_SIZE = 10
        private const val MAX_SOFT_BEAM_SIZE = 12
        private const val MAX_SYLLABLES_PER_SLOT = 4
        private const val MAX_SOFT_READINGS_PER_SPAN = 4
        private const val MAX_SOFT_WORD_SYLLABLES = 4
        private const val MAX_SPAN_SPATIAL_PENALTY = -8.0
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
