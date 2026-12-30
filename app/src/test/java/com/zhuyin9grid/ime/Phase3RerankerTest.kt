package com.zhuyin9grid.ime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Phase 3 pure-JVM unit tests for `Funmula/0c-sequence-d512` (`q4/`) reranker:
 * - JSON vocab/manifest parsing
 * - Exact `?` unknown-tone (tone id 0) & tone 1..5 encoding
 * - Exact tensor layout (`ids`, `bases`, `tones`, `types`, `positions`, `proj_pos`, `target_node`, `target_ids`)
 * - 64-character context truncation & UNK mapping
 * - Neutral-tolerant final syllable handling (only when final tone is known non-neutral)
 * - OOV candidate fallback (returns null -> caller retains Stage 1 default)
 * - Score fusion (`engineScore + w * modelScore`, margin `tau`), password bypass,
 *   Node-Override protection, and demoted-word protection.
 */
class Phase3RerankerTest {

    private val sampleVocabJson = """
        {
          "characters": ["公", "園", "元", "今", "天", "氣", "很", "好", "我", "們", "去"],
          "bases": ["ㄍㄨㄥ", "ㄩㄢ", "ㄉㄜ", "ㄑㄧ", "ㄓㄨㄥ", "ㄎㄠ"]
        }
    """.trimIndent()

    private val sampleManifestJson = """
        {
          "weight": 2.0,
          "margin": 0.0,
          "neutral_tolerant_last": ["ㄉㄜ"]
        }
    """.trimIndent()

    @Test
    fun parseJsonAndEncodeToneOptionalSyllables() {
        val spec = RerankerSpec.parseJson(sampleVocabJson, sampleManifestJson)
        assertEquals(8, spec.charToId['公'])
        assertEquals(9, spec.charToId['園'])
        assertEquals(2, spec.baseToId["ㄍㄨㄥ"])
        assertEquals(3, spec.baseToId["ㄩㄢ"])
        assertEquals(2.0, spec.weight, 1e-9)
        assertEquals(0.0, spec.margin, 1e-9)

        // Unknown tone `?` -> tone id 0
        assertEquals(2L to 0L, RerankerCore.encodeSyllable("ㄍㄨㄥ?", spec))
        // No tone mark -> first tone (1)
        assertEquals(2L to 1L, RerankerCore.encodeSyllable("ㄍㄨㄥ", spec))
        // Explicit tones 2..5
        assertEquals(3L to 2L, RerankerCore.encodeSyllable("ㄩㄢˊ", spec))
        assertEquals(3L to 3L, RerankerCore.encodeSyllable("ㄩㄢˇ", spec))
        assertEquals(3L to 4L, RerankerCore.encodeSyllable("ㄩㄢˋ", spec))
        assertEquals(4L to 5L, RerankerCore.encodeSyllable("ㄉㄜ˙", spec))
    }

    @Test
    fun tensorLayoutMatchesOfficialRankPyAndTruncates64CharContext() {
        val spec = RerankerSpec.parseJson(sampleVocabJson, sampleManifestJson)
        // Context "今天" (ids 11, 12), reading ["ㄍㄨㄥ", "ㄩㄢˊ"], candidate "公園" (ids 8, 9)
        val inp = RerankerCore.buildTensorInputs("今天", listOf("ㄍㄨㄥ", "ㄩㄢˊ"), "公園", spec)
        assertNotNull(inp)
        inp!!

        // head = [1, 11, 12, 2] (len 4), n = 2, out = 6, seqLen = 8
        assertEquals(8, inp.seqLen)
        assertEquals(2, inp.numSyllables)
        assertArrayEquals(longArrayOf(1, 11, 12, 2, 0, 0, 3, 8), inp.ids)
        assertArrayEquals(longArrayOf(0, 0, 0, 0, 2, 3, 0, 0), inp.bases)
        assertArrayEquals(longArrayOf(0, 0, 0, 0, 1, 2, 0, 0), inp.tones)
        assertArrayEquals(longArrayOf(0, 0, 0, 0, 1, 1, 0, 2), inp.types)
        assertArrayEquals(longArrayOf(0, 1, 2, 3, 4, 5, 6, 7), inp.positions)
        assertArrayEquals(longArrayOf(6, 7), inp.projPos)
        assertArrayEquals(longArrayOf(0, 1), inp.targetNode)
        // target_ids = candIds - 6 = [8 - 6, 9 - 6] = [2, 3]
        assertArrayEquals(longArrayOf(2, 3), inp.targetIds)

        // 80-char context must truncate to last 64 chars (head = 1 + 64 + 1 = 66, seqLen = 66 + 4 = 70)
        val longCtx = "今".repeat(40) + "天".repeat(40)
        val longInp = RerankerCore.buildTensorInputs(longCtx, listOf("ㄍㄨㄥ", "ㄩㄢˊ"), "公園", spec)
        assertNotNull(longInp)
        assertEquals(70, longInp!!.seqLen)
        // First 24 chars of last 64 are '今' (11), last 40 are '天' (12)
        assertEquals(11L, longInp.ids[1])
        assertEquals(12L, longInp.ids[64])
        assertEquals(RerankerSpec.SEP_ID, longInp.ids[65])

        // OOV character in context maps to UNK (4), does NOT fail
        val oovCtxInp = RerankerCore.buildTensorInputs("喵", listOf("ㄍㄨㄥ", "ㄩㄢˊ"), "公園", spec)
        assertNotNull(oovCtxInp)
        assertEquals(RerankerSpec.UNK_ID, oovCtxInp!!.ids[1])

        // OOV character in candidate MUST return null so caller retains Stage 1
        assertNull(RerankerCore.buildTensorInputs("今天", listOf("ㄍㄨㄥ", "ㄩㄢˊ"), "公喵", spec))
    }

    @Test
    fun neutralTolerantLastRespectsUnknownTonePolicy() {
        val spec = RerankerSpec.parseJson(sampleVocabJson, sampleManifestJson)
        // Known first tone on neutral-tolerant base -> returns neutral variant
        assertEquals(listOf("ㄍㄨㄥ", "ㄉㄜ˙"), RerankerCore.neutralTolerantVariant(listOf("ㄍㄨㄥ", "ㄉㄜ"), spec))
        // Unknown tone `?` -> already covers neutral tone -> returns null
        assertNull(RerankerCore.neutralTolerantVariant(listOf("ㄍㄨㄥ", "ㄉㄜ?"), spec))
        // Already neutral -> returns null
        assertNull(RerankerCore.neutralTolerantVariant(listOf("ㄍㄨㄥ", "ㄉㄜ˙"), spec))
    }

    @Test
    fun scoreFusionAndGuardrailsRespectPasswordNodeOverrideAndDemotedWords() {
        val cands = listOf("公元", "公園")
        val engScores = listOf(-7.0, -7.5)
        val modelScores = listOf(-6.2, -2.1)

        // Normal case: 公園 fused = -7.5 + 2*(-2.1) = -11.7 > 公元 -7.0 + 2*(-6.2) = -19.4 -> index 1
        assertEquals(
            1,
            RerankerCore.chooseBestIndex(cands, engScores, modelScores, w = 2.0, tau = 0.0)
        )

        // Password / no-personalized-learning -> MUST retain Stage 1 (index 0)
        assertEquals(
            0,
            RerankerCore.chooseBestIndex(
                cands, engScores, modelScores, w = 2.0, tau = 0.0,
                passwordOrNoLearning = true
            )
        )

        // Active Phase 1 Node Override -> MUST retain Stage 1 (index 0)
        assertEquals(
            0,
            RerankerCore.chooseBestIndex(
                cands, engScores, modelScores, w = 2.0, tau = 0.0,
                hasNodeOverrides = true
            )
        )

        // User-demoted word -> MUST NOT promote 公園
        assertEquals(
            0,
            RerankerCore.chooseBestIndex(
                cands, engScores, modelScores, w = 2.0, tau = 0.0,
                demotedWords = setOf("公園")
            )
        )

        // High margin tau blocks weak override
        assertEquals(
            0,
            RerankerCore.chooseBestIndex(cands, engScores, modelScores, w = 2.0, tau = 10.0)
        )
    }

    @Test
    fun buildToneOptionalReadingsMarksUntypedTonesWithQuestionMark() {
        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val syls = ZhuyinEngine.splitSyllables("ㄘㄞˋㄏㄣˇㄏㄠˇㄔ", 4, layout)!!
        val entry = DictEntry(
            word = "菜很好吃",
            zhuyin = "ㄘㄞˋㄏㄣˇㄏㄠˇㄔ",
            phoneticOnly = syls.joinToString("") { it.phonetic },
            t9Key = layout.encodeZhuyin(syls.joinToString("") { it.phonetic }),
            initialsKey = syls.joinToString("") { it.t9Key.take(1) },
            syllables = syls,
            lastTone = syls.last().tone,
            baseFreq = 50_000
        )
        val cand = Candidate(entry, MatchTier.VITERBI_SENTENCE, 0L, 9)
        // User typed: ㄘㄞ (no tone), ㄏㄣˇ (3rd tone), ㄏㄠ (no tone), ㄔˉ (1st tone)
        val tokens = listOf(
            InputToken.ExactSymbol('ㄘ'), InputToken.ExactSymbol('ㄞ'),
            InputToken.ExactSymbol('ㄏ'), InputToken.ExactSymbol('ㄣ'), InputToken.ToneAnchor(ZhuyinTone.THIRD),
            InputToken.ExactSymbol('ㄏ'), InputToken.ExactSymbol('ㄠ'),
            InputToken.ExactSymbol('ㄔ'), InputToken.ToneAnchor(ZhuyinTone.FIRST)
        )
        val readings = RerankerCore.buildToneOptionalReadings(tokens, cand, layout)
        assertEquals(listOf("ㄘㄞ?", "ㄏㄣˇ", "ㄏㄠ?", "ㄔ"), readings)
    }

    @Test
    fun multiReadingGroupingSplitsCrossReading9GridAndFusesScores() {
        val candidates = listOf(
            RerankCandidate("電器", listOf("ㄉㄧㄢ?", "ㄑㄧ?"), engineScore = -7.0),
            RerankCandidate("天氣", listOf("ㄊㄧㄢ?", "ㄑㄧ?"), engineScore = -7.4)
        )
        val invokedGroups = mutableListOf<Pair<List<String>, List<String>>>()
        val res = RerankerCore.rerankMultiReadingWithScorer(
            context = "今天外面",
            candidates = candidates,
            w = 2.0,
            tau = 0.0
        ) { _, groupReadings, groupTexts ->
            invokedGroups.add(groupReadings to groupTexts)
            when (groupReadings) {
                listOf("ㄉㄧㄢ?", "ㄑㄧ?") -> listOf(-6.0) // fused = -7.0 + 2*(-6.0) = -19.0
                listOf("ㄊㄧㄢ?", "ㄑㄧ?") -> listOf(-2.0) // fused = -7.4 + 2*(-2.0) = -11.4
                else -> null
            }
        }
        assertNotNull(res)
        assertEquals(2, res!!.groupCount)
        assertEquals(2, invokedGroups.size)
        assertEquals(1, res.winningIndex)
        assertEquals("天氣", res.winningText)
    }

    @Test
    fun multiReadingFastPathUsesSingleGroupForSameReadingCandidates() {
        val candidates = listOf(
            RerankCandidate("公元", listOf("ㄍㄨㄥ", "ㄩㄢˊ"), engineScore = -7.0),
            RerankCandidate("公園", listOf("ㄍㄨㄥ", "ㄩㄢˊ"), engineScore = -7.5)
        )
        var calls = 0
        val res = RerankerCore.rerankMultiReadingWithScorer(
            context = "今天天氣很好我們去",
            candidates = candidates,
            w = 2.0,
            tau = 0.0
        ) { _, groupReadings, groupTexts ->
            calls++
            assertEquals(listOf("ㄍㄨㄥ", "ㄩㄢˊ"), groupReadings)
            assertEquals(listOf("公元", "公園"), groupTexts)
            listOf(-6.2, -2.1)
        }
        assertNotNull(res)
        assertEquals(1, calls)
        assertEquals(1, res!!.groupCount)
        assertEquals(1, res.winningIndex)
        assertEquals("公園", res.winningText)
    }

    @Test
    fun multiReadingCapEnforcesMaxFourGroupsAndRetainsCandidateZero() {
        val candidates = listOf(
            RerankCandidate("電器", listOf("ㄉㄧㄢ?", "ㄑㄧ?"), engineScore = -7.0),
            RerankCandidate("天氣", listOf("ㄊㄧㄢ?", "ㄑㄧ?"), engineScore = -7.2),
            RerankCandidate("田七", listOf("ㄊㄧㄢˊ", "ㄑㄧ"), engineScore = -7.5),
            RerankCandidate("點起", listOf("ㄉㄧㄢˇ", "ㄑㄧˇ"), engineScore = -7.8),
            RerankCandidate("添起", listOf("ㄊㄧㄢ", "ㄑㄧˇ"), engineScore = -8.0),
            RerankCandidate("墊起", listOf("ㄉㄧㄢˋ", "ㄑㄧˇ"), engineScore = -8.2),
            RerankCandidate("天啟", listOf("ㄊㄧㄢ", "ㄑㄧˇ"), engineScore = -8.4)
        )
        val groups = RerankerCore.groupByReadings(candidates)
        assertEquals(4, groups.size)
        assertEquals(listOf(0), groups[0].memberIndices)
        assertEquals(listOf("ㄉㄧㄢ?", "ㄑㄧ?"), groups[0].readings)
        // Candidate 5 & 6 exceed 4-group cap (and 6-candidate cap) and must not be added as a 5th group
        assertEquals(4, groups.sumOf { it.memberIndices.size })

        // Guardrails: password, Node Override, and demotedWords prevent promotion
        assertNull(
            RerankerCore.rerankMultiReadingWithScorer(
                context = "今天外面",
                candidates = candidates.take(2),
                w = 2.0,
                tau = 0.0,
                passwordOrNoLearning = true
            ) { _, _, _ -> listOf(-1.0) }
        )
        assertNull(
            RerankerCore.rerankMultiReadingWithScorer(
                context = "今天外面",
                candidates = candidates.take(2),
                w = 2.0,
                tau = 0.0,
                hasNodeOverrides = true
            ) { _, _, _ -> listOf(-1.0) }
        )
        val demotedRes = RerankerCore.rerankMultiReadingWithScorer(
            context = "今天外面",
            candidates = candidates.take(2),
            w = 2.0,
            tau = 0.0,
            demotedWords = setOf("天氣")
        ) { _, r, _ -> if (r == listOf("ㄊㄧㄢ?", "ㄑㄧ?")) listOf(-1.0) else listOf(-6.0) }
        assertNotNull(demotedRes)
        assertEquals(0, demotedRes!!.winningIndex)
        assertEquals("電器", demotedRes.winningText)
    }

    @Test
    fun mixedTonelessAndTonedMuQianRanksCurrentlyFirst() {
        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val hits = listOf(
            DictHit("目前", "ㄇㄨˋㄑㄧㄢˊ", 87_697),
            DictHit("幕前", "ㄇㄨˋㄑㄧㄢˊ", 292),
            DictHit("母錢", "ㄇㄨˇㄑㄧㄢˊ", 188),
            DictHit("木", "ㄇㄨˋ", 17_155),
            DictHit("目", "ㄇㄨˋ", 16_611),
            DictHit("墓", "ㄇㄨˋ", 16_205),
            DictHit("牧", "ㄇㄨˋ", 6_420),
            DictHit("母", "ㄇㄨˇ", 3_858),
            DictHit("幕", "ㄇㄨˋ", 2_429),
            DictHit("前", "ㄑㄧㄢˊ", 10_931),
            DictHit("錢", "ㄑㄧㄢˊ", 12_005)
        )
        val lookup = object : DictLookup {
            override fun queryByGridCode(code: String, limit: Int): List<DictHit> = emptyList()
            override fun queryByBaseReading(baseReading: String, limit: Int): List<DictHit> =
                hits.filter { it.reading.filter { ch -> ch !in "ˊˇˋ˙ˉ" } == baseReading }
                    .sortedByDescending { it.freq }
                    .take(limit)
            override fun queryAssociations(firstChar: String, limit: Int): List<String> = emptyList()
            override fun totalCount(): Int = hits.size
            override fun currentMetaLayout(): String = ZhuyinEngineHolder.layoutMetaId(layout)
        }
        val engine = ZhuyinEngine(initialLayout = layout, dictLookup = lookup)
        val tokens = listOf(
            InputToken.ExactSymbol('ㄇ'),
            InputToken.ExactSymbol('ㄨ'),
            InputToken.ExactSymbol('ㄑ'),
            InputToken.ExactSymbol('ㄧ'),
            InputToken.ExactSymbol('ㄢ'),
            InputToken.ToneAnchor(ZhuyinTone.SECOND)
        )
        val result = engine.query(tokens = tokens, useFullKeyboard = true)
        assertEquals("目前", result.candidates.firstOrNull()?.entry?.word)
        val readings = RerankerCore.buildToneOptionalReadings(tokens, result.candidates.first(), layout)
        assertEquals(listOf("ㄇㄨ?", "ㄑㄧㄢˊ"), readings)
    }
}
