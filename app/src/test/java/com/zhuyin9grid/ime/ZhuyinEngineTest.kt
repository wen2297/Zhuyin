package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.io.FileInputStream

class ZhuyinEngineTest {

    companion object {
        private lateinit var sharedEngine: ZhuyinEngine
        private lateinit var loadedStats: DictionaryStats

        private fun locateDictionaryFile(): File {
            val candidates = listOf(
                File("src/main/assets/zhuyin_dict.tsv"),
                File("app/src/main/assets/zhuyin_dict.tsv")
            )
            return candidates.firstOrNull { it.isFile }
                ?: error(
                    "Could not find zhuyin_dict.tsv from working dir: ${File(".").absolutePath}"
                )
        }

        @JvmStatic
        @BeforeClass
        fun setUpDictionary() {
            sharedEngine = ZhuyinEngine(InMemoryUserFrequencyStore())
            FileInputStream(locateDictionaryFile()).use { stream ->
                loadedStats = sharedEngine.loadFromStream(stream)
            }
        }
    }

    @Test
    fun dictionaryLoadsWithExpectedCoverageAndZeroMalformedLines() {
        assertTrue("Dictionary should be marked loaded", sharedEngine.isLoaded)
        assertEquals("Dictionary TSV should have zero malformed lines", 0, loadedStats.malformedLines)
        assertTrue(
            "Expected at least 5,000 unique single Traditional Chinese characters, got ${loadedStats.uniqueSingleChars}",
            loadedStats.uniqueSingleChars >= 5000
        )
        assertTrue(
            "Expected at least 20,000 multi-character phrases, got ${loadedStats.phraseEntries}",
            loadedStats.phraseEntries >= 20000
        )
    }

    @Test
    fun singleCharacterAndMultiSyllableT9QueriesMatchExpectedWords() {
        // Verify exact T9 key encoding for 九宮格: ㄐ=4, ㄧ=0, ㄡ=8, ㄍ=3, ㄨ=0, ㄥ=9, ㄍ=3, ㄜ=7
        assertEquals("40830937", ZhuyinLayout.toT9Digits("ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ"))
        assertEquals("2038", ZhuyinLayout.toT9Digits("ㄋㄧˇㄏㄠˇ"))

        // Single-character T9 query: 17 -> ㄅㄚ / ㄆㄚ / ㄇㄚ / ㄈㄚ etc.
        val singleResult = sharedEngine.queryDigits("17")
        assertTrue("Expected non-empty candidates for '17'", singleResult.candidates.isNotEmpty())
        assertTrue(
            "Expected common character in '17' results",
            singleResult.candidates.any { it.entry.word in setOf("八", "發", "媽", "怕", "爸", "法") }
        )

        // Multi-syllable exact T9 query: 2038 -> ㄋㄧˇㄏㄠˇ -> 你好
        val helloResult = sharedEngine.queryDigits("2038")
        assertTrue(
            "Expected 'ㄋㄧˇㄏㄠˇ' in readings for '2038', got ${helloResult.readings}",
            "ㄋㄧˇㄏㄠˇ" in helloResult.readings
        )
        val helloCandidate = helloResult.candidates.firstOrNull {
            it.entry.word == "你好" && it.entry.zhuyin == "ㄋㄧˇㄏㄠˇ"
        }
        assertNotNull("Expected '你好' in candidates for '2038'", helloCandidate)
        assertEquals(MatchTier.EXACT, helloCandidate!!.tier)
        assertEquals(4, helloCandidate.consumedTokenCount)

        // Multi-syllable exact T9 query: 40830937 -> ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ -> 九宮格
        val gridResult = sharedEngine.queryDigits("40830937")
        assertTrue(
            "Expected 'ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ' in readings for '40830937', got ${gridResult.readings}",
            "ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ" in gridResult.readings
        )
        val gridCandidate = gridResult.candidates.firstOrNull {
            it.entry.word == "九宮格" && it.entry.zhuyin == "ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ"
        }
        assertNotNull("Expected '九宮格' in candidates for '40830937'", gridCandidate)
        assertEquals(MatchTier.EXACT, gridCandidate!!.tier)
        assertEquals(8, gridCandidate.consumedTokenCount)
    }

    @Test
    fun incrementalSelectionRetainsRemainingTokensForContinuedComposing() {
        // Scenario 1: Continuous multi-phrase sequence "203840830937" (你好 + 九宮格)
        // Select front phrase "你好" first, then verify remaining "40830937" continues matching "九宮格"
        val combinedTokens = "203840830937".map { InputToken.Digit(it) }
        val step1 = sharedEngine.query(combinedTokens)
        val helloPrefix = step1.candidates.firstOrNull {
            it.entry.word == "你好" && it.entry.zhuyin == "ㄋㄧˇㄏㄠˇ"
        }
        assertNotNull(
            "Expected leading phrase '你好' in partial-prefix candidates for '203840830937', got ${step1.candidates.take(10).map { it.entry.word }}",
            helloPrefix
        )
        assertEquals(MatchTier.PARTIAL_PREFIX, helloPrefix!!.tier)
        assertEquals(4, helloPrefix.consumedTokenCount)

        val remainingAfterHello = ZhuyinEngine.consumeCandidateTokens(combinedTokens, helloPrefix)
        assertEquals("40830937", remainingAfterHello.joinToString("") { it.digit.toString() })

        val step2 = sharedEngine.query(remainingAfterHello)
        val gridExact = step2.candidates.firstOrNull {
            it.entry.word == "九宮格" && it.entry.zhuyin == "ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ"
        }
        assertNotNull("Expected remaining tokens '40830937' to match '九宮格'", gridExact)
        assertEquals(MatchTier.EXACT, gridExact!!.tier)
        assertTrue(ZhuyinEngine.consumeCandidateTokens(remainingAfterHello, gridExact).isEmpty())

        // Scenario 2: Character-by-character incremental selection on "40830937" (九 -> 宮 -> 格)
        val gridTokens = "40830937".map { InputToken.Digit(it) }
        val res1 = sharedEngine.query(gridTokens)
        val jiu = res1.candidates.firstOrNull { it.entry.word == "九" && it.entry.zhuyin == "ㄐㄧㄡˇ" }
        assertNotNull("Expected leading char '九' in candidates for '40830937'", jiu)
        assertEquals(3, jiu!!.consumedTokenCount)

        val rem1 = ZhuyinEngine.consumeCandidateTokens(gridTokens, jiu)
        assertEquals("30937", rem1.joinToString("") { it.digit.toString() })

        val res2 = sharedEngine.query(rem1)
        val gong = res2.candidates.firstOrNull { it.entry.word == "宮" && it.entry.zhuyin == "ㄍㄨㄥ" }
        assertNotNull("Expected leading char '宮' in candidates for '30937'", gong)
        assertEquals(3, gong!!.consumedTokenCount)

        val rem2 = ZhuyinEngine.consumeCandidateTokens(rem1, gong)
        assertEquals("37", rem2.joinToString("") { it.digit.toString() })

        val res3 = sharedEngine.query(rem2)
        val ge = res3.candidates.firstOrNull { it.entry.word == "格" && it.entry.zhuyin == "ㄍㄜˊ" }
        assertNotNull("Expected final char '格' in candidates for '37'", ge)
        assertEquals(MatchTier.EXACT, ge!!.tier)
        assertTrue(ZhuyinEngine.consumeCandidateTokens(rem2, ge).isEmpty())
    }

    @Test
    fun toneFilteringCorrectlyFiltersAllFiveTones() {
        val tone1 = sharedEngine.queryDigits("17", toneFilter = ZhuyinTone.FIRST)
        assertTrue("Expected 1st tone matches for '17'", tone1.candidates.isNotEmpty())
        assertTrue(tone1.candidates.all { it.entry.lastTone == ZhuyinTone.FIRST })
        assertTrue(tone1.candidates.any { it.entry.word == "八" || it.entry.word == "媽" })

        val tone2 = sharedEngine.queryDigits("17", toneFilter = ZhuyinTone.SECOND)
        assertTrue("Expected 2nd tone matches for '17'", tone2.candidates.isNotEmpty())
        assertTrue(tone2.candidates.all { it.entry.lastTone == ZhuyinTone.SECOND })
        assertTrue(tone2.candidates.any { it.entry.word == "拔" || it.entry.word == "爬" || it.entry.word == "麻" })

        val tone3 = sharedEngine.queryDigits("17", toneFilter = ZhuyinTone.THIRD)
        assertTrue("Expected 3rd tone matches for '17'", tone3.candidates.isNotEmpty())
        assertTrue(tone3.candidates.all { it.entry.lastTone == ZhuyinTone.THIRD })
        assertTrue(tone3.candidates.any { it.entry.word == "把" || it.entry.word == "馬" || it.entry.word == "法" })

        val tone4 = sharedEngine.queryDigits("17", toneFilter = ZhuyinTone.FOURTH)
        assertTrue("Expected 4th tone matches for '17'", tone4.candidates.isNotEmpty())
        assertTrue(tone4.candidates.all { it.entry.lastTone == ZhuyinTone.FOURTH })
        assertTrue(tone4.candidates.any { it.entry.word == "爸" || it.entry.word == "怕" || it.entry.word == "罵" })

        val neutral = sharedEngine.queryDigits("27", toneFilter = ZhuyinTone.NEUTRAL)
        assertTrue("Expected neutral tone matches for '27'", neutral.candidates.isNotEmpty())
        assertTrue(neutral.candidates.all { it.entry.lastTone == ZhuyinTone.NEUTRAL })
        assertTrue(neutral.candidates.any { it.entry.word == "的" || it.entry.word == "了" })
    }

    @Test
    fun exactSymbolLongPressAndReadingLockConstrainCandidates() {
        val tokens = listOf(
            InputToken.ExactSymbol('ㄋ'),
            InputToken.Digit('0'),
            InputToken.ExactSymbol('ㄏ'),
            InputToken.Digit('8')
        )
        val res = sharedEngine.query(tokens)
        assertTrue(res.candidates.any { it.entry.word == "你好" })
        assertTrue(
            "All exact-tier matches must start with ㄋ",
            res.candidates.filter { it.tier == MatchTier.EXACT }.all { it.entry.zhuyin.startsWith("ㄋ") }
        )

        val locked = sharedEngine.queryDigits("2038", lockedReading = "ㄋㄧˇㄏㄠˇ")
        assertTrue(locked.candidates.isNotEmpty())
        assertTrue(locked.candidates.all { it.entry.zhuyin == "ㄋㄧˇㄏㄠˇ" })
        assertFalse(locked.candidates.any { it.entry.zhuyin != "ㄋㄧˇㄏㄠˇ" })
    }

    @Test
    fun userFrequencyMemoryPromotesSelectedCandidate() {
        val localStore = InMemoryUserFrequencyStore()
        val localEngine = ZhuyinEngine(localStore)
        FileInputStream(locateDictionaryFile()).use { localEngine.loadFromStream(it) }

        val before = localEngine.queryDigits("17", toneFilter = ZhuyinTone.FIRST)
        assertTrue("Need at least 3 candidates to verify frequency boost", before.candidates.size >= 3)
        val target = before.candidates[2].entry

        localEngine.recordSelection(target)
        localEngine.recordSelection(target)

        val after = localEngine.queryDigits("17", toneFilter = ZhuyinTone.FIRST)
        assertEquals(
            "Previously selected word should be promoted to top candidate",
            target.word,
            after.candidates.first().entry.word
        )
    }
}
