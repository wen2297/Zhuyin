package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for:
 * 1. Auto 2-row Bopomofo reading selector strip partitioning (ONLY the top reading strip
 *    stacks into 2 rows for 3+ syllable inputs with 2+ readings; short inputs stay 1 row).
 * 2. Faster explicit-correction habit learning (`isExplicitCorrection = true`):
 *    - Single explicit correction promotes a non-#1 candidate to #1 immediately.
 *    - Clears any prior demotion on the chosen word.
 *    - Calling `demoteWord` cleanly revokes the boost.
 *    - Passive #1 acceptance applies gentle +1 increment.
 */
class BopomofoStripAndExplicitLearningTest {

    private class FakeLookup(
        rows: List<DictHit>,
        private val layout: ZhuyinLayoutPreset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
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
    fun shortInputStaysSingleRow() {
        val readings = listOf("ㄋㄧˇ", "ㄋㄧˋ", "ㄋㄧ")
        val (r1One, r2One) = BopomofoStripLayoutHelper.partitionBopomofoStrip(readings, syllableCount = 1)
        assertEquals(readings, r1One)
        assertTrue(r2One.isEmpty())

        val (r1Two, r2Two) = BopomofoStripLayoutHelper.partitionBopomofoStrip(
            listOf("ㄊㄧㄢㄑㄧˋ", "ㄉㄧㄢˋㄑㄧˋ"),
            syllableCount = 2
        )
        assertEquals(listOf("ㄊㄧㄢㄑㄧˋ", "ㄉㄧㄢˋㄑㄧˋ"), r1Two)
        assertTrue(r2Two.isEmpty())
    }

    @Test
    fun longInputSingleReadingStaysSingleRow() {
        val onlyOne = listOf("ㄌㄧˋㄖㄨˊㄒㄧㄤˋㄕˋㄓㄜˋㄧㄤˋ")
        val (r1, r2) = BopomofoStripLayoutHelper.partitionBopomofoStrip(onlyOne, syllableCount = 6)
        assertEquals(onlyOne, r1)
        assertTrue(r2.isEmpty())
    }

    @Test
    fun longInputMultipleReadingsStackAcrossTwoRows() {
        val rA = "ㄌㄧˋㄖㄨˊㄒㄧㄤˇㄕˋㄓㄜˋㄧㄤˋ"
        val rB = "ㄌㄧˋㄖㄨˊㄒㄧㄤˋㄕˋㄓㄜˋㄧㄤˋ"
        val rC = "ㄌㄧˋㄖㄨˊㄒㄧㄤˇㄕˋㄓㄜˋㄧㄤˇ"
        val rD = "ㄌㄧˋㄖㄨˊㄒㄧㄤˋㄕˋㄓㄜˋㄧㄤˇ"

        val (row1Pair, row2Pair) = BopomofoStripLayoutHelper.partitionBopomofoStrip(
            listOf(rA, rB),
            syllableCount = 6
        )
        assertEquals(listOf(rA), row1Pair)
        assertEquals(listOf(rB), row2Pair)

        val (row1Quad, row2Quad) = BopomofoStripLayoutHelper.partitionBopomofoStrip(
            listOf(rA, rB, rC, rD),
            syllableCount = 6
        )
        assertEquals(listOf(rA, rC), row1Quad)
        assertEquals(listOf(rB, rD), row2Quad)
    }

    @Test
    fun explicitCorrectionPromotesCandidateToTopImmediatelyAndDemoteRevokesIt() {
        val store = InMemoryUserFrequencyStore()
        val dict = FakeLookup(
            listOf(
                DictHit("例如想是這樣", "ㄌㄧˋㄖㄨˊㄒㄧㄤˇㄕˋㄓㄜˋㄧㄤˋ", 25_000),
                DictHit("例如像是這樣", "ㄌㄧˋㄖㄨˊㄒㄧㄤˋㄕˋㄓㄜˋㄧㄤˋ", 12_000)
            )
        )
        val engine = ZhuyinEngine(dictLookup = dict, userFreqStore = store)
        val tokens = exactTokens("ㄌㄧˋㄖㄨˊㄒㄧㄤˋㄕˋㄓㄜˋㄧㄤˋ")
        val tonelessTokens = exactTokens("ㄌㄧㄖㄨㄒㄧㄤㄕㄓㄜㄧㄤ")

        val before = engine.query(tonelessTokens, useFullKeyboard = true).candidates
        assertTrue(before.size >= 2)
        assertEquals("例如想是這樣", before[0].entry.word)
        assertEquals("例如像是這樣", before[1].entry.word)

        // Single explicit user correction (selectedRank = 1, isExplicitCorrection = true)
        engine.recordCandidateSelection(
            candidate = before[1],
            previousCommittedWord = "我",
            selectedRank = 1,
            isExplicitCorrection = true
        )
        assertEquals(2, store.getUnigramCount("例如像是這樣", before[1].entry.zhuyin))
        assertEquals(2, store.getBigramCount("我", "例如像是這樣"))

        // Immediately following identical query promotes the corrected phrase to #1
        val after = engine.query(tonelessTokens, previousCommittedWord = "我", useFullKeyboard = true).candidates
        assertEquals("例如像是這樣", after[0].entry.word)

        // Long-press demote cleanly revokes the boost
        store.demoteWord("例如像是這樣")
        engine.invalidateCache()
        val afterDemote = engine.query(tonelessTokens, previousCommittedWord = "我", useFullKeyboard = true).candidates
        assertEquals("例如想是這樣", afterDemote[0].entry.word)

        // Re-selecting with explicit correction clears demotion and works with exact tones too
        val withTone = engine.query(tokens, useFullKeyboard = true).candidates
        assertTrue(withTone.any { it.entry.word == "例如像是這樣" })
        store.recordSelection(
            word = "例如像是這樣",
            reading = "ㄌㄧˋㄖㄨˊㄒㄧㄤˋㄕˋㄓㄜˋㄧㄤˋ",
            prevWord = "我",
            isExplicitCorrection = true
        )
        assertTrue(!store.isWordDemoted("例如像是這樣"))
    }

    @Test
    fun passiveSelectionAppliesGentlePlusOneWeight() {
        val store = InMemoryUserFrequencyStore()
        store.recordSelection(
            word = "這樣",
            reading = "ㄓㄜˋㄧㄤˋ",
            prevWord = "就是",
            isExplicitCorrection = false
        )
        assertEquals(1, store.getUnigramCount("這樣", "ㄓㄜˋㄧㄤˋ"))
        assertEquals(1, store.getBigramCount("就是", "這樣"))
    }
}
