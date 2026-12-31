package com.zhuyin9grid.ime

/**
 * Unified, calibrated natural log-probability scale shared across all dictionary
 * entries and DAG-DP scoring.
 *
 * Every entry's base score lives in `[-12.0, -0.5]`, so:
 * - Anomalous single-char frequency spikes (e.g. `處=180k`) are capped and cannot
 *   hijack multi-character phrases.
 * - Multi-character everyday phrases naturally beat disconnected single characters
 *   in DAG-DP path sum (paying 1 logProb instead of 2+ separate logProbs), without
 *   arbitrary linear `MULTI_CHAR_BONUS` hacks.
 * - User node overrides (`0.0`) strictly beat every unoverridden negative logProb.
 */
object UnifiedLogProb {
    const val NORMALIZATION_DENOM: Double = 50_000_000.0
    const val MIN_LOG_PROB: Double = -12.0
    const val MAX_LOG_PROB: Double = -0.5
    const val SINGLE_CHAR_FREQ_CAP: Int = 120_000
    const val MULTI_CHAR_FREQ_CAP: Int = 2_000_000
    const val OVERRIDE_SCORE: Double = 0.0
    const val DEMOTION_PENALTY: Double = 6.5

    fun calibrate(baseFreq: Int, charLength: Int): Double {
        val cap = if (charLength <= 1) SINGLE_CHAR_FREQ_CAP else MULTI_CHAR_FREQ_CAP
        val clamped = baseFreq.coerceIn(0, cap).toDouble()
        val raw = kotlin.math.ln((clamped + 1.0) / NORMALIZATION_DENOM)
        return raw.coerceIn(MIN_LOG_PROB, MAX_LOG_PROB)
    }
}

/**
 * User-locked DAG node override for in-place composing tap-to-edit ("組字列點字就地改").
 * Covers phonetic span `[startPos, endPos)` (syllable/char index [charIndex] spanning [spanChars]).
 */
data class NodeOverride(
    val startPos: Int,
    val endPos: Int,
    val word: String,
    val zhuyin: String,
    val charIndex: Int,
    val spanChars: Int,
    val entry: DictEntry? = null
)

/**
 * McBopomofo / Gramambular2-inspired DAG-DP sentence decoder.
 *
 * Operates over phonetic indices `0..N` for BOTH 9-grid and 41-key modes (including
 * 41-key spatial soft-key weighted alternatives), combining:
 * - Calibrated unified log-probabilities ([UnifiedLogProb])
 * - Optional per-syllable spatial penalties (`0.0` for exact taps)
 * - In-place [NodeOverride] locking (`OVERRIDE_SCORE = 0.0`, suppressing partial overlaps)
 * - Left-context anchors at `start == 0` ([LeftContext])
 * - Bounded corpus bigram PMI, on-device neural score, and personal habit boosts
 * - Local user word demotion penalty (`-6.5` log units)
 *
 * Returns Top-K distinct full-sentence paths while keeping all dictionary lookups
 * batched into a single `DictLookup` call (< 3ms typical mobile latency).
 */
class DagGridDecoder(
    private val lookup: DictLookup,
    private val userFreqStore: UserFrequencyStore,
    private val entryBuilder: (DictHit, ZhuyinLayoutPreset) -> DictEntry?
) {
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

    private data class WeightedReading(
        val baseReading: String,
        val spatialPenalty: Double
    )

    fun decodeTopK(
        parsed: ParsedInput,
        previousCommittedWord: String? = null,
        previousPreviousCommittedWord: String? = null,
        prevContext: String = "",
        exactMode: Boolean = false,
        softKeyMode: Boolean = false,
        overrides: Map<Int, NodeOverride> = emptyMap(),
        beamSize: Int = DEFAULT_BEAM_SIZE,
        maxEdgeLen: Int = MAX_EDGE_LEN,
        shouldContinue: () -> Boolean = { true }
    ): List<DecodedSentence> {
        val n = parsed.phoneticLength
        if (n < 2 || n > MAX_DECODE_LEN) return emptyList()
        val effectiveBeam = beamSize.coerceIn(1, MAX_BEAM_SIZE)

        val activeOverrides = if (overrides.isEmpty()) {
            emptyList()
        } else {
            overrides.values.filter { it.startPos >= 0 && it.endPos <= n && it.startPos < it.endPos }
        }
        val overrideBySpan = if (activeOverrides.isEmpty()) {
            emptyMap()
        } else {
            activeOverrides.associateBy { it.startPos to it.endPos }
        }

        // 1. Build edge reading table and batch-fetch dictionary hits in ONE query.
        // 41-key mode uses deterministic greedy longest-valid-syllable segmentation
        // (Tier 1) so valid 2-/3-symbol syllables like ㄕㄨㄣ/ㄓㄨㄤ/ㄔㄨㄢ/ㄕㄨㄤ/ㄓㄨㄢ
        // are NEVER split mid-syllable when no tone/space delimiter was typed.
        val softSpanReadings: Array<HashMap<Int, List<WeightedReading>>?>?
        val prefetched: Map<String, List<DictHit>>
        val deterministicBoundaries: BooleanArray?

        val greedySpans = if (exactMode) {
            ValidSyllables.segmentGreedyLongest(parsed.phoneticString) { s, e ->
                parsed.crossesHardBreak(s, e)
            }
        } else {
            null
        }
        val needsOutOfOrder = exactMode && (
            greedySpans == null ||
                ValidSyllables.hasMergeableOutOfOrderSpan(greedySpans) { s, e ->
                    parsed.crossesHardBreak(s, e)
                }
            )
        if ((softKeyMode || needsOutOfOrder) && exactMode) {
            deterministicBoundaries = null
            softSpanReadings = buildSoftSpanReadings(
                parsed = parsed,
                n = n,
                maxEdgeLen = maxEdgeLen,
                allowSoftNeighbors = softKeyMode,
                allowOutOfOrder = needsOutOfOrder,
                deterministicSpans = greedySpans,
                shouldContinue = shouldContinue
            ) ?: return emptyList()
            val allSpanCodes = LinkedHashSet<String>(n * 6)
            for (start in 0 until n) {
                val map = softSpanReadings[start] ?: continue
                for ((end, readings) in map) {
                    if (conflictsWithOverride(start, end, activeOverrides)) continue
                    for (wr in readings) allSpanCodes.add(wr.baseReading)
                }
            }
            if (allSpanCodes.isEmpty() && activeOverrides.isEmpty()) return emptyList()
            prefetched = if (allSpanCodes.isEmpty()) {
                emptyMap()
            } else {
                lookup.queryByBaseReadings(allSpanCodes, EDGE_QUERY_LIMIT)
            }
        } else {
            softSpanReadings = null
            deterministicBoundaries = if (greedySpans != null) {
                BooleanArray(n + 1).apply {
                    this[0] = true
                    for (sp in greedySpans) this[sp.end] = true
                }
            } else {
                null
            }
            val spanCodes = LinkedHashSet<String>(n * 4)
            val toneAnchoredSpanCodes = if (!exactMode && parsed.hasAnyBreak) {
                LinkedHashSet<String>(n * 2)
            } else {
                null
            }
            for (start in 0 until n) {
                if (deterministicBoundaries != null && !deterministicBoundaries[start]) continue
                for (end in (start + 1)..minOf(n, start + maxEdgeLen)) {
                    if (deterministicBoundaries != null && !deterministicBoundaries[end]) continue
                    if (exactMode) {
                        if (parsed.crossesManualBreak(start, end)) continue
                    } else {
                        if (parsed.crossesHardBreak(start, end)) continue
                    }
                    if (conflictsWithOverride(start, end, activeOverrides)) continue
                    val code = if (exactMode) parsed.phoneticString.substring(start, end)
                    else parsed.digitString.substring(start, end)
                    val endAnchor = if (toneAnchoredSpanCodes != null) {
                        parsed.toneAnchors.getOrNull(end)
                    } else {
                        null
                    }
                    if (toneAnchoredSpanCodes != null && endAnchor != null && endAnchor != ZhuyinTone.ANY) {
                        toneAnchoredSpanCodes.add(code)
                    } else {
                        spanCodes.add(code)
                    }
                }
            }
            if (toneAnchoredSpanCodes != null && toneAnchoredSpanCodes.isNotEmpty()) {
                spanCodes.removeAll(toneAnchoredSpanCodes)
            }
            prefetched = if (spanCodes.isEmpty() && (toneAnchoredSpanCodes == null || toneAnchoredSpanCodes.isEmpty())) {
                emptyMap()
            } else if (exactMode) {
                lookup.queryByBaseReadings(spanCodes, EDGE_QUERY_LIMIT)
            } else if (toneAnchoredSpanCodes == null || toneAnchoredSpanCodes.isEmpty()) {
                lookup.queryByGridCodes(spanCodes, EDGE_QUERY_LIMIT)
            } else {
                val merged = HashMap<String, List<DictHit>>(
                    spanCodes.size + toneAnchoredSpanCodes.size
                )
                if (spanCodes.isNotEmpty()) {
                    merged.putAll(lookup.queryByGridCodes(spanCodes, EDGE_QUERY_LIMIT))
                }
                merged.putAll(
                    lookup.queryByGridCodes(toneAnchoredSpanCodes, TONE_ANCHOR_EDGE_QUERY_LIMIT)
                )
                merged
            }
        }

        val leftAnchors = LeftContext.anchors(prevContext, previousCommittedWord)
        val hasDemotions = userFreqStore.hasDemotions
        val neuralScoreCache = HashMap<String, HashMap<String, Double>>()
        val bigramScoreCache = HashMap<String, HashMap<String, Double>>()

        val dp = Array<MutableList<BeamState>>(n + 1) { ArrayList(effectiveBeam) }
        dp[0].add(BeamState(null, null, 0, 0.0, 0.0))

        fun transitionScore(
            prev: BeamState,
            entry: DictEntry,
            nodeScore: Double,
            unigramBoost: Double,
            isDemoted: Boolean
        ): Double {
            val prevWord = prev.entry?.word ?: previousCommittedWord
            val prev2Word = when {
                prev.depth >= 2 -> prev.parent?.entry?.word
                prev.depth == 1 -> previousCommittedWord
                else -> previousPreviousCommittedWord
            }
            var transitionBoost = 0.0
            if (prev.depth == 0) {
                if (leftAnchors.isNotEmpty()) {
                    var personalBoost = if (isDemoted) 0.0 else unigramBoost
                    if (!isDemoted && userFreqStore.hasBigrams) {
                        personalBoost += leftAnchors.maxOf { anchor ->
                            (userFreqStore.personalBigramScore(anchor, entry.word) *
                                USER_BIGRAM_SCORE).coerceAtMost(PERSONAL_SCORE_CAP)
                        }
                    }
                    if (!isDemoted && userFreqStore.hasTrigrams) {
                        var bestTri = 0.0
                        if (!previousCommittedWord.isNullOrEmpty() && !prev2Word.isNullOrEmpty()) {
                            bestTri = userFreqStore.personalTrigramScore(
                                prev2Word, previousCommittedWord, entry.word
                            )
                        }
                        if (bestTri == 0.0 && prevContext.length >= 2) {
                            bestTri = personalTrigramFromLeftContext(prevContext, entry.word)
                        }
                        if (bestTri > 0.0) {
                            personalBoost += (bestTri * USER_TRIGRAM_SCORE).coerceAtMost(PERSONAL_SCORE_CAP)
                        }
                    }
                    transitionBoost += personalBoost.coerceAtMost(PERSONAL_TOTAL_CAP)
                    val corpusTrigram = maxOf(
                        CorpusTrigramIndex.score(prev2Word, previousCommittedWord, entry.word),
                        CorpusTrigramIndex.scoreFromLeftContext(prevContext, entry.word)
                    )
                    val corpusNeural = if (corpusTrigram > 0.0) {
                        val neuralPart = leftAnchors.maxOf { anchor ->
                            neuralOnlyScore(anchor, entry.word, neuralScoreCache)
                        }
                        (corpusTrigram * CORPUS_TRIGRAM_WEIGHT + neuralPart)
                            .coerceAtMost(CORPUS_NEURAL_TOTAL_CAP)
                    } else {
                        leftAnchors.maxOf { anchor ->
                            corpusNeuralScore(anchor, entry.word, bigramScoreCache, neuralScoreCache)
                        }
                    }
                    transitionBoost += corpusNeural
                } else if (!isDemoted) {
                    transitionBoost += unigramBoost.coerceAtMost(PERSONAL_TOTAL_CAP)
                }
            } else if (!prevWord.isNullOrEmpty()) {
                var personalBoost = if (isDemoted) 0.0 else unigramBoost
                if (!isDemoted && userFreqStore.hasBigrams) {
                    personalBoost += (userFreqStore.personalBigramScore(
                        prevWord, entry.word
                    ) * USER_BIGRAM_SCORE).coerceAtMost(PERSONAL_SCORE_CAP)
                }
                if (!isDemoted && !prev2Word.isNullOrEmpty() && userFreqStore.hasTrigrams) {
                    personalBoost += (userFreqStore.personalTrigramScore(
                        prev2Word, prevWord, entry.word
                    ) * USER_TRIGRAM_SCORE).coerceAtMost(PERSONAL_SCORE_CAP)
                }
                transitionBoost += personalBoost.coerceAtMost(PERSONAL_TOTAL_CAP)
                transitionBoost += corpusTransitionScore(
                    prev2Word = prev2Word,
                    prevWord = prevWord,
                    word = entry.word,
                    bigramScoreCache = bigramScoreCache,
                    neuralScoreCache = neuralScoreCache
                )
            } else if (!isDemoted) {
                transitionBoost += unigramBoost.coerceAtMost(PERSONAL_TOTAL_CAP)
            }
            if (!isDemoted) {
                val twPrev = if (prev.depth == 0) leftAnchors.firstOrNull() ?: prevWord else prevWord
                transitionBoost += TaiwanContextScorer.transitionBonus(twPrev, entry.word)
            }
            return prev.score + nodeScore + transitionBoost
        }

        fun expandEdge(
            end: Int,
            entry: DictEntry,
            spatialPenalty: Double,
            isOverride: Boolean,
            states: List<BeamState>
        ) {
            val demotion = if (!isOverride && hasDemotions) {
                userFreqStore.demotionPenalty(entry.word)
            } else {
                0.0
            }
            val isDemoted = demotion > 0.0
            val unigramBoost = if (!isDemoted && !isOverride && userFreqStore.hasUnigrams) {
                (userFreqStore.personalUnigramScore(entry.word, entry.zhuyin) *
                    USER_UNIGRAM_SCORE).coerceAtMost(PERSONAL_SCORE_CAP)
            } else {
                0.0
            }
            val nodeScore = if (isOverride) {
                UnifiedLogProb.OVERRIDE_SCORE
            } else {
                entry.logBaseProb + spatialPenalty - demotion
            }
            val target = dp[end]
            for (prev in states) {
                val nextScore = transitionScore(prev, entry, nodeScore, unigramBoost, isDemoted)
                target.add(
                    BeamState(
                        entry = entry,
                        parent = prev,
                        depth = prev.depth + 1,
                        score = nextScore,
                        spatialPenaltySum = prev.spatialPenaltySum + spatialPenalty
                    )
                )
            }
        }

        // 2. Forward DP pass over 0..N
        for (start in 0 until n) {
            if (!shouldContinue()) return emptyList()
            val states = dp[start]
            if (states.isEmpty()) continue
            if (states.size > effectiveBeam) {
                states.sortByDescending { it.score }
                while (states.size > effectiveBeam) states.removeAt(states.lastIndex)
            }

            if (softSpanReadings != null) {
                val edgesFromStart = softSpanReadings[start]
                if (edgesFromStart != null) {
                    for ((end, weightedReadings) in edgesFromStart) {
                        if (conflictsWithOverride(start, end, activeOverrides)) continue
                        val locked = overrideBySpan[start to end]
                        if (locked != null) {
                            val overrideEntry = resolveOverrideEntry(locked, prefetched, weightedReadings, parsed)
                            if (overrideEntry != null) {
                                expandEdge(end, overrideEntry, 0.0, isOverride = true, states)
                            }
                            continue
                        }
                        for (wr in weightedReadings) {
                            val subHits = prefetched[wr.baseReading] ?: continue
                            var matched = 0
                            for (hit in subHits) {
                                val entry = entryBuilder(hit, parsed.layout) ?: continue
                                val toneMismatches = parsed.countToneAnchorMismatches(entry, start, end)
                                if (toneMismatches < 0) continue
                                val softTonePen = when {
                                    toneMismatches == 0 -> 0.0
                                    exactMode && n >= 4 && toneMismatches == 1 && entry.syllables.size >= 2 -> SOFT_TONE_PENALTY
                                    else -> continue
                                }
                                expandEdge(end, entry, wr.spatialPenalty + softTonePen, isOverride = false, states)
                                matched++
                                if (matched >= MAX_ENTRIES_PER_EDGE) break
                            }
                        }
                    }
                }
            } else {
                if (deterministicBoundaries != null && !deterministicBoundaries[start]) continue
                val maxEnd = minOf(n, start + maxEdgeLen)
                for (end in (start + 1)..maxEnd) {
                    if (deterministicBoundaries != null && !deterministicBoundaries[end]) continue
                    if (exactMode) {
                        if (parsed.crossesManualBreak(start, end)) continue
                    } else {
                        if (parsed.crossesHardBreak(start, end)) continue
                    }
                    if (conflictsWithOverride(start, end, activeOverrides)) continue
                    val spanKey = if (exactMode) {
                        parsed.phoneticString.substring(start, end)
                    } else {
                        parsed.digitString.substring(start, end)
                    }
                    val locked = overrideBySpan[start to end]
                    if (locked != null) {
                        val subHits = prefetched[spanKey].orEmpty()
                        val matchedHit = subHits.firstOrNull { hit ->
                            hit.word == locked.word &&
                                (locked.zhuyin.isEmpty() || hit.reading == locked.zhuyin)
                        } ?: subHits.firstOrNull { it.word == locked.word }
                        val overrideEntry = matchedHit?.let { entryBuilder(it, parsed.layout) }
                            ?: locked.entry
                        if (overrideEntry != null) {
                            expandEdge(end, overrideEntry, 0.0, isOverride = true, states)
                        }
                        continue
                    }

                    val subHits = prefetched[spanKey] ?: continue
                    var matched = 0
                    for (hit in subHits) {
                        val entry = entryBuilder(hit, parsed.layout) ?: continue
                        val softTonePen = if (parsed.matchesEntryAt(entry, start, end)) {
                            0.0
                        } else if (
                            exactMode && n >= 4 && entry.syllables.size >= 2 &&
                            parsed.matchesEntrySymbolsOnly(entry, start, end) &&
                            parsed.countToneAnchorMismatches(entry, start, end) == 1
                        ) {
                            SOFT_TONE_PENALTY
                        } else {
                            continue
                        }
                        expandEdge(end, entry, softTonePen, isOverride = false, states)
                        matched++
                        if (matched >= MAX_ENTRIES_PER_EDGE) break
                    }
                }
            }

            // Also guarantee any locked override starting at `start` whose span wasn't in softSpanReadings
            for (ov in activeOverrides) {
                if (ov.startPos != start) continue
                val target = dp[ov.endPos]
                val alreadyInjected = target.any { it.entry?.word == ov.word && it.parent in states }
                if (!alreadyInjected && ov.entry != null) {
                    expandEdge(ov.endPos, ov.entry, 0.0, isOverride = true, states)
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

        // Pure-Kotlin multi-word context-window reranking on Top-6 candidates (< 0.05ms, zero JNI)
        // Protected by TrustedDictNeuralGate: confident direct trusted-dict hits and
        // user-learned words are never flipped by neural scores; multi-word stitching /
        // near-ties require crossing the swap margin gate before replacing top-1.
        if (activeOverrides.isEmpty() && out.size >= 2 && leftAnchors.isNotEmpty()) {
            val origTop = out[0]
            val top1DirectSingle = origTop.segments.size == 1 && origTop.totalSpatialPenalty == 0.0
            val top1UserLearned = userFreqStore.hasUnigrams &&
                userFreqStore.personalUnigramScore(
                    origTop.combinedEntry.word, origTop.combinedEntry.zhuyin
                ) > 0.0
            val gateClosed = TrustedDictNeuralGate.shouldSuppressDagContextRerank(
                top1IsDirectSingleSegment = top1DirectSingle,
                top1HasZeroSpatialPenalty = origTop.totalSpatialPenalty == 0.0,
                top1StatScore = origTop.score,
                top2StatScore = out[1].score,
                top1UserLearned = top1UserLearned
            )
            if (!gateClosed) {
                val rerankCount = minOf(out.size, CONTEXT_WINDOW_RERANK_TOP_K)
                val contextTokens = buildContextWindowTokens(
                    prevContext, previousPreviousCommittedWord, previousCommittedWord
                )
                if (contextTokens.isNotEmpty()) {
                    val rerankedTop = ArrayList<DecodedSentence>(rerankCount)
                    var origTopBoosted = origTop.score
                    for (i in 0 until rerankCount) {
                        val cand = out[i]
                        val anyDemoted = hasDemotions &&
                            cand.segments.any { userFreqStore.demotionPenalty(it.word) > 0.0 }
                        val scored = if (anyDemoted) {
                            cand
                        } else {
                            val segWords = cand.segments.map { it.word }
                            val ctxBoost = lookup.neuralContextWindowScore(contextTokens, segWords) *
                                CONTEXT_WINDOW_WEIGHT
                            cand.copy(score = cand.score + ctxBoost)
                        }
                        if (i == 0) origTopBoosted = scored.score
                        rerankedTop.add(scored)
                    }
                    rerankedTop.sortByDescending { it.score }
                    val newTop = rerankedTop[0]
                    if (newTop.combinedEntry.word != origTop.combinedEntry.word &&
                        !TrustedDictNeuralGate.passesDagSwapMarginGate(newTop.score, origTopBoosted)
                    ) {
                        val origIdx = rerankedTop.indexOfFirst {
                            it.combinedEntry.word == origTop.combinedEntry.word
                        }
                        if (origIdx > 0) {
                            val preserved = rerankedTop.removeAt(origIdx)
                            rerankedTop.add(0, preserved)
                        }
                    }
                    for (i in 0 until rerankCount) {
                        out[i] = rerankedTop[i]
                    }
                }
            }
        }
        return out
    }

    private fun buildContextWindowTokens(
        prevContext: String,
        prev2Word: String?,
        prevWord: String?
    ): List<String> {
        val tokens = ArrayList<String>(5)
        if (!prev2Word.isNullOrEmpty()) tokens.add(prev2Word)
        if (!prevWord.isNullOrEmpty() && prevWord != prev2Word) tokens.add(prevWord)
        if (prevContext.isNotEmpty()) {
            val tail = if (prevContext.length > 5) prevContext.substring(prevContext.length - 5) else prevContext
            for (ch in tail) {
                val s = ch.toString()
                if (tokens.size >= 5) break
                if (s !in tokens) tokens.add(s)
            }
        }
        return tokens
    }

    private fun resolveOverrideEntry(
        locked: NodeOverride,
        prefetched: Map<String, List<DictHit>>,
        readings: List<WeightedReading>,
        parsed: ParsedInput
    ): DictEntry? {
        for (wr in readings) {
            val hits = prefetched[wr.baseReading] ?: continue
            val hit = hits.firstOrNull {
                it.word == locked.word && (locked.zhuyin.isEmpty() || it.reading == locked.zhuyin)
            } ?: hits.firstOrNull { it.word == locked.word }
            if (hit != null) {
                entryBuilder(hit, parsed.layout)?.let { return it }
            }
        }
        return locked.entry
    }

    /**
     * Suppresses any candidate edge `[start, end)` that partially overlaps a locked
     * override `[ov.startPos, ov.endPos)`. Exact match `(start == ov.startPos && end == ov.endPos)`
     * is allowed so the locked node itself can be emitted.
     */
    private fun conflictsWithOverride(
        start: Int,
        end: Int,
        overrides: List<NodeOverride>
    ): Boolean {
        if (overrides.isEmpty()) return false
        for (ov in overrides) {
            if (start == ov.startPos && end == ov.endPos) continue
            if (start < ov.endPos && end > ov.startPos) return true
        }
        return false
    }

    private fun neuralOnlyScore(
        prevWord: String,
        word: String,
        neuralScoreCache: HashMap<String, HashMap<String, Double>>
    ): Double = neuralScoreCache
        .getOrPut(prevWord) { HashMap() }
        .getOrPut(word) { lookup.neuralScore(prevWord, word) }
        .coerceIn(-NEURAL_SCORE_CLAMP, NEURAL_SCORE_CLAMP) * NEURAL_WEIGHT

    /**
     * Stupid-Backoff corpus transition score:
     * 1. Exact 3-gram match `(prev2Word, prevWord, word)` in [CorpusTrigramIndex]
     *    receives unbacked trigram weight.
     * 2. Otherwise gracefully backs off to `STUPID_BACKOFF_ALPHA * bigramScore(prevWord, word)`.
     */
    private fun corpusTransitionScore(
        prev2Word: String?,
        prevWord: String,
        word: String,
        bigramScoreCache: HashMap<String, HashMap<String, Double>>,
        neuralScoreCache: HashMap<String, HashMap<String, Double>>
    ): Double {
        val tri = CorpusTrigramIndex.score(prev2Word, prevWord, word)
        if (tri > 0.0) {
            return (tri * CORPUS_TRIGRAM_WEIGHT + neuralOnlyScore(prevWord, word, neuralScoreCache))
                .coerceAtMost(CORPUS_NEURAL_TOTAL_CAP)
        }
        return corpusNeuralScore(prevWord, word, bigramScoreCache, neuralScoreCache)
    }

    private fun corpusNeuralScore(
        prevWord: String,
        word: String,
        bigramScoreCache: HashMap<String, HashMap<String, Double>>,
        neuralScoreCache: HashMap<String, HashMap<String, Double>>
    ): Double = (
        bigramScoreCache
            .getOrPut(prevWord) { HashMap() }
            .getOrPut(word) { lookup.bigramScore(prevWord, word) }
            .coerceIn(0.0, CORPUS_PMI_CLAMP) * (STUPID_BACKOFF_ALPHA * STUPID_BACKOFF_BIGRAM_SCALE) +
        neuralOnlyScore(prevWord, word, neuralScoreCache)
        ).coerceAtMost(CORPUS_NEURAL_TOTAL_CAP)

    private fun personalTrigramFromLeftContext(leftContext: String, word: String): Double {
        if (leftContext.length < 2 || word.isEmpty()) return 0.0
        val tail = if (leftContext.length > 6) leftContext.substring(leftContext.length - 6) else leftContext
        val len = tail.length
        var best = 0.0
        for (len1 in 1..minOf(3, len - 1)) {
            val p1 = tail.substring(len - len1, len)
            val rem = len - len1
            for (len2 in 1..minOf(3, rem)) {
                val p2 = tail.substring(rem - len2, rem)
                val s = userFreqStore.personalTrigramScore(p2, p1, word)
                if (s > best) best = s
            }
        }
        return best
    }

    private fun buildSoftSpanReadings(
        parsed: ParsedInput,
        n: Int,
        maxEdgeLen: Int,
        allowSoftNeighbors: Boolean,
        allowOutOfOrder: Boolean,
        deterministicSpans: List<ValidSyllables.SyllableSpan>?,
        shouldContinue: () -> Boolean
    ): Array<HashMap<Int, List<WeightedReading>>?>? {
        val slotSyllables = Array(n) { Array<List<WeightedReading>>(4) { emptyList() } }
        if (deterministicSpans != null) {
            // Tier 2 / Tier 3 with valid greedy segmentation:
            // Preserve every deterministic syllable boundary (never split ㄕㄨㄣ -> ㄕ+ㄨㄣ),
            // allowing soft-key alternatives within each slot and adjacent 1-symbol out-of-order merges.
            for (sp in deterministicSpans) {
                val len = sp.end - sp.start
                if (len in 1..3 && !parsed.crossesHardBreak(sp.start, sp.end)) {
                    slotSyllables[sp.start][len] = expandSyllableSlot(
                        parsed, sp.start, len, allowSoftNeighbors, allowOutOfOrder = false
                    )
                }
            }
            if (allowOutOfOrder) {
                for (i in 0 until deterministicSpans.size - 1) {
                    val a = deterministicSpans[i]
                    val b = deterministicSpans[i + 1]
                    val mergedLen = b.end - a.start
                    if (mergedLen !in 2..3) continue
                    if (a.reading.length > 1 && b.reading.length > 1) continue
                    if (parsed.crossesHardBreak(a.start, b.end)) continue
                    val merged = expandSyllableSlot(
                        parsed, a.start, mergedLen, allowSoftNeighbors = false, allowOutOfOrder = true
                    )
                    if (merged.isNotEmpty()) {
                        slotSyllables[a.start][mergedLen] = merged
                    }
                }
            }
        } else {
            // Broken in-order segmentation fallback (e.g. ㄠㄏˇ, ㄧㄋˇㄠㄏˇ, or mistap breaking a syllable):
            // scan valid / canonicalizable slots up to length 3.
            for (start in 0 until n) {
                val maxSylLen = minOf(3, n - start)
                for (sylLen in 1..maxSylLen) {
                    val sylEnd = start + sylLen
                    if (parsed.crossesHardBreak(start, sylEnd)) continue
                    slotSyllables[start][sylLen] = expandSyllableSlot(
                        parsed, start, sylLen, allowSoftNeighbors, allowOutOfOrder
                    )
                }
            }
        }

        val spanReadings = Array<HashMap<Int, List<WeightedReading>>?>(n) { null }
        for (start in 0 until n) {
            if (!shouldContinue()) return null
            val maxSpanLen = minOf(maxEdgeLen, n - start)
            val byOffset = Array<HashMap<String, Double>?>(maxSpanLen + 1) { null }
            var frontier = HashMap<Int, List<WeightedReading>>()

            for (sylLen in 1..minOf(3, maxSpanLen)) {
                val syls = slotSyllables[start][sylLen]
                if (syls.isEmpty()) continue
                val map = HashMap<String, Double>(syls.size * 2)
                for (w in syls) {
                    val prev = map[w.baseReading]
                    if (prev == null || w.spatialPenalty > prev) map[w.baseReading] = w.spatialPenalty
                }
                byOffset[sylLen] = map
                frontier[sylLen] = syls
            }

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
                                if (prev == null || combinedPen > prev) target[combinedStr] = combinedPen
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
                        if (prev == null || w.spatialPenalty > prev) dest[w.baseReading] = w.spatialPenalty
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
            }
            spanReadings[start] = startMap
        }
        return spanReadings
    }

    private fun expandSyllableSlot(
        parsed: ParsedInput,
        start: Int,
        sylLen: Int,
        allowSoftNeighbors: Boolean,
        allowOutOfOrder: Boolean
    ): List<WeightedReading> {
        val alts = Array<List<WeightedSymbol>>(sylLen) { idx ->
            val tok = parsed.phoneticTokens[start + idx]
            if (tok is InputToken.ExactSymbol) {
                if (allowSoftNeighbors && tok.hasSoftNeighbor) tok.alternatives.take(2)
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
                        val pen = a0.spatialPenalty + a1.spatialPenalty
                        if (s in ValidSyllables.ALL) {
                            val prev = bestBySyl[s]
                            if (prev == null || pen > prev) bestBySyl[s] = pen
                        } else if (allowOutOfOrder) {
                            val canon = ValidSyllables.canonicalizeOutOfOrder(s)
                            if (canon != null) {
                                val reorderedPen = pen + OUT_OF_ORDER_PENALTY
                                val prev = bestBySyl[canon]
                                if (prev == null || reorderedPen > prev) bestBySyl[canon] = reorderedPen
                            }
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
                            val pen = a0.spatialPenalty + a1.spatialPenalty + a2.spatialPenalty
                            if (s in ValidSyllables.ALL) {
                                val prev = bestBySyl[s]
                                if (prev == null || pen > prev) bestBySyl[s] = pen
                            } else if (allowOutOfOrder) {
                                val canon = ValidSyllables.canonicalizeOutOfOrder(s)
                                if (canon != null) {
                                    val reorderedPen = pen + OUT_OF_ORDER_PENALTY
                                    val prev = bestBySyl[canon]
                                    if (prev == null || reorderedPen > prev) bestBySyl[canon] = reorderedPen
                                }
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
        private const val DEFAULT_BEAM_SIZE = 8
        private const val MAX_BEAM_SIZE = 12
        private const val MAX_SYLLABLES_PER_SLOT = 4
        private const val MAX_SOFT_READINGS_PER_SPAN = 4
        private const val MAX_SOFT_WORD_SYLLABLES = 4
        private const val MAX_SPAN_SPATIAL_PENALTY = -8.0
        private const val MAX_EDGE_LEN = 12
        private const val MAX_DECODE_LEN = 40
        private const val EDGE_QUERY_LIMIT = 12
        private const val TONE_ANCHOR_EDGE_QUERY_LIMIT = 40
        private const val MAX_ENTRIES_PER_EDGE = 6
        private const val USER_UNIGRAM_SCORE = 2.0
        private const val USER_BIGRAM_SCORE = 2.5
        private const val USER_TRIGRAM_SCORE = 3.0
        private const val CORPUS_TRIGRAM_WEIGHT = 1.15
        private const val STUPID_BACKOFF_ALPHA = 0.55
        private const val STUPID_BACKOFF_BIGRAM_SCALE = 1.82
        private const val NEURAL_WEIGHT = 0.5
        private const val CORPUS_PMI_CLAMP = 4.0
        private const val NEURAL_SCORE_CLAMP = 3.0
        private const val PERSONAL_SCORE_CAP = 6.0
        private const val PERSONAL_TOTAL_CAP = 4.0
        private const val CORPUS_NEURAL_TOTAL_CAP = 3.6
        private const val CONTEXT_WINDOW_RERANK_TOP_K = 6
        private const val CONTEXT_WINDOW_WEIGHT = 0.45
        private const val OUT_OF_ORDER_PENALTY = -0.8
        private const val SOFT_TONE_PENALTY = -2.2
    }
}

/**
 * Trusted Dictionary Hit Gate:
 * Protects high-confidence direct dictionary hits and user-learned/locked words
 * from being flipped by noisy neural reranking scores, while still allowing
 * neural context scoring to disambiguate multi-word DAG stitching, fallback
 * sentences, and genuine near-ties once a swap margin gate is cleared.
 */
object TrustedDictNeuralGate {
    const val EXACT_CONFIDENCE_MARGIN = 12_000L
    const val EXACT_CONFIDENCE_RATIO = 1.25
    const val EXACT_HIGH_FREQ_FLOOR = 10_000
    const val EXACT_NEURAL_SWAP_MARGIN = 2_000L
    const val DAG_DIRECT_CONFIDENCE_MARGIN = 1.2
    const val DAG_NEURAL_SWAP_MARGIN = 0.35

    fun shouldSuppressExactUnigramNeural(
        top1StatScore: Long,
        top2StatScore: Long?,
        top1BaseFreq: Int,
        top1UserLearned: Boolean,
        isReadingLocked: Boolean
    ): Boolean {
        if (isReadingLocked || top1UserLearned || top2StatScore == null) return true
        val diff = top1StatScore - top2StatScore
        if (diff >= EXACT_CONFIDENCE_MARGIN) return true
        if (top1BaseFreq >= EXACT_HIGH_FREQ_FLOOR &&
            top2StatScore > 0L &&
            top1StatScore.toDouble() >= top2StatScore.toDouble() * EXACT_CONFIDENCE_RATIO
        ) {
            return true
        }
        return false
    }

    fun passesExactNeuralSwapMargin(challengerScore: Long, top1Score: Long): Boolean =
        (challengerScore - top1Score) >= EXACT_NEURAL_SWAP_MARGIN

    fun shouldSuppressDagContextRerank(
        top1IsDirectSingleSegment: Boolean,
        top1HasZeroSpatialPenalty: Boolean,
        top1StatScore: Double,
        top2StatScore: Double,
        top1UserLearned: Boolean
    ): Boolean {
        if (top1UserLearned) return true
        if (top1IsDirectSingleSegment &&
            top1HasZeroSpatialPenalty &&
            (top1StatScore - top2StatScore) >= DAG_DIRECT_CONFIDENCE_MARGIN
        ) {
            return true
        }
        return false
    }

    fun passesDagSwapMarginGate(challengerBoosted: Double, originalTopBoosted: Double): Boolean =
        (challengerBoosted - originalTopBoosted) >= DAG_NEURAL_SWAP_MARGIN
}

/**
 * Partitioned candidate lists for the thick-thumb expanded candidate grid:
 * multi-character phrases in [phrases] and single characters in [singleChars].
 */
data class CategorizedCandidates(
    val phrases: List<Candidate>,
    val singleChars: List<Candidate>
)

/**
 * Pure-JVM helper for the expanded candidate grid: filters candidates by an optional
 * quick tone pill (matching the first syllable's tone) and partitions them into
 * Phrase (`word.codePointCount >= 2`) and Single-Char (`word.codePointCount == 1`)
 * sections while preserving ranking order and deduplicating by word.
 */
object ExpandedCandidateHelper {
    fun partitionAndFilter(
        candidates: List<Candidate>,
        toneFilter: ZhuyinTone = ZhuyinTone.ANY
    ): CategorizedCandidates {
        if (candidates.isEmpty()) return CategorizedCandidates(emptyList(), emptyList())
        val phrases = ArrayList<Candidate>()
        val singleChars = ArrayList<Candidate>()
        val seen = HashSet<String>(candidates.size * 2)
        for (cand in candidates) {
            if (toneFilter != ZhuyinTone.ANY) {
                val firstTone = cand.entry.syllables.firstOrNull()?.tone
                if (firstTone != toneFilter) continue
            }
            val word = cand.entry.word
            if (word.isEmpty() || !seen.add(word)) continue
            if (word.codePointCount(0, word.length) >= 2) {
                phrases.add(cand)
            } else {
                singleChars.add(cand)
            }
        }
        return CategorizedCandidates(phrases = phrases, singleChars = singleChars)
    }
}

/**
 * Pure-JVM layout helper for the top Bopomofo reading/tone selector strip
 * (above the single-row Chinese candidate bar):
 * - Keeps 1 compact row for short inputs (`syllableCount < 3`) or a single reading.
 * - For `syllableCount >= 3` with 2+ readings, stacks readings across 2 rows
 *   (even indices 0, 2, 4... in Row 1; odd indices 1, 3, 5... in Row 2) so the
 *   #1 and #2 long Bopomofo readings sit directly one above the other.
 */
object BopomofoStripLayoutHelper {
    fun <T> partitionBopomofoStrip(
        readings: List<T>,
        syllableCount: Int
    ): Pair<List<T>, List<T>> {
        if (syllableCount < 3 || readings.size <= 1) return readings to emptyList()
        val row1 = ArrayList<T>((readings.size + 1) / 2)
        val row2 = ArrayList<T>(readings.size / 2)
        for (i in readings.indices) {
            if (i % 2 == 0) row1.add(readings[i]) else row2.add(readings[i])
        }
        return row1 to row2
    }
}
