package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for 41-key Spatial Soft-Key Whole-Sentence Viterbi decoding:
 * 1. Dead-center 55% core stability (primary only, zero neighbor alternatives).
 * 2. Border tap emits primary (0.0) + single closest adjacent Bopomofo neighbor,
 *    excluding non-Bopomofo action & tone keys.
 * 3. Whole-sentence valid-syllable typo rescue (e.g. 今天天氣很好, 不知道) ranks #1
 *    ahead of literal valid-syllable typos, with winning Viterbi reading preview,
 *    while preserving single-syllable safeguard.
 * 4. Toggle OFF strictly disables soft-key expansion and returns literal primary only.
 * 5. Performance sanity check on an 8-syllable all-border-tap sentence (no blowup).
 */
class SpatialSoftKeyViterbiTest {

    private class InMemoryDictLookup(
        rows: List<DictHit>,
        private val bigrams: Map<Pair<String, String>, Double> = emptyMap()
    ) : DictLookup {
        private val byBase: Map<String, List<DictHit>> = rows
            .groupBy { it.reading.filter { ch -> ch !in "ˊˇˋ˙ˉ" } }
            .mapValues { (_, list) -> list.sortedByDescending { it.freq } }

        override fun queryByGridCode(code: String, limit: Int): List<DictHit> = emptyList()

        override fun queryByBaseReading(baseReading: String, limit: Int): List<DictHit> =
            byBase[baseReading]?.take(limit) ?: emptyList()

        override fun queryAssociations(firstChar: String, limit: Int): List<String> = emptyList()

        override fun bigramScore(prevWord: String, nextWord: String): Double =
            bigrams[prevWord to nextWord] ?: 0.0

        override fun queryBigramNext(prevWord: String, limit: Int): List<Pair<String, Double>> =
            bigrams.entries.filter { it.key.first == prevWord }
                .sortedByDescending { it.value }
                .take(limit)
                .map { it.key.second to it.value }

        override fun totalCount(): Int = byBase.values.sumOf { it.size }
        override fun currentMetaLayout(): String = "HTC_11"
    }

    private fun build41KeyBounds(keyW: Float = 100f, keyH: Float = 110f, gapX: Float = 2f, gapY: Float = 4f): List<KeyBounds> {
        val rows = listOf(
            FullZhuyinLayout.ROW_1,
            FullZhuyinLayout.ROW_2,
            FullZhuyinLayout.ROW_3,
            FullZhuyinLayout.ROW_4
        )
        val list = ArrayList<KeyBounds>(47)
        for (r in rows.indices) {
            val top = r * (keyH + gapY)
            for (c in rows[r].indices) {
                val left = c * (keyW + gapX)
                list.add(KeyBounds(rows[r][c], left, top, left + keyW, top + keyH))
            }
        }
        // Bottom row: ?123, 。，, 中/英, space, ㄦ, ⌫, ↵
        val bTop = 4 * (keyH + gapY)
        list.add(KeyBounds("__123__", 0f, bTop, 120f, bTop + keyH))
        list.add(KeyBounds("__space__", 320f, bTop, 680f, bTop + keyH))
        list.add(KeyBounds("ㄦ", 682f, bTop, 782f, bTop + keyH))
        list.add(KeyBounds("__back__", 784f, bTop, 900f, bTop + keyH))
        list.add(KeyBounds("__enter__", 902f, bTop, 1018f, bTop + keyH))
        return list
    }

    private fun softToken(primary: Char, neighbor: Char, penalty: Double = -2.0): InputToken.ExactSymbol =
        InputToken.ExactSymbol(
            symbol = primary,
            alternatives = listOf(
                WeightedSymbol(primary, 0.0),
                WeightedSymbol(neighbor, penalty)
            )
        )

    @Test
    fun deadCenterTapProducesOnlyPrimarySymbol() {
        val keys = build41KeyBounds()
        val keyDa = keys.first { it.keyId == "ㄉ" }
        val cx = (keyDa.left + keyDa.right) * 0.5f
        val cy = (keyDa.top + keyDa.bottom) * 0.5f

        // Exact center and points inside inner 55% core (|dx| <= 27.5, |dy| <= 30.25)
        for ((dx, dy) in listOf(0f to 0f, 20f to 0f, -25f to 25f, 27f to -30f)) {
            val soft = SpatialSoftKeyResolver.resolve(
                keys = keys,
                tappedKey = keyDa,
                calibratedX = cx + dx,
                calibratedY = cy + dy,
                fuzzyCorrectionEnabled = true
            )
            assertEquals('ㄉ', soft.primary)
            assertEquals("Core tap ($dx, $dy) must emit only primary", 1, soft.alternatives.size)
            assertEquals(WeightedSymbol('ㄉ', 0.0), soft.alternatives[0])
            assertFalse(soft.hasNeighborAlternative)
        }
    }

    @Test
    fun borderTapProducesPrimaryAndClosestBopomofoNeighborExcludingActionAndToneKeys() {
        val keys = build41KeyBounds()
        // ㄉ sits at Row 1 Col 1; below it is ㄊ (Row 2 Col 1); right of it is ˇ (tone key, must be excluded!)
        val keyDa = keys.first { it.keyId == "ㄉ" }
        val cx = (keyDa.left + keyDa.right) * 0.5f
        val cy = (keyDa.top + keyDa.bottom) * 0.5f

        // Tap bottom border of ㄉ -> closest Bopomofo neighbor is ㄊ
        val bottomBorder = SpatialSoftKeyResolver.resolve(
            keys = keys,
            tappedKey = keyDa,
            calibratedX = cx,
            calibratedY = keyDa.bottom - 5f,
            fuzzyCorrectionEnabled = true
        )
        assertEquals('ㄉ', bottomBorder.primary)
        assertEquals(2, bottomBorder.alternatives.size)
        assertEquals(WeightedSymbol('ㄉ', 0.0), bottomBorder.alternatives[0])
        assertEquals('ㄊ', bottomBorder.alternatives[1].symbol)
        assertTrue(
            "Border penalty should be in [-3.2, -1.8], got ${bottomBorder.alternatives[1].spatialPenalty}",
            bottomBorder.alternatives[1].spatialPenalty in -3.2..-1.8
        )

        // Tap right edge of ㄉ next to tone key ˇ -> tone key ˇ must NEVER be emitted as neighbor
        val rightBorder = SpatialSoftKeyResolver.resolve(
            keys = keys,
            tappedKey = keyDa,
            calibratedX = keyDa.right - 2f,
            calibratedY = cy,
            fuzzyCorrectionEnabled = true
        )
        for (alt in rightBorder.alternatives) {
            assertTrue("Alternative ${alt.symbol} must be a Bopomofo symbol, never tone/action", ZhuyinLayout.isZhuyinSymbol(alt.symbol))
        }

        // Tap bottom-right edge of ㄥ next to __back__ and __enter__ -> non-Bopomofo action keys excluded
        val keyEng = keys.first { it.keyId == "ㄥ" }
        val engBottomRight = SpatialSoftKeyResolver.resolve(
            keys = keys,
            tappedKey = keyEng,
            calibratedX = keyEng.right - 3f,
            calibratedY = keyEng.bottom - 3f,
            fuzzyCorrectionEnabled = true
        )
        for (alt in engBottomRight.alternatives) {
            assertTrue("Action keys must never appear as alternatives", ZhuyinLayout.isZhuyinSymbol(alt.symbol))
        }

        // When fuzzyCorrectionEnabled is OFF, even a border tap returns ONLY primary
        val disabled = SpatialSoftKeyResolver.resolve(
            keys = keys,
            tappedKey = keyDa,
            calibratedX = cx,
            calibratedY = keyDa.bottom - 5f,
            fuzzyCorrectionEnabled = false
        )
        assertEquals(1, disabled.alternatives.size)
        assertEquals(WeightedSymbol('ㄉ', 0.0), disabled.alternatives[0])
    }

    @Test
    fun wholeSentenceValidSyllableTypoRescuedAndDisabledWhenToggleOff() {
        val dict = InMemoryDictLookup(
            rows = listOf(
                DictHit("今天", "ㄐㄧㄣㄊㄧㄢ", 95_000),
                DictHit("天氣", "ㄊㄧㄢㄑㄧˋ", 88_000),
                DictHit("電氣", "ㄉㄧㄢˋㄑㄧˋ", 600),
                DictHit("點起", "ㄉㄧㄢˇㄑㄧˇ", 300),
                DictHit("店", "ㄉㄧㄢˋ", 5_000),
                DictHit("電", "ㄉㄧㄢˋ", 12_000),
                DictHit("天", "ㄊㄧㄢ", 15_000),
                DictHit("氣", "ㄑㄧˋ", 8_000),
                DictHit("很好", "ㄏㄣˇㄏㄠˇ", 75_000),
                DictHit("很", "ㄏㄣˇ", 40_000),
                DictHit("好", "ㄏㄠˇ", 60_000),
                DictHit("不知道", "ㄅㄨˋㄓㄉㄠˋ", 120_000),
                DictHit("知道", "ㄓㄉㄠˋ", 90_000),
                DictHit("不", "ㄅㄨˋ", 80_000),
                DictHit("吃", "ㄔ", 20_000),
                DictHit("到", "ㄉㄠˋ", 50_000)
            ),
            bigrams = mapOf(
                ("今天" to "天氣") to 3.5,
                ("天氣" to "很好") to 3.2
            )
        )
        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11,
            dictLookup = dict
        )

        // Sentence 1: ㄐㄧㄣ ㄊㄧㄢ [ㄉ(0.0)/ㄊ(-2.0)]ㄧㄢ ㄑㄧˋ ㄏㄣˇ ㄏㄠˇ -> 今天天氣很好
        val weatherTokens = listOf(
            InputToken.ExactSymbol('ㄐ'), InputToken.ExactSymbol('ㄧ'), InputToken.ExactSymbol('ㄣ'),
            InputToken.ExactSymbol('ㄊ'), InputToken.ExactSymbol('ㄧ'), InputToken.ExactSymbol('ㄢ'),
            softToken('ㄉ', 'ㄊ', -2.0), InputToken.ExactSymbol('ㄧ'), InputToken.ExactSymbol('ㄢ'),
            InputToken.ExactSymbol('ㄑ'), InputToken.ExactSymbol('ㄧ'), InputToken.ToneAnchor(ZhuyinTone.FOURTH),
            InputToken.ExactSymbol('ㄏ'), InputToken.ExactSymbol('ㄣ'), InputToken.ToneAnchor(ZhuyinTone.THIRD),
            InputToken.ExactSymbol('ㄏ'), InputToken.ExactSymbol('ㄠ'), InputToken.ToneAnchor(ZhuyinTone.THIRD)
        )

        val rescued = engine.query(
            tokens = weatherTokens,
            enableFuzzyCorrection = true,
            useFullKeyboard = true
        )
        assertTrue("Should return candidates", rescued.candidates.isNotEmpty())
        assertEquals(
            "Rescued sentence 今天天氣很好 must rank #1 ahead of literal typo 今天電氣很好",
            "今天天氣很好",
            rescued.candidates.first().entry.word
        )
        assertEquals(
            "Composing preview reading should reflect winning Viterbi syllable sequence",
            "ㄐㄧㄣㄊㄧㄢㄊㄧㄢㄑㄧˋㄏㄣˇㄏㄠˇ",
            rescued.readings.first()
        )

        // Toggle OFF check: exact same tokens must stay 100% literal (今天電氣很好, NOT 今天天氣很好)
        val literal = engine.query(
            tokens = weatherTokens,
            enableFuzzyCorrection = false,
            useFullKeyboard = true
        )
        assertTrue("Literal query should still decode", literal.candidates.isNotEmpty())
        assertFalse(
            "When fuzzy toggle is OFF, must NOT rescue to 今天天氣很好",
            literal.candidates.any { it.entry.word == "今天天氣很好" }
        )
        assertEquals("今天電氣很好", literal.candidates.first().entry.word)

        // Sentence 2: ㄅㄨˋ [ㄔ(0.0)/ㄓ(-2.0)] ㄉㄠˋ -> 不知道 beats literal 不吃到
        val dunnoTokens = listOf(
            InputToken.ExactSymbol('ㄅ'), InputToken.ExactSymbol('ㄨ'), InputToken.ToneAnchor(ZhuyinTone.FOURTH),
            softToken('ㄔ', 'ㄓ', -2.0),
            InputToken.ExactSymbol('ㄉ'), InputToken.ExactSymbol('ㄠ'), InputToken.ToneAnchor(ZhuyinTone.FOURTH)
        )
        val dunnoRescued = engine.query(
            tokens = dunnoTokens,
            enableFuzzyCorrection = true,
            useFullKeyboard = true
        )
        assertEquals("不知道", dunnoRescued.candidates.first().entry.word)

        val dunnoLiteral = engine.query(
            tokens = dunnoTokens,
            enableFuzzyCorrection = false,
            useFullKeyboard = true
        )
        assertFalse(
            "When fuzzy toggle is OFF, 不知道 must not appear for ㄅㄨˋㄔㄉㄠˋ",
            dunnoLiteral.candidates.any { it.entry.word == "不知道" }
        )
        assertEquals("不吃到", dunnoLiteral.candidates.first().entry.word)

        // Single-syllable safeguard: [ㄉ(0.0)/ㄊ(-2.0)]ㄧㄢˋ must keep primary 電 first
        val singleSylTokens = listOf(
            softToken('ㄉ', 'ㄊ', -2.0),
            InputToken.ExactSymbol('ㄧ'),
            InputToken.ExactSymbol('ㄢ'),
            InputToken.ToneAnchor(ZhuyinTone.FOURTH)
        )
        val singleRes = engine.query(
            tokens = singleSylTokens,
            enableFuzzyCorrection = true,
            useFullKeyboard = true
        )
        assertEquals("Single-syllable primary 電 must stay #1", "電", singleRes.candidates.first().entry.word)
    }

    @Test
    fun performanceSanity8SyllableAllSoftKeySentenceCompletesFast() {
        val dict = InMemoryDictLookup(
            rows = listOf(
                DictHit("今天", "ㄐㄧㄣㄊㄧㄢ", 95_000),
                DictHit("天氣", "ㄊㄧㄢㄑㄧˋ", 88_000),
                DictHit("真的", "ㄓㄣㄉㄜ˙", 90_000),
                DictHit("很好", "ㄏㄣˇㄏㄠˇ", 75_000),
                DictHit("電氣", "ㄉㄧㄢˋㄑㄧˋ", 600),
                DictHit("今", "ㄐㄧㄣ", 10_000),
                DictHit("天", "ㄊㄧㄢ", 15_000),
                DictHit("氣", "ㄑㄧˋ", 8_000),
                DictHit("真", "ㄓㄣ", 12_000),
                DictHit("的", "ㄉㄜ˙", 95_000),
                DictHit("很", "ㄏㄣˇ", 40_000),
                DictHit("好", "ㄏㄠˇ", 60_000)
            )
        )
        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11,
            dictLookup = dict
        )

        // 8 syllables (20 phonetic symbols), EVERY SINGLE symbol carries a border neighbor!
        val tokens = listOf(
            softToken('ㄐ', 'ㄑ', -2.2), softToken('ㄧ', 'ㄨ', -2.4), softToken('ㄣ', 'ㄤ', -2.3),
            softToken('ㄊ', 'ㄉ', -2.1), softToken('ㄧ', 'ㄨ', -2.4), softToken('ㄢ', 'ㄣ', -2.2),
            softToken('ㄉ', 'ㄊ', -2.0), softToken('ㄧ', 'ㄨ', -2.5), softToken('ㄢ', 'ㄣ', -2.3),
            softToken('ㄑ', 'ㄐ', -2.2), softToken('ㄧ', 'ㄨ', -2.4), InputToken.ToneAnchor(ZhuyinTone.FOURTH),
            softToken('ㄓ', 'ㄔ', -2.1), softToken('ㄣ', 'ㄢ', -2.3),
            softToken('ㄉ', 'ㄊ', -2.1), softToken('ㄜ', 'ㄛ', -2.4), InputToken.ToneAnchor(ZhuyinTone.NEUTRAL),
            softToken('ㄏ', 'ㄎ', -2.2), softToken('ㄣ', 'ㄤ', -2.3), InputToken.ToneAnchor(ZhuyinTone.THIRD),
            softToken('ㄏ', 'ㄎ', -2.2), softToken('ㄠ', 'ㄡ', -2.4), InputToken.ToneAnchor(ZhuyinTone.THIRD)
        )

        // Warmup once
        val warmup = engine.query(tokens = tokens, enableFuzzyCorrection = true, useFullKeyboard = true)
        assertEquals("今天天氣真的很好", warmup.candidates.first().entry.word)

        // Measure 10 uncached runs (invalidate cache between iterations)
        val startNs = System.nanoTime()
        repeat(10) {
            engine.invalidateCache()
            val r = engine.query(tokens = tokens, enableFuzzyCorrection = true, useFullKeyboard = true)
            assertEquals("今天天氣真的很好", r.candidates.first().entry.word)
        }
        val avgMs = (System.nanoTime() - startNs) / 10_000_000.0
        println("8-syllable all-soft-key Viterbi avg decode: ${"%.2f".format(avgMs)} ms")
        assertTrue("8-syllable soft-key decode should be fast (< 50ms on JVM), got ${avgMs}ms", avgMs < 50.0)
    }
}
