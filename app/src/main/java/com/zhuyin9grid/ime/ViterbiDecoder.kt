package com.zhuyin9grid.ime

import kotlin.math.ln

/**
 * Parsed representation of user input separating phonetic tokens (Digit / ExactSymbol)
 * from hard tone anchors (ToneAnchor) and explicit toneless syllable breaks (SyllableBreak).
 */
data class ParsedInput(
    val layout: ZhuyinLayoutPreset,
    val phoneticTokens: List<InputToken>,
    val digits: CharArray,
    val digitString: String,
    val hasExactSymbolConstraint: Boolean,
    val toneAnchors: Array<ZhuyinTone?>,
    /**
     * Length = phoneticTokens.size + 1.
     * `hardBreaks[p]` is true when the user inserted a ToneAnchor or SyllableBreak right after phonetic index `p`.
     */
    val hardBreaks: BooleanArray,
    val rawCountAfterPhonetic: IntArray,
    val autoSegment: Boolean
) {
    val phoneticLength: Int get() = phoneticTokens.size
    val hasAnyAnchor: Boolean get() = toneAnchors.any { it != null }
    val hasAnyBreak: Boolean get() = hardBreaks.any { it }

    fun matchesEntryAt(entry: DictEntry, start: Int, end: Int): Boolean {
        val len = end - start
        if (entry.phoneticOnly.length != len) return false

        if (hasExactSymbolConstraint) {
            for (k in 0 until len) {
                if (!phoneticTokens[start + k].matchesSymbol(entry.phoneticOnly[k], layout)) {
                    return false
                }
            }
        }

        // In manual segmentation mode (autoSegment == false), syllable boundaries inside
        // an entry MUST coincide with explicit user breaks (tone anchor / syllable break),
        // and segments between breaks cannot be silently split into multiple syllables.
        if (!autoSegment) {
            var cum = start
            for (idx in entry.syllables.indices) {
                val syl = entry.syllables[idx]
                val nextCum = cum + syl.phonetic.length
                for (mid in (cum + 1) until nextCum) {
                    if (hardBreaks[mid]) return false
                }
                val isLast = idx == entry.syllables.lastIndex
                if (!isLast && !hardBreaks[nextCum]) {
                    return false
                }
                val requiredTone = toneAnchors[nextCum]
                if (requiredTone != null && syl.tone != requiredTone) {
                    return false
                }
                cum = nextCum
            }
            return cum == end
        }

        if (!hasAnyBreak) return true

        var cum = start
        for (syl in entry.syllables) {
            val nextCum = cum + syl.phonetic.length
            for (mid in (cum + 1) until nextCum) {
                if (hardBreaks[mid]) return false
            }
            val requiredTone = toneAnchors[nextCum]
            if (requiredTone != null && syl.tone != requiredTone) {
                return false
            }
            cum = nextCum
        }
        return cum == end
    }

    companion object {
        fun parse(
            rawTokens: List<InputToken>,
            layout: ZhuyinLayoutPreset,
            trailingToneFilter: ZhuyinTone = ZhuyinTone.ANY,
            autoSegment: Boolean = true
        ): ParsedInput {
            val phonetics = ArrayList<InputToken>(rawTokens.size)
            val anchorList = ArrayList<ZhuyinTone?>(rawTokens.size + 1)
            val breakList = ArrayList<Boolean>(rawTokens.size + 1)
            val rawCounts = ArrayList<Int>(rawTokens.size + 1)
            anchorList.add(null)
            breakList.add(false)
            rawCounts.add(0)

            var hasExact = false
            for (idx in rawTokens.indices) {
                when (val token = rawTokens[idx]) {
                    is InputToken.Digit -> {
                        phonetics.add(token)
                        anchorList.add(null)
                        breakList.add(false)
                        rawCounts.add(idx + 1)
                    }

                    is InputToken.ExactSymbol -> {
                        hasExact = true
                        phonetics.add(token)
                        anchorList.add(null)
                        breakList.add(false)
                        rawCounts.add(idx + 1)
                    }

                    is InputToken.ToneAnchor -> {
                        if (phonetics.isNotEmpty()) {
                            anchorList[phonetics.size] = token.tone
                            breakList[phonetics.size] = true
                            rawCounts[phonetics.size] = idx + 1
                        }
                    }

                    InputToken.SyllableBreak -> {
                        if (phonetics.isNotEmpty()) {
                            anchorList[phonetics.size] = null
                            breakList[phonetics.size] = true
                            rawCounts[phonetics.size] = idx + 1
                        }
                    }
                }
            }

            if (trailingToneFilter != ZhuyinTone.ANY && phonetics.isNotEmpty()) {
                anchorList[phonetics.size] = trailingToneFilter
                breakList[phonetics.size] = true
            }

            val keyChars = CharArray(phonetics.size) { phonetics[it].keyCodeFor(layout) }
            return ParsedInput(
                layout = layout,
                phoneticTokens = phonetics,
                digits = keyChars,
                digitString = String(keyChars),
                hasExactSymbolConstraint = hasExact,
                toneAnchors = anchorList.toTypedArray(),
                hardBreaks = breakList.toBooleanArray(),
                rawCountAfterPhonetic = rawCounts.toIntArray(),
                autoSegment = autoSegment
            )
        }
    }
}

/**
 * Low-latency DAG + Viterbi Beam Search (Top-K) continuous Zhuyin decoder.
 * Works identically across all 5 Zhuyin layouts (10-group & 11-group) and respects
 * both auto-segmentation and manual-break modes.
 */
class ViterbiDecoder(
    private val trie: ZhuyinTrie,
    private val userFreqStore: UserFrequencyStore
) {
    private class BeamNode(
        val entry: DictEntry?,
        val prev: BeamNode?,
        val score: Double
    ) {
        val lastWord: String? get() = entry?.word
    }

    data class DecodedSentence(
        val segments: List<DictEntry>,
        val combinedEntry: DictEntry,
        val score: Double,
        val consumedPhoneticCount: Int
    )

    fun decodeTopK(
        parsed: ParsedInput,
        previousCommittedWord: String? = null,
        beamWidth: Int = DEFAULT_BEAM_WIDTH,
        maxEdgesPerSpan: Int = MAX_EDGES_PER_SPAN
    ): List<DecodedSentence> {
        val n = parsed.phoneticLength
        if (n == 0) return emptyList()

        val hasUnigrams = userFreqStore.hasUnigrams
        val hasBigrams = userFreqStore.hasBigrams
        val dp: Array<ArrayList<BeamNode>?> = arrayOfNulls(n + 1)
        dp[0] = arrayListOf(BeamNode(null, null, 0.0))

        val spanBuffer = ArrayList<DictEntry>(maxEdgesPerSpan * 2)

        for (i in 0 until n) {
            if (!parsed.autoSegment && i > 0 && !parsed.hardBreaks[i]) continue
            val incoming = dp[i] ?: continue
            if (incoming.isEmpty()) continue

            trie.walkMatchesFrom(parsed.digits, i) { j, rawEntries ->
                if (!parsed.autoSegment && j < n && !parsed.hardBreaks[j]) return@walkMatchesFrom
                spanBuffer.clear()
                val spanLimit =
                    if (n >= 6 && j - i <= 3) SINGLE_CHAR_LONG_SENTENCE_LIMIT else maxEdgesPerSpan
                collectTopSpanEntries(rawEntries, parsed, i, j, spanLimit, hasUnigrams, spanBuffer)
                if (spanBuffer.isEmpty()) return@walkMatchesFrom

                val isFullSpan = (i == 0 && j == n)
                val targetBucket = dp[j] ?: ArrayList<BeamNode>(beamWidth * 2).also { dp[j] = it }

                for (edgeIdx in 0 until spanBuffer.size) {
                    val entry = spanBuffer[edgeIdx]
                    val baseEdgeScore = scoreEntryBase(entry, isFullSpan, hasUnigrams)
                    for (pathIdx in 0 until incoming.size) {
                        val path = incoming[pathIdx]
                        val bigramBonus = if (hasBigrams) {
                            val prevWord = path.lastWord ?: previousCommittedWord
                            if (prevWord != null) userBigramBonus(prevWord, entry.word) else 0.0
                        } else {
                            0.0
                        }
                        targetBucket.add(BeamNode(entry, path, path.score + baseEdgeScore + bigramBonus))
                    }
                }
            }

            dp[i + 1]?.let { bucket ->
                dp[i + 1] = pruneBeam(bucket, beamWidth)
            }
        }

        val finalBucket = dp[n] ?: return emptyList()
        val prunedFinal = pruneBeam(finalBucket, beamWidth)

        val results = ArrayList<DecodedSentence>(prunedFinal.size)
        val seenSentences = HashSet<String>(prunedFinal.size * 2)
        for (node in prunedFinal) {
            val segments = reconstructSegments(node)
            if (segments.isEmpty()) continue
            val combined = if (segments.size == 1) segments[0] else combineSegments(segments)
            if (seenSentences.add(combined.word)) {
                results.add(DecodedSentence(segments, combined, node.score, n))
            }
        }
        return results
    }

    private fun collectTopSpanEntries(
        rawEntries: List<DictEntry>,
        parsed: ParsedInput,
        start: Int,
        end: Int,
        limit: Int,
        hasUnigrams: Boolean,
        out: ArrayList<DictEntry>
    ) {
        if (!hasUnigrams) {
            for (idx in 0 until rawEntries.size) {
                val entry = rawEntries[idx]
                if (!parsed.matchesEntryAt(entry, start, end)) continue
                out.add(entry)
                if (out.size >= limit) return
            }
            return
        }

        val scanCap = limit * 3
        for (idx in 0 until rawEntries.size) {
            val entry = rawEntries[idx]
            if (!parsed.matchesEntryAt(entry, start, end)) continue
            out.add(entry)
            if (out.size >= scanCap) break
        }
        if (out.size > limit) {
            out.sortByDescending { it.logBaseProb + userUnigramBonus(it.word, it.zhuyin) }
            while (out.size > limit) {
                out.removeAt(out.lastIndex)
            }
        }
    }

    private fun scoreEntryBase(entry: DictEntry, isFullSpan: Boolean, hasUnigrams: Boolean): Double {
        val charCount = entry.syllables.size
        // Log-smoothed base probability: gently dampen ultra-spiky single-char frequencies so
        // a single high-frequency character cannot interrupt a valid 2~4 char colloquial phrase.
        val smoothedLogProb = if (charCount == 1) {
            entry.logBaseProb * SINGLE_CHAR_PROB_DAMPING
        } else {
            entry.logBaseProb
        }
        val phraseCohesionBonus = when {
            charCount <= 1 -> 0.0
            charCount in 2..4 -> (charCount - 1) * MULTI_CHAR_PHRASE_BONUS + IDEAL_PHRASE_LEN_BONUS
            else -> (charCount - 1) * MULTI_CHAR_PHRASE_BONUS
        }
        val unigramBonus = if (hasUnigrams) userUnigramBonus(entry.word, entry.zhuyin) else 0.0
        val fullSpanBonus = if (isFullSpan && charCount >= 2) FULL_SPAN_PHRASE_BONUS else 0.0
        return smoothedLogProb + phraseCohesionBonus + unigramBonus + fullSpanBonus - SEGMENT_TRANSITION_PENALTY
    }

    private fun userUnigramBonus(word: String, zhuyin: String): Double {
        val count = userFreqStore.getUnigramCount(word, zhuyin)
        return if (count > 0) {
            UNIGRAM_BASE_BONUS + ln(count.toDouble() + 1.0) * UNIGRAM_SCALE
        } else {
            0.0
        }
    }

    private fun userBigramBonus(prevWord: String, nextWord: String): Double {
        val count = userFreqStore.getBigramCount(prevWord, nextWord)
        return if (count > 0) {
            BIGRAM_BASE_BONUS + ln(count.toDouble() + 1.0) * BIGRAM_SCALE
        } else {
            0.0
        }
    }

    private fun pruneBeam(paths: ArrayList<BeamNode>, beamWidth: Int): ArrayList<BeamNode> {
        if (paths.size <= beamWidth) return paths
        paths.sortByDescending { it.score }
        val kept = ArrayList<BeamNode>(beamWidth)
        for (i in 0 until beamWidth) {
            kept.add(paths[i])
        }
        return kept
    }

    private fun reconstructSegments(tail: BeamNode): List<DictEntry> {
        val reversed = ArrayList<DictEntry>(6)
        var cur: BeamNode? = tail
        while (cur != null) {
            cur.entry?.let { reversed.add(it) }
            cur = cur.prev
        }
        reversed.reverse()
        return reversed
    }

    private fun combineSegments(segments: List<DictEntry>): DictEntry {
        val wordSb = StringBuilder()
        val zhuyinSb = StringBuilder()
        val phoneticSb = StringBuilder()
        val t9Sb = StringBuilder()
        val initialsSb = StringBuilder()
        val allSyllables = ArrayList<ZhuyinSyllable>()
        var minFreq = Int.MAX_VALUE

        for (seg in segments) {
            wordSb.append(seg.word)
            zhuyinSb.append(seg.zhuyin)
            phoneticSb.append(seg.phoneticOnly)
            t9Sb.append(seg.t9Key)
            initialsSb.append(seg.initialsKey)
            allSyllables.addAll(seg.syllables)
            if (seg.baseFreq < minFreq) minFreq = seg.baseFreq
        }

        return DictEntry(
            word = wordSb.toString(),
            zhuyin = zhuyinSb.toString(),
            phoneticOnly = phoneticSb.toString(),
            t9Key = t9Sb.toString(),
            initialsKey = initialsSb.toString(),
            syllables = allSyllables,
            lastTone = allSyllables.last().tone,
            baseFreq = if (minFreq == Int.MAX_VALUE) 1 else minFreq
        )
    }

    companion object {
        const val DEFAULT_BEAM_WIDTH = 12
        const val MAX_EDGES_PER_SPAN = 12
        private const val SINGLE_CHAR_LONG_SENTENCE_LIMIT = 6

        private const val SINGLE_CHAR_PROB_DAMPING = 1.06
        private const val MULTI_CHAR_PHRASE_BONUS = 2.4
        private const val IDEAL_PHRASE_LEN_BONUS = 0.85
        private const val FULL_SPAN_PHRASE_BONUS = 2.4
        private const val SEGMENT_TRANSITION_PENALTY = 2.6
        private const val UNIGRAM_BASE_BONUS = 5.8
        private const val UNIGRAM_SCALE = 3.2
        private const val BIGRAM_BASE_BONUS = 7.6
        private const val BIGRAM_SCALE = 4.4
    }
}
