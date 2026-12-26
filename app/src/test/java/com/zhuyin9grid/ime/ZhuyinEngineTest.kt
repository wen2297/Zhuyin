package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        // Single-character T9 query: 17 -> ㄅㄚ / ㄆㄚ / ㄇㄚ / ㄈㄚ etc.
        val singleResult = sharedEngine.queryDigits("17")
        assertTrue("Expected non-empty candidates for '17'", singleResult.candidates.isNotEmpty())
        assertTrue(
            "Expected common character '八' or '發' or '媽' in '17' results",
            singleResult.candidates.any { it.entry.word in setOf("八", "發", "媽", "怕", "爸", "法") }
        )

        // Multi-syllable exact T9 query: 2038 -> ㄋㄧˇㄏㄠˇ -> 你好
        val helloResult = sharedEngine.queryDigits("2038")
        assertTrue(
            "Expected 'ㄋㄧˇㄏㄠˇ' in readings for '2038', got ${helloResult.readings}",
            "ㄋㄧˇㄏㄠˇ" in helloResult.readings
        )
        assertTrue(
            "Expected '你好' in candidates for '2038', got ${helloResult.candidates.take(10).map { it.entry.word }}",
            helloResult.candidates.any { it.entry.word == "你好" && it.entry.zhuyin == "ㄋㄧˇㄏㄠˇ" }
        )

        // Multi-syllable fuzzy T9 query: 403937 -> ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ -> 九宮格
        val gridFuzzyResult = sharedEngine.queryDigits("403937")
        assertTrue(
            "Expected '九宮格' (ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ) for '403937', got ${gridFuzzyResult.candidates.take(15).map { "${it.entry.word}(${it.entry.zhuyin})" }}",
            gridFuzzyResult.candidates.any {
                it.entry.word == "九宮格" && it.entry.zhuyin == "ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ"
            }
        )

        // Multi-syllable full T9 query: 40830937 -> ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ -> 九宮格
        val gridExactResult = sharedEngine.queryDigits("40830937")
        assertTrue(
            "Expected '九宮格' for full key '40830937'",
            gridExactResult.candidates.any {
                it.entry.word == "九宮格" && it.entry.zhuyin == "ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ"
            }
        )
    }

    @Test
    fun toneFilteringCorrectlyFiltersAllFiveTones() {
        // Key "17" covers ㄅㄚ/ㄆㄚ/ㄇㄚ/ㄈㄚ across 1st, 2nd, 3rd, 4th, and neutral tones
        val tone1 = sharedEngine.queryDigits("17", toneFilter = ZhuyinTone.FIRST)
        assertTrue("Expected 1st tone matches for '17'", tone1.candidates.isNotEmpty())
        assertTrue(
            "All 1st tone candidates must have lastTone == FIRST",
            tone1.candidates.all { it.entry.lastTone == ZhuyinTone.FIRST }
        )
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

        // Key "27" covers ㄉㄜ˙ (的/地/得) and ㄌㄜ˙ (了) for neutral tone
        val neutral = sharedEngine.queryDigits("27", toneFilter = ZhuyinTone.NEUTRAL)
        assertTrue("Expected neutral tone matches for '27'", neutral.candidates.isNotEmpty())
        assertTrue(neutral.candidates.all { it.entry.lastTone == ZhuyinTone.NEUTRAL })
        assertTrue(
            "Expected '的' or '了' in neutral tone results for '27'",
            neutral.candidates.any { it.entry.word == "的" || it.entry.word == "了" }
        )
    }

    @Test
    fun exactSymbolLongPressAndReadingLockConstrainCandidates() {
        // Long-press exact 'ㄋ' + tap '0' + exact 'ㄏ' + tap '8' -> matches ㄋㄧˇㄏㄠˇ (你好)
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

        // Lock reading 'ㄋㄧˇㄏㄠˇ'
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
