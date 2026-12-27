package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.io.FileInputStream

/**
 * End-to-end regression tests reading the REAL packaged asset file `app/src/main/assets/zhuyin_dict.tsv`.
 * Never uses mock/hardcoded dictionary entries.
 */
class RealAssetDecodeTest {

    companion object {
        private lateinit var engine: ZhuyinEngine
        private lateinit var loadedStats: DictionaryStats

        private fun locateRealAssetFile(): File {
            val candidates = listOf(
                File("src/main/assets/zhuyin_dict.tsv"),
                File("app/src/main/assets/zhuyin_dict.tsv")
            )
            return candidates.firstOrNull { it.exists() }
                ?: error("Real asset app/src/main/assets/zhuyin_dict.tsv not found from ${File(".").absolutePath}")
        }

        @BeforeClass
        @JvmStatic
        fun loadRealDictionary() {
            val file = locateRealAssetFile()
            engine = ZhuyinEngine(
                userFreqStore = InMemoryUserFrequencyStore(),
                initialLayout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
            )
            FileInputStream(file).use { stream ->
                loadedStats = engine.loadFromStream(stream, ZhuyinLayoutPreset.HTC_TOUCHPAL_11)
            }
        }
    }

    @Test
    fun realAssetLoadsSuccessfullyWithOver80kEntriesAndCoreWords() {
        assertNull("Expected zero load error, got: ${engine.lastLoadError}", engine.lastLoadError)
        assertTrue("Engine should report isLoaded = true", engine.isLoaded)
        assertTrue(
            "Expected >= 80,000 real entries, got ${engine.loadedEntryCount}",
            engine.loadedEntryCount >= 80_000
        )
        assertEquals(loadedStats.totalEntries, engine.loadedEntryCount)

        val coreChecks = listOf(
            "怎麼" to "ㄗㄣˇㄇㄜ˙",
            "觸" to "ㄔㄨˋ",
            "觸寶" to "ㄔㄨˋㄅㄠˇ",
            "你好" to "ㄋㄧˇㄏㄠˇ"
        )
        for ((word, zhuyin) in coreChecks) {
            val tokens = zhuyin.mapNotNull { ch ->
                when {
                    ZhuyinLayout.isZhuyinSymbol(ch) -> InputToken.ExactSymbol(ch)
                    ch in ZhuyinLayout.TONE_MARKS -> InputToken.ToneAnchor(ZhuyinTone.fromMark(ch))
                    else -> null
                }
            }
            val res = engine.query(tokens, useFullKeyboard = true)
            assertTrue(
                "Real asset must decode '$word' ($zhuyin), got: ${res.candidates.take(8).map { it.entry.word }}",
                res.candidates.any { it.entry.word == word }
            )
        }
    }

    @Test
    fun fullKeyboard41KeyDecodesZenmeAndZhuyin() {
        // ㄗㄣㄇㄜ -> top 3 candidates must contain '怎麼'
        val zenmeTokens = "ㄗㄣㄇㄜ".map { InputToken.ExactSymbol(it) }
        val zenmeRes = engine.query(zenmeTokens, useFullKeyboard = true)
        val zenmeTop3 = zenmeRes.candidates.take(3).map { it.entry.word }
        assertTrue(
            "41-key input 'ㄗㄣㄇㄜ' must include '怎麼' in top 3, got: $zenmeTop3",
            zenmeTop3.contains("怎麼")
        )

        // ㄓㄨˋㄧㄣ -> candidates must contain '注音'
        val zhuyinTokens = listOf(
            InputToken.ExactSymbol('ㄓ'),
            InputToken.ExactSymbol('ㄨ'),
            InputToken.ToneAnchor(ZhuyinTone.FOURTH),
            InputToken.ExactSymbol('ㄧ'),
            InputToken.ExactSymbol('ㄣ')
        )
        val zhuyinRes = engine.query(zhuyinTokens, useFullKeyboard = true)
        assertTrue(
            "41-key input 'ㄓㄨˋㄧㄣ' must include '注音', got: ${zhuyinRes.candidates.take(8).map { it.entry.word }}",
            zhuyinRes.candidates.any { it.entry.word == "注音" }
        )
    }

    @Test
    fun htc9GridChuReadingHasAllFourTonesContiguousAndIncludesChuChars() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        engine.rebuildForLayout(preset)

        // ㄔㄘㄣㄧ + ㄕㄙㄤㄨ
        val code = preset.encodeZhuyin("ㄔㄨ")
        val res = engine.queryKeyCodes(code)
        val expectedGroup = listOf("ㄔㄨ", "ㄔㄨˊ", "ㄔㄨˇ", "ㄔㄨˋ")

        assertTrue(
            "Readings for $code must include 'ㄔㄨˋ', got: ${res.readings}",
            res.readings.contains("ㄔㄨˋ")
        )
        val indices = expectedGroup.map { res.readings.indexOf(it) }
        assertTrue(
            "All 4 tones of ㄔㄨ must be present in readings: ${res.readings}",
            indices.all { it >= 0 }
        )
        val start = indices.first()
        assertEquals(
            "ㄔㄨ, ㄔㄨˊ, ㄔㄨˇ, ㄔㄨˋ must appear contiguously in order, got slice from $start: ${res.readings}",
            expectedGroup,
            res.readings.subList(start, start + expectedGroup.size)
        )

        val words = res.candidates.map { it.entry.word }.toSet()
        for (ch in listOf("出", "處", "觸")) {
            assertTrue("Expected candidate '$ch' for $code, got top: ${res.candidates.take(20).map { it.entry.word }}", ch in words)
        }
    }

    @Test
    fun htc9GridContinuousZenmeDecodesCorrectly() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        engine.rebuildForLayout(preset)

        val zenmeCode = preset.encodeZhuyin("ㄗㄣˇㄇㄜ˙")
        val res = engine.queryKeyCodes(zenmeCode)
        assertTrue(
            "HTC 9-grid input '$zenmeCode' must decode '怎麼', got: ${res.candidates.take(10).map { it.entry.word }}",
            res.candidates.any { it.entry.word == "怎麼" }
        )
    }

    @Test
    fun htc9GridContinuousChubaoDecodesCorrectly() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        engine.rebuildForLayout(preset)

        val chubaoCode = preset.encodeZhuyin("ㄔㄨˋㄅㄠˇ")
        val res = engine.queryKeyCodes(chubaoCode)
        assertNotNull(
            "HTC 9-grid input '$chubaoCode' must decode '觸寶', got: ${res.candidates.take(10).map { it.entry.word }}",
            res.candidates.firstOrNull { it.entry.word == "觸寶" }
        )
    }
}
