package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for 41-key Gboard-style out-of-order Bopomofo syllable canonicalization
 * ("注音亂序搶按容錯"), ensuring:
 * 1. ValidSyllables.canonicalizeOutOfOrder handles 2- and 3-symbol permutations correctly
 *    while returning null for already-in-order, duplicate-slot, or invalid combinations.
 * 2. 41-key mode seamlessly decodes single- and multi-syllable out-of-order inputs
 *    (ㄛㄨˇ -> 我, ㄛㄨ -> 我, ㄠㄏˇ -> 好, ㄊㄢㄧ -> 天, ㄧㄋˇㄠㄏˇ -> 你好,
 *    ㄐㄧㄣㄊㄢㄧㄊㄧㄢㄑㄧˋ -> 今天天氣).
 * 3. In-order multi-syllable words (ㄉㄚㄧㄥˋ -> 答應) are strictly preserved,
 *    and 41-key SuperZhuyin abbreviation (ㄋㄏ -> 你好) continues to work.
 * 4. 9-grid mode behavior is completely untouched (ㄉㄜ -> 的/得/地, ㄊㄚ -> 他/她/它).
 */
class OutOfOrderSyllableTest {

    private class InMemoryDictLookup(
        rows: List<DictHit>,
        private val layout: ZhuyinLayoutPreset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11,
        private val bigrams: Map<Pair<String, String>, Double> = emptyMap()
    ) : DictLookup {
        private data class Row(
            val hit: DictHit,
            val base: String,
            val grid: String,
            val initialsReading: String
        )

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
            entries.filter { it.initialsReading == initials }.take(limit).map { it.hit }

        override fun queryAssociations(firstChar: String, limit: Int): List<String> = emptyList()

        override fun bigramScore(prevWord: String, nextWord: String): Double =
            bigrams[prevWord to nextWord] ?: 0.0

        override fun queryBigramNext(prevWord: String, limit: Int): List<Pair<String, Double>> =
            bigrams.entries.filter { it.key.first == prevWord }
                .sortedByDescending { it.value }
                .take(limit)
                .map { it.key.second to it.value }

        override fun totalCount(): Int = entries.size
        override fun currentMetaLayout(): String = ZhuyinEngineHolder.layoutMetaId(layout)
    }

    private fun buildEngine(): ZhuyinEngine {
        val rows = listOf(
            // Core single chars
            DictHit("我", "ㄨㄛˇ", 120_000),
            DictHit("喔", "ㄛ", 3_000),
            DictHit("五", "ㄨˇ", 15_000),
            DictHit("好", "ㄏㄠˇ", 95_000),
            DictHit("天", "ㄊㄧㄢ", 80_000),
            DictHit("你", "ㄋㄧˇ", 110_000),
            DictHit("今", "ㄐㄧㄣ", 25_000),
            DictHit("氣", "ㄑㄧˋ", 20_000),
            DictHit("答", "ㄉㄚˊ", 12_000),
            DictHit("應", "ㄧㄥˋ", 18_000),
            DictHit("嗲", "ㄉㄧㄚ", 50),
            // 9-grid safeguard single chars
            DictHit("的", "ㄉㄜ˙", 200_000),
            DictHit("得", "ㄉㄜˊ", 50_000),
            DictHit("地", "ㄉㄧˋ", 40_000),
            DictHit("他", "ㄊㄚ", 100_000),
            DictHit("她", "ㄊㄚ", 70_000),
            DictHit("它", "ㄊㄚ", 40_000),
            // Multi-char phrases
            DictHit("你好", "ㄋㄧˇㄏㄠˇ", 90_000),
            DictHit("今天", "ㄐㄧㄣㄊㄧㄢ", 85_000),
            DictHit("天氣", "ㄊㄧㄢㄑㄧˋ", 65_000),
            DictHit("今天天氣", "ㄐㄧㄣㄊㄧㄢㄊㄧㄢㄑㄧˋ", 20_000),
            DictHit("答應", "ㄉㄚㄧㄥˋ", 45_000)
        )
        return ZhuyinEngine(
            dictLookup = InMemoryDictLookup(rows)
        )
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
    fun canonicalizeOutOfOrderValidPermutations() {
        assertEquals("ㄨㄛ", ValidSyllables.canonicalizeOutOfOrder("ㄛㄨ"))
        assertEquals("ㄏㄠ", ValidSyllables.canonicalizeOutOfOrder("ㄠㄏ"))
        assertEquals("ㄊㄧㄢ", ValidSyllables.canonicalizeOutOfOrder("ㄊㄢㄧ"))
        assertEquals("ㄊㄧㄢ", ValidSyllables.canonicalizeOutOfOrder("ㄧㄊㄢ"))
        assertEquals("ㄋㄧ", ValidSyllables.canonicalizeOutOfOrder("ㄧㄋ"))
    }

    @Test
    fun canonicalizeOutOfOrderRejectsInvalidAndInOrder() {
        // Already in order
        assertNull(ValidSyllables.canonicalizeOutOfOrder("ㄨㄛ"))
        assertNull(ValidSyllables.canonicalizeOutOfOrder("ㄏㄠ"))
        assertNull(ValidSyllables.canonicalizeOutOfOrder("ㄊㄧㄢ"))
        assertNull(ValidSyllables.canonicalizeOutOfOrder("ㄋㄧ"))
        // Two initials (must remain untouched for 41-key SuperZhuyin abbreviation)
        assertNull(ValidSyllables.canonicalizeOutOfOrder("ㄋㄏ"))
        assertNull(ValidSyllables.canonicalizeOutOfOrder("ㄅㄆ"))
        // Two finals
        assertNull(ValidSyllables.canonicalizeOutOfOrder("ㄚㄛ"))
        // Length out of range
        assertNull(ValidSyllables.canonicalizeOutOfOrder("ㄨ"))
        assertNull(ValidSyllables.canonicalizeOutOfOrder("ㄊㄧㄢㄧ"))
    }

    @Test
    fun singleSyllableOutOfOrderWithTone() {
        val engine = buildEngine()
        val wo = engine.query(exactTokens("ㄛㄨˇ"), useFullKeyboard = true).candidates
        assertTrue("Expected non-empty candidates for ㄛㄨˇ", wo.isNotEmpty())
        assertEquals("我", wo.first().entry.word)

        val hao = engine.query(exactTokens("ㄠㄏˇ"), useFullKeyboard = true).candidates
        assertTrue("Expected non-empty candidates for ㄠㄏˇ", hao.isNotEmpty())
        assertEquals("好", hao.first().entry.word)
    }

    @Test
    fun singleSyllableOutOfOrderToneless() {
        val engine = buildEngine()
        val wo = engine.query(exactTokens("ㄛㄨ"), useFullKeyboard = true).candidates
        assertTrue("Expected non-empty candidates for ㄛㄨ", wo.isNotEmpty())
        assertEquals("我", wo.first().entry.word)

        val tian = engine.query(exactTokens("ㄊㄢㄧ"), useFullKeyboard = true).candidates
        assertTrue("Expected non-empty candidates for ㄊㄢㄧ", tian.isNotEmpty())
        assertEquals("天", tian.first().entry.word)
    }

    @Test
    fun multiSyllableOutOfOrderNiHao() {
        val engine = buildEngine()
        val res = engine.query(exactTokens("ㄧㄋˇㄠㄏˇ"), useFullKeyboard = true).candidates
        assertTrue("Expected non-empty candidates for ㄧㄋˇㄠㄏˇ", res.isNotEmpty())
        assertEquals("你好", res.first().entry.word)
    }

    @Test
    fun multiSyllableOutOfOrderJinTianTianQi() {
        val engine = buildEngine()
        val res = engine.query(exactTokens("ㄐㄧㄣㄊㄢㄧㄊㄧㄢㄑㄧˋ"), useFullKeyboard = true).candidates
        assertTrue("Expected non-empty candidates for ㄐㄧㄣㄊㄢㄧㄊㄧㄢㄑㄧˋ", res.isNotEmpty())
        assertEquals("今天天氣", res.first().entry.word)
    }

    @Test
    fun safeguardInOrderWordAndAbbreviationPreserved() {
        val engine = buildEngine()
        // In-order ㄉㄚㄧㄥˋ must stay 答應 (never merge into 嗲)
        val daying = engine.query(exactTokens("ㄉㄚㄧㄥˋ"), useFullKeyboard = true).candidates
        assertTrue("Expected non-empty candidates for ㄉㄚㄧㄥˋ", daying.isNotEmpty())
        assertEquals("答應", daying.first().entry.word)
        assertFalse(daying.first().entry.word.contains("嗲"))

        // Two-initial abbreviation ㄋㄏ must still trigger 你好
        val nh = engine.query(exactTokens("ㄋㄏ"), useFullKeyboard = true, enable41KeyAbbreviation = true).candidates
        assertTrue(
            "Expected 你好 in 41-key abbreviation candidates for ㄋㄏ, got ${nh.map { it.entry.word }}",
            nh.any { it.entry.word == "你好" }
        )
    }

    @Test
    fun nineGridModeIsUntouched() {
        val engine = buildEngine()
        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val deCode = layout.encodeZhuyin("ㄉㄜ")
        val deWords = engine.queryKeyCodes(deCode).candidates.map { it.entry.word }
        assertTrue("Expected 的 in 9-grid ㄉㄜ candidates, got $deWords", "的" in deWords)
        assertTrue("Expected 得 in 9-grid ㄉㄜ candidates, got $deWords", "得" in deWords)

        val taCode = layout.encodeZhuyin("ㄊㄚ")
        val taWords = engine.queryKeyCodes(taCode).candidates.map { it.entry.word }
        assertTrue("Expected 他 in 9-grid ㄊㄚ candidates, got $taWords", "他" in taWords)
        assertTrue("Expected 她 in 9-grid ㄊㄚ candidates, got $taWords", "她" in taWords)
        assertTrue("Expected 它 in 9-grid ㄊㄚ candidates, got $taWords", "它" in taWords)
    }
}
