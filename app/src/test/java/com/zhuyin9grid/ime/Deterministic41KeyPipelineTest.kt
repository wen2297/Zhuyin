package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Broad generalization regression suite for Route 1 Cleanup:
 * Deterministic Greedy Longest-Valid-Syllable Segmentation & Strict Tiered Decoding Pipeline.
 *
 * Covers ALL 9 required test groups:
 * 1. "ㄉㄢㄕㄨㄣㄔㄤㄉㄨㄋㄜ" -> 5 syllables [ㄉㄢ, ㄕㄨㄣ, ㄔㄤ, ㄉㄨ, ㄋㄜ], #1 = "但順暢度呢", zero auto-tones.
 * 2. "ㄐㄧㄣㄊㄧㄢㄓㄨㄤㄎㄨㄤ" -> 4 syllables, #1 = "今天狀況".
 * 3. "ㄔㄨㄢㄊㄨㄥㄨㄣㄏㄨㄚ" -> 4 syllables, #1 = "傳統文化".
 * 4. "ㄕㄨㄤㄈㄤㄉㄡㄎㄜㄧ" -> 5 syllables, #1 = "雙方都可以".
 * 5. "ㄓㄨㄢㄧㄝㄉㄜ" -> 3 syllables, #1 = "專業的".
 * 6. "ㄇㄨㄑㄧㄢˊ" -> "目前"; "ㄩˋㄆㄢˋ" -> "預判"; "ㄗㄣㄇㄜㄏㄨㄟㄓㄜㄧㄤ" -> "怎麼會這樣".
 * 7. Out-of-order fallback: "ㄛㄨˇ" -> "我", "ㄠㄏˇ" -> "好", "ㄊㄢㄧ" -> "天".
 * 8. 41-key abbreviation (Tier 4): "ㄋㄏ" -> "你好", "ㄅㄓㄉ" -> "不知道".
 * 9. 9-grid untouched: "ㄉㄜ" -> 的/得/地, "ㄊㄚ" -> 他/她/它 (zero abbreviation),
 *    plus widened 65% dead-center core lock zone in SpatialSoftKeyResolver.
 */
class Deterministic41KeyPipelineTest {

    private class PipelineDictLookup(
        rows: List<DictHit>,
        private val layout: ZhuyinLayoutPreset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11,
        private val bigrams: Map<Pair<String, String>, Double> = emptyMap()
    ) : DictLookup {
        private data class Row(val hit: DictHit, val base: String, val grid: String, val initials: String)

        private val entries = rows.map { hit ->
            val base = hit.reading.filter { it !in "ˊˇˋ˙ˉ" }
            val syls = ZhuyinEngine.splitSyllables(hit.reading, hit.word.codePointCount(0, hit.word.length), layout)
            val initials = syls?.joinToString("") { it.phonetic.take(1) }.orEmpty()
            Row(hit, base, layout.encodeZhuyin(base), initials)
        }.sortedByDescending { it.hit.freq }

        override fun queryByGridCode(code: String, limit: Int): List<DictHit> =
            entries.filter { it.grid == code }.take(limit).map { it.hit }

        override fun queryByBaseReading(baseReading: String, limit: Int): List<DictHit> =
            entries.filter { it.base == baseReading }.take(limit).map { it.hit }

        override fun queryByInitialsReading(initials: String, limit: Int): List<DictHit> =
            entries.filter { it.initials == initials }.take(limit).map { it.hit }

        override fun queryAssociations(firstChar: String, limit: Int): List<String> = emptyList()
        override fun bigramScore(prevWord: String, nextWord: String): Double =
            bigrams[prevWord to nextWord] ?: 0.0
        override fun totalCount(): Int = entries.size
        override fun currentMetaLayout(): String = ZhuyinEngineHolder.layoutMetaId(layout)
    }

    private fun exactTokens(text: String): List<InputToken> = text.map { ch ->
        when (ch) {
            'ˊ' -> InputToken.ToneAnchor(ZhuyinTone.SECOND)
            'ˇ' -> InputToken.ToneAnchor(ZhuyinTone.THIRD)
            'ˋ' -> InputToken.ToneAnchor(ZhuyinTone.FOURTH)
            '˙' -> InputToken.ToneAnchor(ZhuyinTone.NEUTRAL)
            'ˉ' -> InputToken.ToneAnchor(ZhuyinTone.FIRST)
            else -> InputToken.ExactSymbol(ch)
        }
    }

    private fun buildEngine(): ZhuyinEngine {
        val rows = listOf(
            // Group 1: ㄉㄢㄕㄨㄣㄔㄤㄉㄨㄋㄜ (with high-freq trap words 但是 + 問 + 長度)
            DictHit("但", "ㄉㄢˋ", 77_817),
            DictHit("但是", "ㄉㄢˋㄕˋ", 277_116),
            DictHit("問", "ㄨㄣˋ", 21_246),
            DictHit("順", "ㄕㄨㄣˋ", 7_373),
            DictHit("順暢", "ㄕㄨㄣˋㄔㄤˋ", 1_937),
            DictHit("長度", "ㄔㄤˊㄉㄨˋ", 5_271),
            DictHit("度", "ㄉㄨˋ", 22_847),
            DictHit("呢", "ㄋㄜ˙", 46_402),
            // Group 2: 今天狀況 (with trap ㄓ + ㄨㄤ)
            DictHit("今天", "ㄐㄧㄣㄊㄧㄢ", 112_000),
            DictHit("狀況", "ㄓㄨㄤˋㄎㄨㄤˋ", 68_000),
            DictHit("之", "ㄓ", 120_000),
            DictHit("忘", "ㄨㄤˋ", 45_000),
            // Group 3: 傳統文化 (with trap ㄔ + ㄨㄢ)
            DictHit("傳統", "ㄔㄨㄢˊㄊㄨㄥˇ", 72_000),
            DictHit("文化", "ㄨㄣˊㄏㄨㄚˋ", 88_000),
            DictHit("吃", "ㄔ", 110_000),
            DictHit("玩", "ㄨㄢˊ", 75_000),
            // Group 4: 雙方都可以 (with trap ㄕ + ㄨㄤ)
            DictHit("雙方", "ㄕㄨㄤㄈㄤ", 66_000),
            DictHit("都", "ㄉㄡ", 115_000),
            DictHit("可以", "ㄎㄜˇㄧˇ", 110_000),
            DictHit("是", "ㄕˋ", 120_000),
            // Group 5: 專業的 (with trap ㄓ + ㄨㄢ)
            DictHit("專業", "ㄓㄨㄢㄧㄝˋ", 78_000),
            DictHit("的", "ㄉㄜ˙", 120_000),
            DictHit("得", "ㄉㄜˊ", 50_000),
            DictHit("地", "ㄉㄧˋ", 40_000),
            // Group 6: 目前, 預判, 怎麼會這樣
            DictHit("目前", "ㄇㄨˋㄑㄧㄢˊ", 92_000),
            DictHit("預判", "ㄩˋㄆㄢˋ", 42_000),
            DictHit("怎麼", "ㄗㄣˇㄇㄜ˙", 105_000),
            DictHit("會", "ㄏㄨㄟˋ", 110_000),
            DictHit("這樣", "ㄓㄜˋㄧㄤˋ", 95_000),
            DictHit("怎麼會這樣", "ㄗㄣˇㄇㄜ˙ㄏㄨㄟˋㄓㄜˋㄧㄤˋ", 48_000),
            // Group 7: Out-of-order
            DictHit("我", "ㄨㄛˇ", 120_000),
            DictHit("喔", "ㄛ", 3_000),
            DictHit("五", "ㄨˇ", 15_000),
            DictHit("好", "ㄏㄠˇ", 95_000),
            DictHit("天", "ㄊㄧㄢ", 80_000),
            DictHit("談", "ㄊㄢˊ", 12_000),
            DictHit("一", "ㄧ", 100_000),
            // Group 8: 41-key abbreviation
            DictHit("你好", "ㄋㄧˇㄏㄠˇ", 110_000),
            DictHit("不知道", "ㄅㄨˋㄓㄉㄠˋ", 110_000),
            // Group 9: 9-grid
            DictHit("他", "ㄊㄚ", 105_000),
            DictHit("她", "ㄊㄚ", 80_000),
            DictHit("它", "ㄊㄚ", 45_000),
            DictHit("電腦", "ㄉㄧㄢˋㄋㄠˇ", 80_000),
            DictHit("台北", "ㄊㄞˊㄅㄟˇ", 85_000)
        )
        return ZhuyinEngine(
            dictLookup = PipelineDictLookup(
                rows = rows,
                bigrams = mapOf(
                    ("但是" to "問") to 3.5,
                    ("問" to "長度") to 3.0
                )
            )
        )
    }

    @Test
    fun group1To5DeterministicLongestValidSyllableSegmentationAndDecoding() {
        val engine = buildEngine()

        // 1. ㄉㄢㄕㄨㄣㄔㄤㄉㄨㄋㄜ -> 5 syllables, 但順暢度呢 #1, zero auto-tones
        val seg1 = ValidSyllables.segmentGreedyLongest("ㄉㄢㄕㄨㄣㄔㄤㄉㄨㄋㄜ")!!
        assertEquals(listOf("ㄉㄢ", "ㄕㄨㄣ", "ㄔㄤ", "ㄉㄨ", "ㄋㄜ"), seg1.map { it.reading })
        val tok1 = exactTokens("ㄉㄢㄕㄨㄣㄔㄤㄉㄨㄋㄜ")
        val preview1 = ZhuyinEngine.formatSafeZhuyinPreview(tok1, ZhuyinLayoutPreset.HTC_TOUCHPAL_11)
        assertEquals("ㄉㄢㄕㄨㄣㄔㄤㄉㄨㄋㄜ", preview1)
        assertTrue(listOf('ˊ', 'ˇ', 'ˋ', '˙').none { it in preview1 })
        val res1 = engine.query(tok1, useFullKeyboard = true).candidates
        assertEquals("但順暢度呢", res1.first().entry.word)
        assertFalse("但是問長度呢 must never be generated when ㄕㄨㄣ is contiguous", res1.any { it.entry.word == "但是問長度呢" })

        // 2. ㄐㄧㄣㄊㄧㄢㄓㄨㄤㄎㄨㄤ -> 4 syllables, 今天狀況 #1
        val seg2 = ValidSyllables.segmentGreedyLongest("ㄐㄧㄣㄊㄧㄢㄓㄨㄤㄎㄨㄤ")!!
        assertEquals(listOf("ㄐㄧㄣ", "ㄊㄧㄢ", "ㄓㄨㄤ", "ㄎㄨㄤ"), seg2.map { it.reading })
        assertEquals("今天狀況", engine.query(exactTokens("ㄐㄧㄣㄊㄧㄢㄓㄨㄤㄎㄨㄤ"), useFullKeyboard = true).candidates.first().entry.word)

        // 3. ㄔㄨㄢㄊㄨㄥㄨㄣㄏㄨㄚ -> 4 syllables, 傳統文化 #1
        val seg3 = ValidSyllables.segmentGreedyLongest("ㄔㄨㄢㄊㄨㄥㄨㄣㄏㄨㄚ")!!
        assertEquals(listOf("ㄔㄨㄢ", "ㄊㄨㄥ", "ㄨㄣ", "ㄏㄨㄚ"), seg3.map { it.reading })
        assertEquals("傳統文化", engine.query(exactTokens("ㄔㄨㄢㄊㄨㄥㄨㄣㄏㄨㄚ"), useFullKeyboard = true).candidates.first().entry.word)

        // 4. ㄕㄨㄤㄈㄤㄉㄡㄎㄜㄧ -> 5 syllables, 雙方都可以 #1
        val seg4 = ValidSyllables.segmentGreedyLongest("ㄕㄨㄤㄈㄤㄉㄡㄎㄜㄧ")!!
        assertEquals(listOf("ㄕㄨㄤ", "ㄈㄤ", "ㄉㄡ", "ㄎㄜ", "ㄧ"), seg4.map { it.reading })
        assertEquals("雙方都可以", engine.query(exactTokens("ㄕㄨㄤㄈㄤㄉㄡㄎㄜㄧ"), useFullKeyboard = true).candidates.first().entry.word)

        // 5. ㄓㄨㄢㄧㄝㄉㄜ -> 3 syllables, 專業的 #1
        val seg5 = ValidSyllables.segmentGreedyLongest("ㄓㄨㄢㄧㄝㄉㄜ")!!
        assertEquals(listOf("ㄓㄨㄢ", "ㄧㄝ", "ㄉㄜ"), seg5.map { it.reading })
        assertEquals("專業的", engine.query(exactTokens("ㄓㄨㄢㄧㄝㄉㄜ"), useFullKeyboard = true).candidates.first().entry.word)
    }

    @Test
    fun group6To9RegressionAndGuardrails() {
        val engine = buildEngine()

        // 6. 目前, 預判, 怎麼會這樣
        assertEquals("目前", engine.query(exactTokens("ㄇㄨㄑㄧㄢˊ"), useFullKeyboard = true).candidates.first().entry.word)
        assertEquals("預判", engine.query(exactTokens("ㄩˋㄆㄢˋ"), useFullKeyboard = true).candidates.first().entry.word)
        assertEquals("怎麼會這樣", engine.query(exactTokens("ㄗㄣㄇㄜㄏㄨㄟㄓㄜㄧㄤ"), useFullKeyboard = true).candidates.first().entry.word)

        // 7. Out-of-order fallback (Tier 2)
        assertEquals("我", engine.query(exactTokens("ㄛㄨˇ"), useFullKeyboard = true).candidates.first().entry.word)
        assertEquals("好", engine.query(exactTokens("ㄠㄏˇ"), useFullKeyboard = true).candidates.first().entry.word)
        assertEquals("天", engine.query(exactTokens("ㄊㄢㄧ"), useFullKeyboard = true).candidates.first().entry.word)

        // 8. 41-key abbreviation (Tier 4): only when full syllabification fails
        assertNull(ValidSyllables.segmentGreedyLongest("ㄋㄏ"))
        assertNull(ValidSyllables.segmentGreedyLongest("ㄅㄓㄉ"))
        assertEquals("你好", engine.query(exactTokens("ㄋㄏ"), useFullKeyboard = true, enable41KeyAbbreviation = true).candidates.first().entry.word)
        assertEquals("不知道", engine.query(exactTokens("ㄅㄓㄉ"), useFullKeyboard = true, enable41KeyAbbreviation = true).candidates.first().entry.word)

        // 9. 9-grid untouched (zero abbreviation)
        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val de9 = engine.queryKeyCodes(layout.encodeZhuyin("ㄉㄜ")).candidates
        assertTrue(de9.none { it.tier == MatchTier.INITIALS })
        assertTrue("的" in de9.map { it.entry.word })
        assertTrue("得" in de9.map { it.entry.word })

        val ta9 = engine.queryKeyCodes(layout.encodeZhuyin("ㄊㄚ")).candidates
        assertTrue(ta9.none { it.tier == MatchTier.INITIALS })
        assertTrue("他" in ta9.map { it.entry.word })
        assertTrue("她" in ta9.map { it.entry.word })
        assertTrue("它" in ta9.map { it.entry.word })
    }

    @Test
    fun widened65PercentDeadCenterCoreEmitsPrimaryOnly() {
        val keys = listOf(
            KeyBounds("ㄉ", 100f, 0f, 200f, 100f),
            KeyBounds("ㄊ", 100f, 100f, 200f, 200f)
        )
        // Center is (150, 50); 65% core covers |dx| <= 32.5, |dy| <= 32.5.
        // Offset (31, 31) was OUTSIDE old 55% core (27.5), now INSIDE 65% core -> primary only!
        val inside65 = SpatialSoftKeyResolver.resolve(
            keys = keys,
            tappedKey = keys[0],
            calibratedX = 181f,
            calibratedY = 81f,
            fuzzyCorrectionEnabled = true
        )
        assertEquals(1, inside65.alternatives.size)
        assertEquals('ㄉ', inside65.alternatives[0].symbol)

        // True border tap at y = 96 (dy = 46 > 32.5) still emits border neighbor ㄊ
        val border = SpatialSoftKeyResolver.resolve(
            keys = keys,
            tappedKey = keys[0],
            calibratedX = 150f,
            calibratedY = 96f,
            fuzzyCorrectionEnabled = true
        )
        assertEquals(2, border.alternatives.size)
        assertEquals('ㄊ', border.alternatives[1].symbol)
    }
}
