package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Unit & integration tests for the 4 high-ROI upgrades:
 *  - Upgrade 2: Trusted Dictionary Hit Gate (exact hits / learned words protected from neural flip;
 *    multi-word DAG contextual ambiguity still benefits when crossing swap margin gate).
 *  - Upgrade 3: 9-Grid Tone Boundary Anchor (6–12 char long sentences with 1–2 mid-sentence tone
 *    keys anchor word boundaries strictly and never starve tone-anchored words).
 *  - Upgrade 4: Invisible 5% Hitbox Inset (0%–20%, visual keycaps unchanged, coexists cleanly
 *    with TouchOffsetCalibrator ±7dp and Row 1 tone protection).
 */
class NeuralGateToneAnchorHitboxInsetTest {

    private class ControlledDictLookup(
        private val byBase: Map<String, List<DictHit>>,
        private val byGrid: Map<String, List<DictHit>>,
        private val neuralPairs: Map<Pair<String, String>, Double> = emptyMap(),
        private val contextWindowScores: Map<String, Double> = emptyMap(),
        private val layout: ZhuyinLayoutPreset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
    ) : DictLookup {
        override fun queryByGridCode(code: String, limit: Int): List<DictHit> =
            byGrid[code]?.take(limit) ?: emptyList()

        override fun queryByBaseReading(baseReading: String, limit: Int): List<DictHit> =
            byBase[baseReading]?.take(limit) ?: emptyList()

        override fun queryAssociations(firstChar: String, limit: Int): List<String> = emptyList()

        override fun neuralScore(prevWord: String, nextWord: String): Double =
            neuralPairs[prevWord to nextWord] ?: 0.0

        override fun neuralContextWindowScore(
            contextTokens: List<String>,
            candidateTokens: List<String>
        ): Double = contextWindowScores[candidateTokens.joinToString("")] ?: 0.0

        override fun totalCount(): Int =
            byBase.values.sumOf { it.size } + byGrid.values.sumOf { it.size }
        override fun currentMetaLayout(): String = ZhuyinEngineHolder.layoutMetaId(layout)
    }

    private fun toExactTokens(raw: String): List<InputToken> = raw.map { ch ->
        when (ch) {
            'ˊ' -> InputToken.ToneAnchor(ZhuyinTone.SECOND)
            'ˇ' -> InputToken.ToneAnchor(ZhuyinTone.THIRD)
            'ˋ' -> InputToken.ToneAnchor(ZhuyinTone.FOURTH)
            '˙' -> InputToken.ToneAnchor(ZhuyinTone.NEUTRAL)
            'ˉ' -> InputToken.ToneAnchor(ZhuyinTone.FIRST)
            else -> InputToken.ExactSymbol(ch)
        }
    }

    private fun toGridTokens(
        raw: String,
        layout: ZhuyinLayoutPreset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
    ): List<InputToken> {
        val out = ArrayList<InputToken>(raw.length)
        for (ch in raw) {
            when (ch) {
                'ˊ' -> out.add(InputToken.ToneAnchor(ZhuyinTone.SECOND))
                'ˇ' -> out.add(InputToken.ToneAnchor(ZhuyinTone.THIRD))
                'ˋ' -> out.add(InputToken.ToneAnchor(ZhuyinTone.FOURTH))
                '˙' -> out.add(InputToken.ToneAnchor(ZhuyinTone.NEUTRAL))
                'ˉ' -> out.add(InputToken.ToneAnchor(ZhuyinTone.FIRST))
                else -> {
                    val key = layout.symbolToKey[ch]
                        ?: error("Missing symbol $ch in $layout")
                    out.add(InputToken.Digit(key))
                }
            }
        }
        return out
    }

    // -------------------------------------------------------------------------
    // Upgrade 2: Trusted Dictionary Hit Gate
    // -------------------------------------------------------------------------

    @Test
    fun exactHighFreqDictHitIsNeverFlippedByNeuralScore() {
        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val lookup = ControlledDictLookup(
            byBase = mapOf(
                "ㄊㄧㄢㄑㄧ" to listOf(
                    DictHit("天氣", "ㄊㄧㄢㄑㄧˋ", 45_000),
                    DictHit("天契", "ㄊㄧㄢㄑㄧˋ", 28_000)
                )
            ),
            byGrid = mapOf(
                layout.encodeZhuyin("ㄊㄧㄢㄑㄧ") to listOf(
                    DictHit("天氣", "ㄊㄧㄢㄑㄧˋ", 45_000),
                    DictHit("天契", "ㄊㄧㄢㄑㄧˋ", 28_000)
                )
            ),
            // Even if neural strongly favors the lower-frequency homophone (+3.0 vs -3.0),
            // TrustedDictNeuralGate must protect the confident trusted dictionary #1!
            neuralPairs = mapOf(
                "今天" to "天契" to 3.0,
                "今天" to "天氣" to -3.0
            )
        )
        val engine = ZhuyinEngine(dictLookup = lookup, userFreqStore = InMemoryUserFrequencyStore(), initialLayout = layout)

        val exact41 = engine.query(
            tokens = toExactTokens("ㄊㄧㄢㄑㄧ"),
            previousCommittedWord = "今天",
            prevContext = "今天",
            useFullKeyboard = true
        )
        assertEquals("天氣", exact41.candidates.firstOrNull()?.entry?.word)

        val grid9 = engine.query(
            tokens = toGridTokens("ㄊㄧㄢㄑㄧ", layout),
            previousCommittedWord = "今天",
            prevContext = "今天",
            useFullKeyboard = false
        )
        assertEquals("天氣", grid9.candidates.firstOrNull()?.entry?.word)
    }

    @Test
    fun userLearnedExactWordIsProtectedFromNeuralFlip() {
        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val store = InMemoryUserFrequencyStore()
        // Equal base frequencies -> normally ambiguous, but user explicitly learned "公圓"
        store.recordSelection("公圓", "ㄍㄨㄥㄩㄢˊ", isExplicitCorrection = true)
        val lookup = ControlledDictLookup(
            byBase = mapOf(
                "ㄍㄨㄥㄩㄢ" to listOf(
                    DictHit("公圓", "ㄍㄨㄥㄩㄢˊ", 10_000),
                    DictHit("公元", "ㄍㄨㄥㄩㄢˊ", 10_000)
                )
            ),
            byGrid = emptyMap(),
            neuralPairs = mapOf(
                "去" to "公元" to 3.0,
                "去" to "公圓" to -3.0
            )
        )
        val engine = ZhuyinEngine(dictLookup = lookup, userFreqStore = store, initialLayout = layout)
        val res = engine.query(
            tokens = toExactTokens("ㄍㄨㄥㄩㄢ"),
            previousCommittedWord = "去",
            prevContext = "去",
            useFullKeyboard = true
        )
        assertEquals("公圓", res.candidates.firstOrNull()?.entry?.word)
    }

    @Test
    fun multiWordDagContextAmbiguityBenefitsFromNeuralWhenClearingMarginGate() {
        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val lookup = ControlledDictLookup(
            byBase = mapOf(
                "ㄨㄛㄇㄣ" to listOf(DictHit("我們", "ㄨㄛˇㄇㄣ˙", 100_000)),
                "ㄑㄩ" to listOf(DictHit("去", "ㄑㄩˋ", 90_000)),
                "ㄍㄨㄥㄩㄢ" to listOf(
                    DictHit("公元", "ㄍㄨㄥㄩㄢˊ", 20_000),
                    DictHit("公園", "ㄍㄨㄥㄩㄢˊ", 19_500)
                )
            ),
            byGrid = emptyMap(),
            // Multi-word sentence "我們去公園" vs "我們去公元" is a near-tie in unigram freq;
            // strong context-window neural signal clears DAG_NEURAL_SWAP_MARGIN (0.35) -> wins!
            contextWindowScores = mapOf(
                "我們去公園" to 2.2,
                "我們去公元" to 0.0
            )
        )
        val engine = ZhuyinEngine(dictLookup = lookup, userFreqStore = InMemoryUserFrequencyStore(), initialLayout = layout)
        val res = engine.query(
            tokens = toExactTokens("ㄨㄛㄇㄣㄑㄩㄍㄨㄥㄩㄢ"),
            previousCommittedWord = "散步",
            prevContext = "散步",
            useFullKeyboard = true
        )
        assertEquals("我們去公園", res.candidates.firstOrNull()?.entry?.word)

        // Direct unit check of TrustedDictNeuralGate swap margin gate:
        assertFalse(TrustedDictNeuralGate.passesDagSwapMarginGate(10.20, 10.00))
        assertTrue(TrustedDictNeuralGate.passesDagSwapMarginGate(10.40, 10.00))
        assertTrue(
            TrustedDictNeuralGate.shouldSuppressDagContextRerank(
                top1IsDirectSingleSegment = true,
                top1HasZeroSpatialPenalty = true,
                top1StatScore = -4.0,
                top2StatScore = -5.5,
                top1UserLearned = false
            )
        )
        assertFalse(
            TrustedDictNeuralGate.shouldSuppressDagContextRerank(
                top1IsDirectSingleSegment = false,
                top1HasZeroSpatialPenalty = true,
                top1StatScore = -4.0,
                top2StatScore = -5.5,
                top1UserLearned = false
            )
        )
    }

    // -------------------------------------------------------------------------
    // Upgrade 3: 9-Grid Tone Boundary Anchor (6-12 char long sentences)
    // -------------------------------------------------------------------------

    @Test
    fun nineGridToneAnchorEnforcesHardBoundaryAndNeverStarvesToneAnchoredWord() {
        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val codeA = layout.encodeZhuyin("ㄐㄧㄣㄊㄧㄢ")
        val codeB = layout.encodeZhuyin("ㄊㄧㄢㄑㄧ")
        val codeC = layout.encodeZhuyin("ㄏㄣㄏㄠ")
        val codeD = layout.encodeZhuyin("ㄨㄛㄒㄧㄤㄑㄩ")
        val codeE = layout.encodeZhuyin("ㄍㄨㄥㄩㄢ")

        // Populate 15 higher-frequency 1st-tone decoys on codeB ahead of the 4th-tone "天氣"
        // to prove TONE_ANCHOR_EDGE_QUERY_LIMIT (40) retrieves the tone-anchored word cleanly.
        val decoys = (1..15).map { idx ->
            DictHit("干擾$idx", "ㄊㄧㄢㄑㄧ", 90_000 - idx * 100)
        }
        val byGrid = mapOf(
            codeA to listOf(DictHit("今天", "ㄐㄧㄣㄊㄧㄢ", 120_000)),
            codeB to (decoys + DictHit("天氣", "ㄊㄧㄢㄑㄧˋ", 25_000)),
            codeC to listOf(DictHit("很好", "ㄏㄣˇㄏㄠˇ", 80_000)),
            codeD to listOf(DictHit("我想去", "ㄨㄛˇㄒㄧㄤˇㄑㄩˋ", 60_000)),
            codeE to listOf(DictHit("公園", "ㄍㄨㄥㄩㄢˊ", 55_000)),
            // Cross-boundary decoy spanning across the tone anchor between 天氣ˋ and 很好
            (codeB + codeC) to listOf(DictHit("跨界假詞", "ㄊㄧㄢㄑㄧㄏㄣㄏㄠ", 999_999))
        )
        val lookup = ControlledDictLookup(
            byBase = emptyMap(),
            byGrid = byGrid,
            layout = layout
        )
        val engine = ZhuyinEngine(dictLookup = lookup, userFreqStore = InMemoryUserFrequencyStore(), initialLayout = layout)

        // 11-char long sentence with 2 explicit tone anchors:
        // 今天 | 天氣ˋ | 很好 | 我想去ˋ | 公園
        val tokens = toGridTokens("ㄐㄧㄣㄊㄧㄢㄊㄧㄢㄑㄧˋㄏㄣㄏㄠㄨㄛㄒㄧㄤㄑㄩˋㄍㄨㄥㄩㄢ", layout)
        val res = engine.query(tokens = tokens, useFullKeyboard = false)
        assertEquals("今天天氣很好我想去公園", res.candidates.firstOrNull()?.entry?.word)
        assertFalse(
            "Cross-boundary decoy must never appear across an explicit tone anchor",
            res.candidates.any { it.entry.word.contains("跨界假詞") }
        )
    }

    @Test
    fun nineGridLongSentencesWithRealSqliteDbRespectToneBoundaryAnchors() {
        val dbFile = listOf(
            File("src/main/assets/zhuyin_dict.db"),
            File("app/src/main/assets/zhuyin_dict.db")
        ).firstOrNull { it.exists() }
            ?: error("Cannot locate app/src/main/assets/zhuyin_dict.db")

        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val byGrid = HashMap<String, MutableList<DictHit>>(120_000)
        val pyScript = """
import sqlite3, sys
con = sqlite3.connect(sys.argv[1])
for w, r, gc, f in con.execute(
    "SELECT word, reading, grid_code, freq FROM entries ORDER BY freq DESC"
):
    sys.stdout.write(f"{w}\t{r}\t{gc}\t{f}\n")
""".trimIndent()
        val proc = ProcessBuilder("python3", "-c", pyScript, dbFile.absolutePath)
            .redirectErrorStream(false)
            .start()
        proc.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
                val p = line.split('\t')
                if (p.size < 4) continue
                val f = p[3].toIntOrNull() ?: continue
                byGrid.getOrPut(p[2]) { ArrayList(4) }.add(DictHit(p[0], p[1], f))
            }
        }
        assertEquals(0, proc.waitFor())

        val lookup = ControlledDictLookup(
            byBase = emptyMap(),
            byGrid = byGrid,
            layout = layout
        )
        val engine = ZhuyinEngine(dictLookup = lookup, userFreqStore = InMemoryUserFrequencyStore(), initialLayout = layout)

        // 6-char sentence with 1 mid-sentence tone anchor: 今天天氣ˋ很好
        val s6 = engine.query(
            tokens = toGridTokens("ㄐㄧㄣㄊㄧㄢㄊㄧㄢㄑㄧˋㄏㄣㄏㄠ", layout),
            useFullKeyboard = false
        )
        assertEquals("今天天氣很好", s6.candidates.firstOrNull()?.entry?.word)

        // 10-char sentence with 2 mid-sentence tone anchors: 今天天氣ˋ很好我想ˋ去公園
        val s10 = engine.query(
            tokens = toGridTokens("ㄐㄧㄣㄊㄧㄢㄊㄧㄢㄑㄧˋㄏㄣㄏㄠˇㄨㄛㄒㄧㄤㄑㄩㄍㄨㄥㄩㄢ", layout),
            useFullKeyboard = false
        )
        assertEquals("今天天氣很好我想去公園", s10.candidates.firstOrNull()?.entry?.word)
    }

    // -------------------------------------------------------------------------
    // Upgrade 4: Invisible 5% Hitbox Inset (0% - 20%)
    // -------------------------------------------------------------------------

    @Test
    fun invisible5PercentInsetRejectsEdgeGrazeAndHitsCore() {
        val keys = listOf(
            KeyBounds("ㄅ", 0f, 0f, 100f, 100f),
            KeyBounds("ㄉ", 100f, 0f, 200f, 100f)
        )

        // At 0% inset, an edge touch at x = 2f hits "ㄅ"
        assertEquals(
            "ㄅ",
            AdaptiveHitbox.findKeyIdAt(
                keys = keys, x = 2f, y = 50f,
                predictedNextKeyIds = emptySet(), biasMarginPx = 8f,
                enabled = true, insetFraction = 0f
            )
        )

        // At default 5% inset, the 5px outer border (0..5 and 95..100) is an invisible dead band:
        // edge graze at x = 2f or border graze at x = 98f returns null (never misfires neighbor!)
        assertNull(
            AdaptiveHitbox.findKeyIdAt(
                keys = keys, x = 2f, y = 50f,
                predictedNextKeyIds = emptySet(), biasMarginPx = 8f,
                enabled = true, insetFraction = 0.05f
            )
        )
        assertNull(
            AdaptiveHitbox.findKeyIdAt(
                keys = keys, x = 98f, y = 50f,
                predictedNextKeyIds = emptySet(), biasMarginPx = 8f,
                enabled = true, insetFraction = 0.05f
            )
        )
        // Normal tap inside the 90%x90% core (x = 50f, y = 50f or x = 10f, y = 50f) hits cleanly
        assertEquals(
            "ㄅ",
            AdaptiveHitbox.findKeyIdAt(
                keys = keys, x = 10f, y = 50f,
                predictedNextKeyIds = emptySet(), biasMarginPx = 8f,
                enabled = true, insetFraction = 0.05f
            )
        )
        assertEquals(
            "ㄉ",
            AdaptiveHitbox.findKeyIdAt(
                keys = keys, x = 150f, y = 50f,
                predictedNextKeyIds = emptySet(), biasMarginPx = 8f,
                enabled = true, insetFraction = 0.05f
            )
        )

        // At max 20% inset, x = 15f is inside the 20% dead band -> null; x = 25f -> hits "ㄅ"
        assertNull(
            AdaptiveHitbox.findKeyIdAt(
                keys = keys, x = 15f, y = 50f,
                predictedNextKeyIds = emptySet(), biasMarginPx = 8f,
                enabled = true, insetFraction = 0.20f
            )
        )
        assertEquals(
            "ㄅ",
            AdaptiveHitbox.findKeyIdAt(
                keys = keys, x = 25f, y = 50f,
                predictedNextKeyIds = emptySet(), biasMarginPx = 8f,
                enabled = true, insetFraction = 0.20f
            )
        )
    }

    @Test
    fun hitboxInsetCoexistsWithTouchOffsetCalibratorAndRow1ToneProtection() {
        val keys = listOf(
            // Row 1 tone key directly above Row 2 consonant
            KeyBounds("ˇ", 0f, 0f, 100f, 100f),
            KeyBounds("ㄊ", 0f, 100f, 100f, 200f)
        )
        // Calibrated personal offset shifts "ㄊ" down by +6px (within ±7dp)
        val offsets = mapOf("ㄊ" to (0f to 6f))
        // Tapping near top of shifted "ㄊ" (y = 112f, inside shifted [111..201]) hits "ㄊ"
        // and is NEVER hijacked upward by predicted Row 1 tone key "ˇ"
        assertEquals(
            "ㄊ",
            AdaptiveHitbox.findKeyIdAt(
                keys = keys,
                x = 50f,
                y = 112f,
                predictedNextKeyIds = setOf("ˇ"),
                biasMarginPx = 20f,
                enabled = true,
                keyOffsetsPx = offsets,
                insetFraction = 0.05f
            )
        )
        // 9-grid XML button local inset helper
        assertTrue(AdaptiveHitbox.isInsideViewInset(50f, 50f, 100, 100, 0.05f))
        assertFalse(AdaptiveHitbox.isInsideViewInset(3f, 50f, 100, 100, 0.05f))
        assertTrue(AdaptiveHitbox.isInsideViewInset(3f, 50f, 100, 100, 0f))
        assertFalse(AdaptiveHitbox.isInsideViewInset(18f, 50f, 100, 100, 0.20f))
    }
}
