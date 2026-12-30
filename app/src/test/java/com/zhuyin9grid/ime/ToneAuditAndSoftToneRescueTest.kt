package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for:
 * 1. Row 1 tone keys (`ˇ`, `ˋ`, `ˊ`, `˙`) NEVER expand via AdaptiveHitbox onto Row 2 consonants.
 * 2. Toneless 41-key "ㄉㄢㄕㄨㄣㄔㄤㄉㄨㄋㄜ" decodes cleanly to "但順暢度呢" at #1.
 * 3. Soft-tone rescue: "ㄉㄢˋㄕˋㄕㄨㄣˋㄔㄤˊㄉㄨˋㄋㄜ˙" (wrong tone ˊ on ㄔㄤ)
 *    still rescues "但是順暢度呢" cleanly.
 * 4. Typing "ㄉㄢˋㄕˋ" followed by toneless "ㄨㄣㄔㄤ" keeps raw display strictly
 *    "ㄉㄢˋㄕˋㄨㄣㄔㄤ" with zero auto-inserted tones on subsequent syllables.
 */
class ToneAuditAndSoftToneRescueTest {

    private class FakeLookup(
        rows: List<DictHit>,
        private val layout: ZhuyinLayoutPreset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11,
        private val bigrams: Map<Pair<String, String>, Double> = emptyMap()
    ) : DictLookup {
        private val entries = rows.map { hit ->
            val base = hit.reading.filter { it !in "ˊˇˋ˙ˉ" }
            Triple(hit, base, layout.encodeZhuyin(base))
        }.sortedByDescending { it.first.freq }

        override fun queryByGridCode(code: String, limit: Int): List<DictHit> =
            entries.filter { it.third == code }.take(limit).map { it.first }

        override fun queryByBaseReading(baseReading: String, limit: Int): List<DictHit> =
            entries.filter { it.second == baseReading }.take(limit).map { it.first }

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

    @Test
    fun adaptiveHitboxNeverExpandsRow1ToneKeysOntoRow2Consonants() {
        // Row 1 tone keys sit directly above Row 2 consonants (ˇ above ㄍ, ˋ above ㄐ, ˊ above ㄗ)
        val keys = listOf(
            KeyBounds("ˇ", 200f, 0f, 300f, 100f),
            KeyBounds("ˋ", 300f, 0f, 400f, 100f),
            KeyBounds("ˊ", 500f, 0f, 600f, 100f),
            KeyBounds("˙", 600f, 0f, 700f, 100f),
            KeyBounds("ㄍ", 200f, 102f, 300f, 202f),
            KeyBounds("ㄐ", 300f, 102f, 400f, 202f),
            KeyBounds("ㄗ", 500f, 102f, 600f, 202f)
        )
        // Even if all tone keys are passed in predictedNextKeyIds, tapping near the TOP
        // edge of Row 2 consonants (2px inside Row 2, within 4px bias margin of Row 1)
        // MUST hit the Row 2 consonant — NEVER get sucked up into Row 1 tone keys!
        val predictedTones = setOf("ˇ", "ˋ", "ˊ", "˙")
        assertEquals(
            "ㄍ",
            AdaptiveHitbox.findKeyIdAt(keys, 250f, 104f, predictedTones, biasMarginPx = 12f, enabled = true)
        )
        assertEquals(
            "ㄐ",
            AdaptiveHitbox.findKeyIdAt(keys, 350f, 104f, predictedTones, biasMarginPx = 12f, enabled = true)
        )
        assertEquals(
            "ㄗ",
            AdaptiveHitbox.findKeyIdAt(keys, 550f, 104f, predictedTones, biasMarginPx = 12f, enabled = true)
        )
        // Deliberate tap directly inside Row 1 tone key rect still hits the tone key
        assertEquals(
            "ˋ",
            AdaptiveHitbox.findKeyIdAt(keys, 350f, 50f, predictedTones, biasMarginPx = 12f, enabled = true)
        )
    }

    @Test
    fun tonelessDanShunChangDuNeDecodesCleanlyToTop1WithRealDbFrequencies() {
        // Uses exact raw frequencies from zhuyin_dict.db PLUS realistic competing bigrams
        // on the split path (但是->問, 問->長度) that previously pushed 但是問長度呢 to #1
        val dict = FakeLookup(
            rows = listOf(
                DictHit("但", "ㄉㄢˋ", 77_817),
                DictHit("但是", "ㄉㄢˋㄕˋ", 277_116),
                DictHit("問", "ㄨㄣˋ", 21_246),
                DictHit("順", "ㄕㄨㄣˋ", 7_373),
                DictHit("順暢", "ㄕㄨㄣˋㄔㄤˋ", 1_937), // boosted to 64_000 by ModernTaiwanLexicon
                DictHit("長度", "ㄔㄤˊㄉㄨˋ", 5_271),
                DictHit("度", "ㄉㄨˋ", 22_847),
                DictHit("呢", "ㄋㄜ˙", 46_402),
                // Safeguard words
                DictHit("答應", "ㄉㄚㄧㄥˋ", 45_000),
                DictHit("沒關係", "ㄇㄟˊㄍㄨㄢㄒㄧ", 105_000),
                DictHit("今天", "ㄐㄧㄣㄊㄧㄢ", 112_000)
            ),
            bigrams = mapOf(
                ("但是" to "問") to 1.8,
                ("問" to "長度") to 1.2
            )
        )
        val tokens = exactTokens("ㄉㄢㄕㄨㄣㄔㄤㄉㄨㄋㄜ")
        val composingText = ZhuyinEngine.formatSafeZhuyinPreview(tokens, ZhuyinLayoutPreset.HTC_TOUCHPAL_11)
        assertEquals("ㄉㄢㄕㄨㄣㄔㄤㄉㄨㄋㄜ", composingText)
        for (tone in listOf('ˊ', 'ˇ', 'ˋ', '˙')) {
            assertFalse("Composing text must contain zero auto-inserted tones, got $composingText", tone in composingText)
        }

        val engine = ZhuyinEngine(dictLookup = dict)
        val res = engine.query(tokens, useFullKeyboard = true).candidates
        assertTrue(res.isNotEmpty())
        val top = res.first()
        assertEquals("但順暢度呢", top.entry.word)
        // Verify ㄕㄨㄣ was kept as one syllable (NOT split into ㄕ + ㄨㄣ)
        assertTrue(
            "Expected syllable ㄕㄨㄣ in ${top.entry.syllables.map { it.phonetic }}",
            top.entry.syllables.any { it.phonetic == "ㄕㄨㄣ" }
        )
        // Verify legitimate multi-syllable words are completely unaffected
        assertEquals("答應", engine.query(exactTokens("ㄉㄚㄧㄥˋ"), useFullKeyboard = true).candidates.first().entry.word)
        assertEquals("沒關係", engine.query(exactTokens("ㄇㄟㄍㄨㄢㄒㄧ"), useFullKeyboard = true).candidates.first().entry.word)
        assertEquals("今天", engine.query(exactTokens("ㄐㄧㄣㄊㄧㄢ"), useFullKeyboard = true).candidates.first().entry.word)
    }

    @Test
    fun tonelessJinTianTianQiHasZeroAutoTonesAndRanksTop1() {
        val dict = FakeLookup(
            listOf(
                DictHit("今天", "ㄐㄧㄣㄊㄧㄢ", 95_000),
                DictHit("天氣", "ㄊㄧㄢㄑㄧˋ", 88_000),
                DictHit("今", "ㄐㄧㄣ", 25_000),
                DictHit("天", "ㄊㄧㄢ", 80_000),
                DictHit("氣", "ㄑㄧˋ", 20_000)
            )
        )
        val tokens = exactTokens("ㄐㄧㄣㄊㄧㄢㄊㄧㄢㄑㄧ")
        val composingText = ZhuyinEngine.formatSafeZhuyinPreview(tokens, ZhuyinLayoutPreset.HTC_TOUCHPAL_11)
        assertEquals("ㄐㄧㄣㄊㄧㄢㄊㄧㄢㄑㄧ", composingText)
        for (tone in listOf('ˊ', 'ˇ', 'ˋ', '˙')) {
            assertFalse("Composing text must contain zero auto-inserted tones", tone in composingText)
        }

        val engine = ZhuyinEngine(dictLookup = dict)
        val res = engine.query(tokens, useFullKeyboard = true).candidates
        assertEquals("今天天氣", res.first().entry.word)
    }

    @Test
    fun explicitPartialToneMuQianKeepsOnlyTypedToneAndRanksTop1() {
        val dict = FakeLookup(
            listOf(
                DictHit("目前", "ㄇㄨˋㄑㄧㄢˊ", 92_000),
                DictHit("木", "ㄇㄨˋ", 40_000),
                DictHit("前", "ㄑㄧㄢˊ", 60_000)
            )
        )
        val tokens = exactTokens("ㄇㄨㄑㄧㄢˊ")
        val composingText = ZhuyinEngine.formatSafeZhuyinPreview(tokens, ZhuyinLayoutPreset.HTC_TOUCHPAL_11)
        assertEquals("ㄇㄨㄑㄧㄢˊ", composingText)
        assertEquals(1, composingText.count { it == 'ˊ' })
        assertFalse("Must NOT auto-insert ˋ on ㄇㄨ", 'ˋ' in composingText)

        val engine = ZhuyinEngine(dictLookup = dict)
        val res = engine.query(tokens, useFullKeyboard = true).candidates
        assertEquals("目前", res.first().entry.word)
    }

    @Test
    fun softToneRescueFixesWrongToneOnChangInDanShiShunChangDuNe() {
        val dict = FakeLookup(
            listOf(
                DictHit("但是", "ㄉㄢˋㄕˋ", 98_000),
                DictHit("順", "ㄕㄨㄣˋ", 18_000),
                DictHit("順暢", "ㄕㄨㄣˋㄔㄤˋ", 64_000),
                DictHit("順暢度", "ㄕㄨㄣˋㄔㄤˋㄉㄨˋ", 52_000),
                DictHit("長度", "ㄔㄤˊㄉㄨˋ", 12_000),
                DictHit("長", "ㄔㄤˊ", 15_000),
                DictHit("度", "ㄉㄨˋ", 20_000),
                DictHit("呢", "ㄋㄜ˙", 75_000)
            )
        )
        val engine = ZhuyinEngine(dictLookup = dict)
        // User typed wrong tone ˊ on ㄔㄤ (ㄔㄤˊ instead of ㄔㄤˋ)
        val res = engine.query(
            exactTokens("ㄉㄢˋㄕˋㄕㄨㄣˋㄔㄤˊㄉㄨˋㄋㄜ˙"),
            useFullKeyboard = true
        ).candidates
        assertTrue(
            "Expected 但是順暢度呢 in candidates for soft-tone rescue, got ${res.map { it.entry.word }}",
            res.any { it.entry.word == "但是順暢度呢" }
        )
        assertEquals("但是順暢度呢", res.first().entry.word)
    }

    @Test
    fun rawTokenPreviewNeverAutoInsertsTonesOnSubsequentSyllables() {
        val tokens = exactTokens("ㄉㄢˋㄕˋㄨㄣㄔㄤ")
        val preview = ZhuyinEngine.formatSafeZhuyinPreview(tokens, ZhuyinLayoutPreset.HTC_TOUCHPAL_11)
        assertEquals("ㄉㄢˋㄕˋㄨㄣㄔㄤ", preview)
        // Verify no tones were injected after ㄨㄣ or ㄔㄤ
        assertFalse(preview.endsWith("ˋ"))
        assertFalse(preview.endsWith("ˊ"))
        assertFalse(preview.contains("ㄨㄣˋ"))
        assertFalse(preview.contains("ㄔㄤˊ"))
    }
}
