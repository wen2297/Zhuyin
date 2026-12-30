package com.zhuyin9grid.ime

/**
 * Pure-JVM specification loaded from `q4/vocab.json` and `q4/manifest.json` of
 * `Funmula/0c-sequence-d512` (MIT License).
 */
data class RerankerSpec(
    val charToId: Map<Char, Int>,
    val baseToId: Map<String, Int>,
    val neutralTolerantLast: Set<String> = emptySet(),
    val weight: Double = DEFAULT_WEIGHT,
    val margin: Double = DEFAULT_MARGIN,
    val maxContextChars: Int = MAX_CONTEXT_CHARS,
    val minSyllables: Int = MIN_SYLLABLES,
    val maxSyllables: Int = MAX_SYLLABLES,
    val maxCandidates: Int = MAX_CANDIDATES
) {
    companion object {
        const val BOS_ID = 1L
        const val SEP_ID = 2L
        const val OUT_ID = 3L
        const val UNK_ID = 4L
        const val TARGET_ID_OFFSET = 6L
        const val DEFAULT_WEIGHT = 2.0
        const val DEFAULT_MARGIN = 0.0
        const val MAX_CONTEXT_CHARS = 64
        const val MIN_SYLLABLES = 2
        const val MAX_SYLLABLES = 32
        const val MAX_CANDIDATES = 8

        /**
         * Parses `vocab.json` and `manifest.json` without depending on `org.json`
         * so it works identically on Android runtime and plain JVM unit tests.
         */
        fun parseJson(vocabJson: String, manifestJson: String): RerankerSpec {
            val characters = extractJsonStringArray(vocabJson, "characters")
            val bases = extractJsonStringArray(vocabJson, "bases")
            val charMap = HashMap<Char, Int>(characters.size * 2)
            for (i in characters.indices) {
                val s = characters[i]
                if (s.length == 1) charMap[s[0]] = i + 8
            }
            val baseMap = HashMap<String, Int>(bases.size * 2)
            for (i in bases.indices) {
                baseMap[bases[i]] = i + 2
            }
            val neutral = extractJsonStringArray(manifestJson, "neutral_tolerant_last").toHashSet()
            val weight = extractJsonNumber(manifestJson, "weight") ?: DEFAULT_WEIGHT
            val margin = extractJsonNumber(manifestJson, "margin") ?: DEFAULT_MARGIN
            return RerankerSpec(
                charToId = charMap,
                baseToId = baseMap,
                neutralTolerantLast = neutral,
                weight = weight,
                margin = margin
            )
        }

        internal fun extractJsonStringArray(json: String, key: String): List<String> {
            val keyToken = "\"$key\""
            val keyIdx = json.indexOf(keyToken)
            if (keyIdx < 0) return emptyList()
            val bracketStart = json.indexOf('[', keyIdx + keyToken.length)
            if (bracketStart < 0) return emptyList()
            val out = ArrayList<String>()
            var i = bracketStart + 1
            val n = json.length
            while (i < n) {
                val c = json[i]
                if (c == ']') break
                if (c == '"') {
                    val sb = StringBuilder()
                    i++
                    while (i < n) {
                        val ch = json[i]
                        if (ch == '"') {
                            i++
                            break
                        }
                        if (ch == '\\' && i + 1 < n) {
                            when (val esc = json[i + 1]) {
                                '"', '\\', '/' -> { sb.append(esc); i += 2 }
                                'n' -> { sb.append('\n'); i += 2 }
                                'r' -> { sb.append('\r'); i += 2 }
                                't' -> { sb.append('\t'); i += 2 }
                                'u' -> {
                                    if (i + 5 < n) {
                                        val hex = json.substring(i + 2, i + 6).toIntOrNull(16)
                                        if (hex != null) sb.append(hex.toChar())
                                        i += 6
                                    } else {
                                        i += 2
                                    }
                                }
                                else -> { sb.append(esc); i += 2 }
                            }
                        } else {
                            sb.append(ch)
                            i++
                        }
                    }
                    out.add(sb.toString())
                } else {
                    i++
                }
            }
            return out
        }

        internal fun extractJsonNumber(json: String, key: String): Double? {
            val keyToken = "\"$key\""
            val keyIdx = json.indexOf(keyToken)
            if (keyIdx < 0) return null
            val colonIdx = json.indexOf(':', keyIdx + keyToken.length)
            if (colonIdx < 0) return null
            var i = colonIdx + 1
            while (i < json.length && json[i].isWhitespace()) i++
            val start = i
            while (i < json.length && (json[i].isDigit() || json[i] in "-+.eE")) i++
            if (i <= start) return null
            return json.substring(start, i).toDoubleOrNull()
        }
    }
}

/**
 * Exact tensor inputs for a single candidate scoring pass matching `Funmula/0c-sequence-d512`'s
 * official `rank.py` (`log_prob`).
 */
data class RerankerTensorInputs(
    val seqLen: Int,
    val numSyllables: Int,
    val ids: LongArray,
    val bases: LongArray,
    val tones: LongArray,
    val types: LongArray,
    val positions: LongArray,
    val projPos: LongArray,
    val targetNode: LongArray,
    val targetIds: LongArray
)

/**
 * Pure-JVM tokenizer and score-fusion logic ported directly from `Funmula/0c-sequence-d512`
 * `rank.py` (`syllable`, `log_prob`, `score`, `choose`), with Phase 1/2 safety guards.
 */
object RerankerCore {
    const val UNKNOWN_TONE_MARK = '?'

    fun encodeSyllable(syllable: String, spec: RerankerSpec): Pair<Long, Long>? {
        if (syllable.isEmpty()) return null
        if (syllable.endsWith(UNKNOWN_TONE_MARK)) {
            val base = syllable.dropLast(1)
            val baseId = spec.baseToId[base] ?: return null
            return baseId.toLong() to 0L
        }
        val last = syllable.last()
        val toneId: Long
        val base: String
        when (last) {
            'ˊ' -> { toneId = 2L; base = syllable.dropLast(1) }
            'ˇ' -> { toneId = 3L; base = syllable.dropLast(1) }
            'ˋ' -> { toneId = 4L; base = syllable.dropLast(1) }
            '˙' -> { toneId = 5L; base = syllable.dropLast(1) }
            'ˉ' -> { toneId = 1L; base = syllable.dropLast(1) }
            else -> { toneId = 1L; base = syllable }
        }
        val baseId = spec.baseToId[base] ?: return null
        return baseId.toLong() to toneId
    }

    /**
     * Converts a Stage 1 [Candidate]'s syllables plus the user's [InputToken]s into
     * per-syllable reading strings for the tone-optional model: typed tones keep their
     * mark (`ˊ`/`ˇ`/`ˋ`/`˙` or first tone without mark), while untyped tones append `?`
     * (tone id = 0).
     */
    fun buildToneOptionalReadings(
        tokens: List<InputToken>,
        referenceCandidate: Candidate,
        layout: ZhuyinLayoutPreset
    ): List<String>? {
        val syls = referenceCandidate.entry.syllables
        if (syls.size < RerankerSpec.MIN_SYLLABLES || syls.size > RerankerSpec.MAX_SYLLABLES) {
            return null
        }
        val parsed = ParsedInput.parse(tokens, layout)
        val totalPhonetic = syls.sumOf { it.phonetic.length }
        if (totalPhonetic != parsed.phoneticLength) return null

        val out = ArrayList<String>(syls.size)
        var pos = 0
        for (syl in syls) {
            pos += syl.phonetic.length
            val anchor = parsed.toneAnchors.getOrNull(pos)
            val reading = when (anchor) {
                null, ZhuyinTone.ANY -> syl.phonetic + UNKNOWN_TONE_MARK
                ZhuyinTone.FIRST -> syl.phonetic
                ZhuyinTone.SECOND -> syl.phonetic + 'ˊ'
                ZhuyinTone.THIRD -> syl.phonetic + 'ˇ'
                ZhuyinTone.FOURTH -> syl.phonetic + 'ˋ'
                ZhuyinTone.NEUTRAL -> syl.phonetic + '˙'
            }
            out.add(reading)
        }
        return out
    }

    /**
     * Builds exact tensor arrays for `log P(candidate | context, reading)`.
     * Returns null if candidate length != readings.size or any candidate char is OOV.
     */
    fun buildTensorInputs(
        context: String,
        readings: List<String>,
        candidate: String,
        spec: RerankerSpec
    ): RerankerTensorInputs? {
        val n = readings.size
        if (n < spec.minSyllables || n > spec.maxSyllables) return null
        if (candidate.length != n) return null

        val sounds = ArrayList<Pair<Long, Long>>(n)
        for (r in readings) {
            val encoded = encodeSyllable(r, spec) ?: return null
            sounds.add(encoded)
        }

        val candIds = LongArray(n)
        for (i in 0 until n) {
            val id = spec.charToId[candidate[i]] ?: return null // OOV -> caller retains Stage 1
            candIds[i] = id.toLong()
        }

        val trimmedCtx = if (context.length > spec.maxContextChars) {
            context.substring(context.length - spec.maxContextChars)
        } else {
            context
        }
        val headLen = 1 + trimmedCtx.length + 1
        val outPos = headLen + n
        val seqLen = headLen + 2 * n

        val ids = LongArray(seqLen)
        val bases = LongArray(seqLen)
        val tones = LongArray(seqLen)
        val types = LongArray(seqLen)
        val positions = LongArray(seqLen) { it.toLong() }

        ids[0] = RerankerSpec.BOS_ID
        for (i in trimmedCtx.indices) {
            ids[1 + i] = (spec.charToId[trimmedCtx[i]]?.toLong()) ?: RerankerSpec.UNK_ID
        }
        ids[headLen - 1] = RerankerSpec.SEP_ID

        for (i in 0 until n) {
            val p = headLen + i
            bases[p] = sounds[i].first
            tones[p] = sounds[i].second
            types[p] = 1L
        }

        ids[outPos] = RerankerSpec.OUT_ID
        types[outPos] = 0L
        for (i in 0 until (n - 1)) {
            val p = outPos + 1 + i
            ids[p] = candIds[i]
            types[p] = 2L
        }

        val projPos = LongArray(n) { (outPos + it).toLong() }
        val targetNode = LongArray(n) { it.toLong() }
        val targetIds = LongArray(n) { candIds[it] - RerankerSpec.TARGET_ID_OFFSET }

        return RerankerTensorInputs(
            seqLen = seqLen,
            numSyllables = n,
            ids = ids,
            bases = bases,
            tones = tones,
            types = types,
            positions = positions,
            projPos = projPos,
            targetNode = targetNode,
            targetIds = targetIds
        )
    }

    /**
     * If the final syllable has a known non-neutral tone and its base is in
     * `neutral_tolerant_last`, returns the alternate reading list with `˙` on the last syllable.
     */
    fun neutralTolerantVariant(readings: List<String>, spec: RerankerSpec): List<String>? {
        if (readings.isEmpty() || spec.neutralTolerantLast.isEmpty()) return null
        val last = readings.last()
        if (last.isEmpty() || last.endsWith(UNKNOWN_TONE_MARK) || last.endsWith('˙')) return null
        val base = if (last.last() in "ˊˇˋ˙ˉ") last.dropLast(1) else last
        if (base !in spec.neutralTolerantLast) return null
        val copy = ArrayList<String>(readings.size)
        for (i in 0 until readings.size - 1) copy.add(readings[i])
        copy.add(base + '˙')
        return copy
    }

    /**
     * Fuses Stage 1 [engineScores] with Stage 2 [modelScores]:
     * `fused[i] = engineScores[i] + w * modelScores[i]`.
     *
     * Guardrails:
     * - Returns 0 (retain Stage 1 default) if [passwordOrNoLearning] or [hasNodeOverrides] is true.
     * - Never promotes a candidate in [demotedWords].
     * - Overrides index 0 ONLY when another eligible candidate has `fused[best] - fused[0] > tau`.
     */
    fun chooseBestIndex(
        candidates: List<String>,
        engineScores: List<Double>,
        modelScores: List<Double>,
        w: Double,
        tau: Double,
        demotedWords: Set<String> = emptySet(),
        passwordOrNoLearning: Boolean = false,
        hasNodeOverrides: Boolean = false
    ): Int {
        if (passwordOrNoLearning || hasNodeOverrides) return 0
        val count = minOf(candidates.size, engineScores.size, modelScores.size)
        if (count < 2) return 0
        val fused0 = engineScores[0] + w * modelScores[0]
        var bestIdx = 0
        var bestFused = fused0
        for (i in 1 until count) {
            if (candidates[i] in demotedWords) continue
            val fused = engineScores[i] + w * modelScores[i]
            if (fused > bestFused) {
                bestFused = fused
                bestIdx = i
            }
        }
        return if (bestIdx != 0 && bestFused - fused0 > tau) bestIdx else 0
    }

    const val MAX_MULTI_READING_CANDIDATES = 6
    const val MAX_READING_GROUPS = 4

    /**
     * Groups up to [maxCandidates] valid [RerankCandidate]s by their own per-syllable
     * `readings` (preserving insertion order, always retaining candidate #0's group first)
     * and caps distinct reading groups at [maxGroups].
     *
     * When [spec] is provided, candidates with OOV characters or unknown Zhuyin bases are
     * filtered out; if candidate #0 itself is invalid/OOV, returns emptyList() so the
     * caller safely retains Stage 1.
     */
    fun groupByReadings(
        candidates: List<RerankCandidate>,
        spec: RerankerSpec? = null,
        maxCandidates: Int = MAX_MULTI_READING_CANDIDATES,
        maxGroups: Int = MAX_READING_GROUPS
    ): List<ReadingGroup> {
        if (candidates.size < 2 || maxCandidates < 2 || maxGroups < 1) return emptyList()
        val limit = minOf(candidates.size, maxCandidates)

        fun isValid(c: RerankCandidate): Boolean {
            val n = c.readings.size
            val minSyl = spec?.minSyllables ?: RerankerSpec.MIN_SYLLABLES
            val maxSyl = spec?.maxSyllables ?: RerankerSpec.MAX_SYLLABLES
            if (n !in minSyl..maxSyl || c.text.length != n) return false
            if (spec != null) {
                for (ch in c.text) {
                    if (ch !in spec.charToId) return false
                }
                for (r in c.readings) {
                    if (encodeSyllable(r, spec) == null) return false
                }
            }
            return true
        }

        // Candidate #0 is the Stage 1 anchor; if it is invalid/OOV, retain Stage 1 safely.
        if (!isValid(candidates[0])) return emptyList()

        val groupsByReading = LinkedHashMap<List<String>, ArrayList<Int>>(maxGroups * 2)
        for (i in 0 until limit) {
            val cand = candidates[i]
            if (!isValid(cand)) continue
            val existing = groupsByReading[cand.readings]
            if (existing != null) {
                existing.add(i)
            } else if (groupsByReading.size < maxGroups) {
                groupsByReading[cand.readings] = arrayListOf(i)
            }
        }
        return groupsByReading.entries.map { (readings, indices) ->
            ReadingGroup(readings = readings, memberIndices = indices)
        }
    }

    /**
     * Pure-JVM multi-reading rerank driver:
     * - Groups up to 6 candidates by their own decoded `readings` (at most 4 groups).
     * - Invokes [scoreGroup] ONCE per reading group (fast path: 1 invocation when all
     *   candidates share a single reading).
     * - Fuses `engineScore + w * modelScore` across all scored candidates and promotes
     *   another candidate ONLY when its fused score exceeds candidate #0 by more than [tau].
     */
    fun rerankMultiReadingWithScorer(
        context: String,
        candidates: List<RerankCandidate>,
        w: Double,
        tau: Double,
        spec: RerankerSpec? = null,
        maxCandidates: Int = MAX_MULTI_READING_CANDIDATES,
        maxGroups: Int = MAX_READING_GROUPS,
        demotedWords: Set<String> = emptySet(),
        passwordOrNoLearning: Boolean = false,
        hasNodeOverrides: Boolean = false,
        shouldContinue: () -> Boolean = { true },
        scoreGroup: (context: String, groupReadings: List<String>, groupTexts: List<String>) -> List<Double>?
    ): RerankResult? {
        if (passwordOrNoLearning || hasNodeOverrides) return null
        val groups = groupByReadings(candidates, spec, maxCandidates, maxGroups)
        if (groups.isEmpty()) return null
        val totalMembers = groups.sumOf { it.memberIndices.size }
        if (totalMembers < 2) return null

        val modelScoreByIdx = HashMap<Int, Double>(totalMembers * 2)
        for (group in groups) {
            if (!shouldContinue()) return null
            val texts = group.memberIndices.map { candidates[it].text }
            val scores = scoreGroup(context, group.readings, texts) ?: return null
            if (scores.size != group.memberIndices.size) return null
            for (k in group.memberIndices.indices) {
                modelScoreByIdx[group.memberIndices[k]] = scores[k]
            }
        }

        val score0 = modelScoreByIdx[0] ?: return null
        val fused0 = candidates[0].engineScore + w * score0
        var bestIdx = 0
        var bestFused = fused0
        for (group in groups) {
            for (idx in group.memberIndices) {
                if (idx == 0) continue
                val cand = candidates[idx]
                if (cand.text in demotedWords) continue
                val mScore = modelScoreByIdx[idx] ?: continue
                val fused = cand.engineScore + w * mScore
                if (fused > bestFused) {
                    bestFused = fused
                    bestIdx = idx
                }
            }
        }
        val winnerIdx = if (bestIdx != 0 && bestFused - fused0 > tau) bestIdx else 0
        return RerankResult(
            winningIndex = winnerIdx,
            winningText = candidates[winnerIdx].text,
            groupCount = groups.size
        )
    }
}

/**
 * A Stage 1 full-length candidate carrying its own decoded per-syllable Zhuyin readings
 * (with `?` on untyped tones) for cross-reading Stage 2 ONNX reranking.
 */
data class RerankCandidate(
    val text: String,
    val readings: List<String>,
    val engineScore: Double
)

/**
 * Result of multi-reading Stage 2 reranking.
 */
data class RerankResult(
    val winningIndex: Int,
    val winningText: String,
    val groupCount: Int
)

/**
 * A group of candidate indices sharing identical per-syllable Zhuyin [readings].
 */
data class ReadingGroup(
    val readings: List<String>,
    val memberIndices: List<Int>
)
