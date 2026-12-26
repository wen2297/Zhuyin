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
    fun validSyllablesTableContains416LegalSyllablesAndFiltersIllegalCombinations() {
        assertEquals("Expected 416 canonical Taiwan Mandarin Zhuyin syllables", 416, ValidSyllables.ALL.size)
        assertTrue(ValidSyllables.isValidSyllable("ㄅㄚ"))
        assertTrue(ValidSyllables.isValidSyllable("ㄐㄧㄡˇ"))
        assertTrue(ValidSyllables.isValidSyllable("ㄍㄨㄥ"))
        assertTrue(ValidSyllables.isValidSyllable("ㄉㄜ˙"))
        assertTrue(ValidSyllables.isValidSyllable("ㄦ"))

        // Illegal Mandarin Zhuyin combinations must be rejected
        assertFalse(ValidSyllables.isValidSyllable("ㄅㄐ"))
        assertFalse(ValidSyllables.isValidSyllable("ㄓㄧ"))
        assertFalse(ValidSyllables.isValidSyllable("ㄐㄚ"))
        assertFalse(ValidSyllables.isValidSyllable("ㄑㄨ"))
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
    fun t9ContinuousInputMatchesPhrasesAndLongSentencesWithinLatencyBudget() {
        assertEquals("2038", ZhuyinLayout.toT9Digits("ㄋㄧˇㄏㄠˇ"))
        assertEquals("40830937", ZhuyinLayout.toT9Digits("ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ"))

        // 2-char exact: 2038 -> 你好
        val helloResult = sharedEngine.queryDigits("2038")
        val helloCandidate = helloResult.candidates.firstOrNull {
            it.entry.word == "你好" && it.entry.zhuyin == "ㄋㄧˇㄏㄠˇ"
        }
        assertNotNull("Expected '你好' for '2038'", helloCandidate)
        assertEquals(MatchTier.EXACT, helloCandidate!!.tier)

        // 3-char exact: 40830937 -> 九宮格
        val gridResult = sharedEngine.queryDigits("40830937")
        val gridCandidate = gridResult.candidates.firstOrNull {
            it.entry.word == "九宮格" && it.entry.zhuyin == "ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ"
        }
        assertNotNull("Expected '九宮格' for '40830937'", gridCandidate)
        assertEquals(MatchTier.EXACT, gridCandidate!!.tier)

        // 5-char continuous DAG+Viterbi sentence without tones: 203840830937 -> 你好九宮格
        val sentence1 = sharedEngine.queryDigits("203840830937")
        assertTrue(
            "Expected Viterbi decoded sentence '你好九宮格', got ${sentence1.candidates.take(8).map { it.entry.word }}",
            sentence1.candidates.any { it.entry.word == "你好九宮格" && it.tier == MatchTier.VITERBI_SENTENCE }
        )

        // 5-char continuous sentence: ㄨㄛˇㄒㄧˇㄏㄨㄢㄊㄞˊㄨㄢ (07403092809) -> 我喜歡台灣
        val likeTaiwanDigits = ZhuyinLayout.toT9Digits("ㄨㄛˇㄒㄧˇㄏㄨㄢㄊㄞˊㄨㄢ")
        val sentence2 = sharedEngine.queryDigits(likeTaiwanDigits)
        assertTrue(
            "Expected Viterbi decoded sentence '我喜歡台灣' for '$likeTaiwanDigits', got ${sentence2.candidates.take(8).map { it.entry.word }}",
            sentence2.candidates.any { it.entry.word == "我喜歡台灣" }
        )

        // 8-char continuous sentence without tones: ㄐㄧㄡˇㄍㄨㄥㄍㄜˊㄓㄨˋㄧㄣㄕㄨㄖㄨˋㄈㄚˇ -> 九宮格注音輸入法
        val imeDigits = ZhuyinLayout.toT9Digits("ㄐㄧㄡˇㄍㄨㄥㄍㄜˊㄓㄨˋㄧㄣㄕㄨㄖㄨˋㄈㄚˇ")
        val sentence3 = sharedEngine.queryDigits(imeDigits)
        assertTrue(
            "Expected Viterbi decoded 8-char sentence '九宮格注音輸入法' for '$imeDigits', got ${sentence3.candidates.take(8).map { it.entry.word }}",
            sentence3.candidates.any { it.entry.word == "九宮格注音輸入法" }
        )

        // Dense collision 6-char sentence with 1st-tone + 4th-tone hard anchors on ㄊㄧㄢㄑㄧˋ: 今天天氣很好
        val weatherAnchored = buildList {
            for (d in ZhuyinLayout.toT9Digits("ㄐㄧㄣㄊㄧㄢㄊㄧㄢ")) add(InputToken.Digit(d))
            add(InputToken.ToneAnchor(ZhuyinTone.FIRST))
            for (d in ZhuyinLayout.toT9Digits("ㄑㄧ")) add(InputToken.Digit(d))
            add(InputToken.ToneAnchor(ZhuyinTone.FOURTH))
            for (d in ZhuyinLayout.toT9Digits("ㄏㄣˇㄏㄠˇ")) add(InputToken.Digit(d))
        }
        val sentence4 = sharedEngine.query(weatherAnchored)
        assertTrue(
            "Expected '今天天氣很好' when tone anchors disambiguate 20940 collision, got ${sentence4.candidates.take(8).map { it.entry.word }}",
            sentence4.candidates.any { it.entry.word == "今天天氣很好" }
        )

        // Thorough JIT warm-up + single-keystroke query latency benchmark (< 5ms average)
        repeat(60) {
            sharedEngine.queryDigits("40830937")
            sharedEngine.queryDigits("203840830937")
        }
        val startNs = System.nanoTime()
        val iterations = 100
        repeat(iterations) {
            sharedEngine.queryDigits("40830937")
        }
        val avgMs = (System.nanoTime() - startNs) / 1_000_000.0 / iterations
        assertTrue("Expected average query latency < 5ms, got ${"%.2f".format(avgMs)}ms", avgMs < 5.0)
    }

    @Test
    fun toneHardAnchorsAndExactSymbolLockPreventCollisions() {
        // Verify all 5 tone hard anchors on key "17" and "27"
        val tone1 = sharedEngine.query(
            listOf(InputToken.Digit('1'), InputToken.Digit('7'), InputToken.ToneAnchor(ZhuyinTone.FIRST))
        )
        assertTrue(tone1.candidates.isNotEmpty())
        assertTrue(tone1.candidates.all { it.entry.lastTone == ZhuyinTone.FIRST })
        assertTrue(tone1.candidates.any { it.entry.word == "八" || it.entry.word == "媽" })

        val tone2 = sharedEngine.query(
            listOf(InputToken.Digit('1'), InputToken.Digit('7'), InputToken.ToneAnchor(ZhuyinTone.SECOND))
        )
        assertTrue(tone2.candidates.isNotEmpty())
        assertTrue(tone2.candidates.all { it.entry.lastTone == ZhuyinTone.SECOND })
        assertTrue(tone2.candidates.any { it.entry.word == "拔" || it.entry.word == "爬" || it.entry.word == "麻" })

        val tone3 = sharedEngine.query(
            listOf(InputToken.Digit('1'), InputToken.Digit('7'), InputToken.ToneAnchor(ZhuyinTone.THIRD))
        )
        assertTrue(tone3.candidates.isNotEmpty())
        assertTrue(tone3.candidates.all { it.entry.lastTone == ZhuyinTone.THIRD })
        assertTrue(tone3.candidates.any { it.entry.word == "把" || it.entry.word == "馬" || it.entry.word == "法" })

        val tone4 = sharedEngine.query(
            listOf(InputToken.Digit('1'), InputToken.Digit('7'), InputToken.ToneAnchor(ZhuyinTone.FOURTH))
        )
        assertTrue(tone4.candidates.isNotEmpty())
        assertTrue(tone4.candidates.all { it.entry.lastTone == ZhuyinTone.FOURTH })
        assertTrue(tone4.candidates.any { it.entry.word == "爸" || it.entry.word == "怕" || it.entry.word == "罵" })

        val neutral = sharedEngine.query(
            listOf(InputToken.Digit('2'), InputToken.Digit('7'), InputToken.ToneAnchor(ZhuyinTone.NEUTRAL))
        )
        assertTrue(neutral.candidates.isNotEmpty())
        assertTrue(neutral.candidates.all { it.entry.lastTone == ZhuyinTone.NEUTRAL })
        assertTrue(neutral.candidates.any { it.entry.word == "的" || it.entry.word == "了" })

        // Mid-word hard tone anchor + continued typing: 2 0 ˇ 3 8 -> locks 1st syllable 3rd tone & boundary
        val midAnchored = sharedEngine.query(
            listOf(
                InputToken.Digit('2'),
                InputToken.Digit('0'),
                InputToken.ToneAnchor(ZhuyinTone.THIRD),
                InputToken.Digit('3'),
                InputToken.Digit('8')
            )
        )
        assertTrue(
            "Expected '你好' with mid-word 3rd-tone anchor",
            midAnchored.candidates.any { it.entry.word == "你好" }
        )
        assertTrue(
            "All exact/sentence matches must obey 3rd-tone anchor on first syllable",
            midAnchored.candidates
                .filter { it.tier == MatchTier.EXACT || it.tier == MatchTier.VITERBI_SENTENCE }
                .all { it.entry.syllables.first().tone == ZhuyinTone.THIRD }
        )

        // Flick / Long-press single-symbol lock anti-collision: Flick RIGHT on '2' selects 'ㄋ'
        val flickSymbol = ZhuyinLayout.symbolForFlick('2', ZhuyinLayout.FlickDirection.RIGHT)
        assertEquals('ㄋ', flickSymbol)
        val exactLocked = sharedEngine.query(
            listOf(
                InputToken.ExactSymbol(flickSymbol!!),
                InputToken.Digit('0'),
                InputToken.ExactSymbol('ㄏ'),
                InputToken.Digit('8')
            )
        )
        assertTrue(exactLocked.candidates.any { it.entry.word == "你好" })
        assertTrue(
            "Exact symbol lock must eliminate ㄉ/ㄊ/ㄌ collisions",
            exactLocked.candidates
                .filter { it.tier == MatchTier.EXACT }
                .all { it.entry.zhuyin.startsWith("ㄋ") }
        )

        // Reading filter lock
        val readingLocked = sharedEngine.queryDigits("2038", lockedReading = "ㄋㄧˇㄏㄠˇ")
        assertTrue(readingLocked.candidates.isNotEmpty())
        assertTrue(readingLocked.candidates.all { it.entry.zhuyin == "ㄋㄧˇㄏㄠˇ" })
    }

    @Test
    fun incrementalSelectionRetainsRemainingTokensAndAnchors() {
        // 1. Multi-phrase sequence "203840830937" -> pick leading phrase "你好", keep "40830937" -> "九宮格"
        val combinedTokens = "203840830937".map { InputToken.Digit(it) }
        val step1 = sharedEngine.query(combinedTokens)
        val helloPrefix = step1.candidates.firstOrNull {
            it.entry.word == "你好" && it.tier == MatchTier.PARTIAL_PREFIX
        }
        assertNotNull("Expected leading phrase '你好' in partial-prefix candidates", helloPrefix)
        assertEquals(4, helloPrefix!!.consumedTokenCount)

        val remainingAfterHello = ZhuyinEngine.consumeCandidateTokens(combinedTokens, helloPrefix)
        assertEquals("40830937", remainingAfterHello.joinToString("") { it.digit.toString() })

        val step2 = sharedEngine.query(remainingAfterHello)
        val gridExact = step2.candidates.firstOrNull {
            it.entry.word == "九宮格" && it.entry.zhuyin == "ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ"
        }
        assertNotNull("Expected remaining tokens '40830937' to match '九宮格'", gridExact)
        assertTrue(ZhuyinEngine.consumeCandidateTokens(remainingAfterHello, gridExact!!).isEmpty())

        // 2. Incremental selection WITH tone hard anchors: [2, 0, ˇ, 3, 8, ˇ] -> pick 你 (consumes 2, 0, ˇ), keeps [3, 8, ˇ]
        val anchoredTokens = listOf(
            InputToken.Digit('2'),
            InputToken.Digit('0'),
            InputToken.ToneAnchor(ZhuyinTone.THIRD),
            InputToken.Digit('3'),
            InputToken.Digit('8'),
            InputToken.ToneAnchor(ZhuyinTone.THIRD)
        )
        val aStep1 = sharedEngine.query(anchoredTokens)
        val niCand = aStep1.candidates.firstOrNull {
            it.entry.word == "你" && it.tier == MatchTier.PARTIAL_PREFIX
        }
        assertNotNull("Expected partial prefix '你'", niCand)
        assertEquals("Consuming '你' must also consume its trailing ˇ anchor", 3, niCand!!.consumedTokenCount)

        val remainingAnchored = ZhuyinEngine.consumeCandidateTokens(anchoredTokens, niCand)
        assertEquals(3, remainingAnchored.size)
        assertEquals(InputToken.ToneAnchor(ZhuyinTone.THIRD), remainingAnchored.last())

        val aStep2 = sharedEngine.query(remainingAnchored)
        assertTrue(
            "Remaining anchored tokens [3, 8, ˇ] must match '好'",
            aStep2.candidates.any { it.entry.word == "好" && it.entry.zhuyin == "ㄏㄠˇ" }
        )
    }

    @Test
    fun personalUnigramAndBigramLearningPromotesPreferredCandidates() {
        val localStore = InMemoryUserFrequencyStore()
        val localEngine = ZhuyinEngine(localStore)
        FileInputStream(locateDictionaryFile()).use { localEngine.loadFromStream(it) }

        // Unigram boost test
        val before = localEngine.queryDigits("17", toneFilter = ZhuyinTone.FIRST)
        assertTrue(before.candidates.size >= 3)
        val target = before.candidates[2]
        localEngine.recordCandidateSelection(target)
        localEngine.recordCandidateSelection(target)

        val after = localEngine.queryDigits("17", toneFilter = ZhuyinTone.FIRST)
        assertEquals(target.entry.word, after.candidates.first().entry.word)

        // Bigram boost test: after committing "測試", associate a lower-ranked candidate of "38"
        val contextWord = "測試"
        val beforeBi = localEngine.queryDigits("38", toneFilter = ZhuyinTone.THIRD, previousCommittedWord = contextWord)
        assertTrue(beforeBi.candidates.size >= 3)
        val preferredNext = beforeBi.candidates[2]
        localEngine.recordCandidateSelection(preferredNext, previousCommittedWord = contextWord)
        localEngine.recordCandidateSelection(preferredNext, previousCommittedWord = contextWord)

        val afterBi = localEngine.queryDigits("38", toneFilter = ZhuyinTone.THIRD, previousCommittedWord = contextWord)
        assertEquals(
            "Bigram-boosted word should rank #1 after its learned context word",
            preferredNext.entry.word,
            afterBi.candidates.first().entry.word
        )
    }
}
