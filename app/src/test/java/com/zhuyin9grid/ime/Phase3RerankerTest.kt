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
}
