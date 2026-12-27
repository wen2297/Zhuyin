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
                File("src/main/assets/zhuyin_dict.tsv.gz"),
                File("app/src/main/assets/zhuyin_dict.tsv.gz")
            )
            return candidates.firstOrNull { it.isFile }
                ?: error(
                    "Could not find zhuyin_dict.tsv.gz from working dir: ${File(".").absolutePath}"
                )
        }

        @JvmStatic
        @BeforeClass
        fun setUpDictionary() {
            assertEquals(
                "Default layout must be HTC_TOUCHPAL_11",
                ZhuyinLayoutPreset.HTC_TOUCHPAL_11,
                ZhuyinLayoutPreset.DEFAULT
            )
            sharedEngine = ZhuyinEngine(
                userFreqStore = InMemoryUserFrequencyStore(),
                initialLayout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
            )
            FileInputStream(locateDictionaryFile()).use { stream ->
                loadedStats = sharedEngine.loadFromGzipStream(stream, ZhuyinLayoutPreset.HTC_TOUCHPAL_11)
            }
        }
    }

    @Test
    fun allSixLayoutsCoverExactly37ZhuyinSymbolsWithoutDuplicatesOrOmissions() {
        val expected37 = ZhuyinLayout.ALL_37_SYMBOLS
        assertEquals("Standard Taiwan Zhuyin must have 37 symbols", 37, expected37.size)

        for (preset in ZhuyinLayoutPreset.entries) {
            val seen = mutableListOf<Char>()
            for (slot in preset.gridSlots) {
                if (slot != null) {
                    for (ch in slot.symbols) {
                        seen.add(ch)
                    }
                }
            }
            assertEquals(
                "Preset ${preset.name} must contain exactly 37 symbols, got ${seen.size}",
                37,
                seen.size
            )
            val unique = seen.toSet()
            assertEquals(
                "Preset ${preset.name} contains duplicate Zhuyin symbols",
                37,
                unique.size
            )
            assertEquals(
                "Preset ${preset.name} symbols mismatch standard 37 Zhuyin set",
                expected37,
                unique
            )
            assertEquals(
                "Preset ${preset.name} symbolToKey map must have 37 entries",
                37,
                preset.symbolToKey.size
            )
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
            "Expected at least 100,000 total entries, got ${loadedStats.totalEntries}",
            loadedStats.totalEntries >= 100_000
        )
        assertTrue(
            "Expected at least 10,000 unique single Traditional Chinese characters, got ${loadedStats.uniqueSingleChars}",
            loadedStats.uniqueSingleChars >= 10_000
        )
        assertTrue(
            "Expected at least 100,000 multi-character phrases, got ${loadedStats.phraseEntries}",
            loadedStats.phraseEntries >= 100_000
        )
    }

    @Test
    fun htc11ReadingGroupOrderingContinuousSentenceAndAssociationsRegressionTest() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        sharedEngine.rebuildForLayout(preset)

        // 1. Typing ㄔㄘㄣㄧ ('5') + ㄕㄙㄤㄨ ('8') must include ㄔㄨˋ and keep ㄔㄨ/ㄔㄨˊ/ㄔㄨˇ/ㄔㄨˋ contiguous
        val chuCode = preset.encodeZhuyin("ㄔㄨ")
        assertEquals("58", chuCode)
        val chuRes = sharedEngine.queryKeyCodes(chuCode)
        val readings = chuRes.readings
        assertTrue("Readings for '58' must include ㄔㄨˋ, got $readings", "ㄔㄨˋ" in readings)

        val idx1 = readings.indexOf("ㄔㄨ")
        val idx2 = readings.indexOf("ㄔㄨˊ")
        val idx3 = readings.indexOf("ㄔㄨˇ")
        val idx4 = readings.indexOf("ㄔㄨˋ")
        assertTrue("Expected all 4 tones of ㄔㄨ in readings: $readings", idx1 >= 0 && idx2 >= 0 && idx3 >= 0 && idx4 >= 0)
        assertEquals("ㄔㄨˊ must immediately follow ㄔㄨ", idx1 + 1, idx2)
        assertEquals("ㄔㄨˇ must immediately follow ㄔㄨˊ", idx2 + 1, idx3)
        assertEquals("ㄔㄨˋ must immediately follow ㄔㄨˇ", idx3 + 1, idx4)

        // Locking ㄔㄨˋ must return 觸 and 處 cleanly
        val lockedRes = sharedEngine.queryKeyCodes(chuCode, lockedReading = "ㄔㄨˋ")
        assertTrue("Locked ㄔㄨˋ must contain 觸", lockedRes.candidates.any { it.entry.word == "觸" })
        assertTrue("Locked ㄔㄨˋ must contain 處", lockedRes.candidates.any { it.entry.word == "處" })
        assertTrue("Locked ㄔㄨˋ must filter exclusively to ㄔㄨˋ", lockedRes.candidates.all { it.entry.zhuyin == "ㄔㄨˋ" })

        // 2. Continuous typing '觸寶' (4 keys) must predict '觸寶' directly
        val touchPalCode = preset.encodeZhuyin("ㄔㄨˋㄅㄠˇ")
        assertEquals(4, touchPalCode.length)
        val touchPalRes = sharedEngine.queryKeyCodes(touchPalCode)
        assertEquals(
            "Expected '觸寶' as #1 candidate for '$touchPalCode', got ${touchPalRes.candidates.take(6).map { it.entry.word }}",
            "觸寶",
            touchPalRes.candidates.first().entry.word
        )

        // 3. Continuous typing 7-char sentence '今天晚上吃什麼'
        val dinnerCode = preset.encodeZhuyin("ㄐㄧㄣㄊㄧㄢㄨㄢˇㄕㄤˋㄔㄕㄣˊㄇㄜ˙")
        val dinnerRes = sharedEngine.queryKeyCodes(dinnerCode)
        assertTrue(
            "Expected '今天晚上吃什麼' in top candidates, got ${dinnerRes.candidates.take(8).map { it.entry.word }}",
            dinnerRes.candidates.any { it.entry.word == "今天晚上吃什麼" }
        )

        // 4. Next-word associations after '觸' must include '寶' and '控'
        val assocTouch = sharedEngine.getNextWordAssociations("觸")
        assertTrue("Associations after '觸' should contain '寶', got $assocTouch", "寶" in assocTouch)
        assertTrue("Associations after '觸' should contain '控', got $assocTouch", "控" in assocTouch)

        val assocHabit = sharedEngine.getNextWordAssociations("習慣")
        assertTrue("Associations after '習慣' should contain '了', got $assocHabit", "了" in assocHabit)
    }

    @Test
    fun ultraLowCollision11LayoutMeetsMaxCollisionBoundAndDecodesColloquialPhrases() {
        val preset = ZhuyinLayoutPreset.ULTRA_LOW_COLLISION_11
        val symbols = preset.gridSlots.filterNotNull().flatMap { it.symbols.toList() }
        assertEquals("ULTRA_LOW_COLLISION_11 must have 37 symbols", 37, symbols.size)
        assertEquals("ULTRA_LOW_COLLISION_11 must have zero duplicates", ZhuyinLayout.ALL_37_SYMBOLS, symbols.toSet())

        // Verify all canonical Taiwan Mandarin syllables have max same-code collision <= 3
        val codeBuckets = HashMap<String, MutableList<String>>()
        for (syllable in ValidSyllables.ALL) {
            val code = preset.encodeZhuyin(syllable)
            codeBuckets.getOrPut(code) { mutableListOf() }.add(syllable)
        }
        val worstEntry = codeBuckets.maxByOrNull { it.value.size }!!
        assertTrue(
            "Expected max syllable collision <= 3 for ULTRA_LOW_COLLISION_11, " +
                "got ${worstEntry.value.size} for code '${worstEntry.key}' (${worstEntry.value})",
            worstEntry.value.size <= 3
        )

        sharedEngine.rebuildForLayout(preset)
        assertEquals(preset, sharedEngine.currentLayout)

        val targetPhrases = listOf(
            "你好" to "ㄋㄧˇㄏㄠˇ",
            "九宮格" to "ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ",
            "不好意思" to "ㄅㄨˋㄏㄠˇㄧˋㄙ˙",
            "真的假的" to "ㄓㄣㄉㄜ˙ㄐㄧㄚˇㄉㄜ˙"
        )
        for ((word, zhuyin) in targetPhrases) {
            val code = preset.encodeZhuyin(zhuyin)
            val res = sharedEngine.queryKeyCodes(code)
            val matched = res.candidates.firstOrNull { it.entry.word == word }
            assertNotNull(
                "[ULTRA_LOW_COLLISION_11] Expected '$word' for '$code', got ${res.candidates.take(8).map { it.entry.word }}",
                matched
            )
            assertEquals(
                "[ULTRA_LOW_COLLISION_11] Expected '$word' to rank #1 for '$code'",
                word,
                res.candidates.first().entry.word
            )
        }
    }

    @Test
    fun mixedLayoutsAndTraditionalLayoutDecodePhrasesAndLongSentencesAccurately() {
        val layoutsToVerify = listOf(
            ZhuyinLayoutPreset.ULTRA_LOW_COLLISION_11,
            ZhuyinLayoutPreset.HTC_TOUCHPAL_11,
            ZhuyinLayoutPreset.IMPROVED_11_LIGHT,
            ZhuyinLayoutPreset.IMPROVED_11_MEDIUM,
            ZhuyinLayoutPreset.SAMSUNG_10,
            ZhuyinLayoutPreset.TRADITIONAL_10
        )

        for (preset in layoutsToVerify) {
            sharedEngine.rebuildForLayout(preset)
            assertEquals(preset, sharedEngine.currentLayout)

            // 1. 你好 (ㄋㄧˇㄏㄠˇ)
            val helloCode = preset.encodeZhuyin("ㄋㄧˇㄏㄠˇ")
            val helloRes = sharedEngine.queryKeyCodes(helloCode)
            val helloCand = helloRes.candidates.firstOrNull {
                it.entry.word == "你好" && it.entry.zhuyin == "ㄋㄧˇㄏㄠˇ"
            }
            assertNotNull("[${preset.name}] Expected '你好' for '$helloCode'", helloCand)
            assertEquals(MatchTier.EXACT, helloCand!!.tier)

            // 2. 九宮格 (ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ)
            val gridCode = preset.encodeZhuyin("ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ")
            if (preset == ZhuyinLayoutPreset.TRADITIONAL_10) {
                assertEquals("40830937", gridCode)
            }
            val gridRes = sharedEngine.queryKeyCodes(gridCode)
            val gridCand = gridRes.candidates.firstOrNull {
                it.entry.word == "九宮格" && it.entry.zhuyin == "ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ"
            }
            assertNotNull("[${preset.name}] Expected '九宮格' for '$gridCode'", gridCand)
            assertEquals(MatchTier.EXACT, gridCand!!.tier)

            // 3. 5-char continuous sentence: 你好九宮格
            val sentence5Code = preset.encodeZhuyin("ㄋㄧˇㄏㄠˇㄐㄧㄡˇㄍㄨㄥㄍㄜˊ")
            val sentence5Res = sharedEngine.queryKeyCodes(sentence5Code)
            assertTrue(
                "[${preset.name}] Expected '你好九宮格' for '$sentence5Code', got ${sentence5Res.candidates.take(8).map { it.entry.word }}",
                sentence5Res.candidates.any { it.entry.word == "你好九宮格" }
            )

            // 4. 5-char continuous sentence: 我喜歡台灣
            val taiwanCode = preset.encodeZhuyin("ㄨㄛˇㄒㄧˇㄏㄨㄢㄊㄞˊㄨㄢ")
            val taiwanRes = sharedEngine.queryKeyCodes(taiwanCode)
            assertTrue(
                "[${preset.name}] Expected '我喜歡台灣' for '$taiwanCode', got ${taiwanRes.candidates.take(8).map { it.entry.word }}",
                taiwanRes.candidates.any { it.entry.word == "我喜歡台灣" }
            )

            // 5. 8-char continuous sentence: 九宮格注音輸入法
            val longCode = preset.encodeZhuyin("ㄐㄧㄡˇㄍㄨㄥㄍㄜˊㄓㄨˋㄧㄣㄕㄨㄖㄨˋㄈㄚˇ")
            val longRes = sharedEngine.queryKeyCodes(longCode)
            assertTrue(
                "[${preset.name}] Expected '九宮格注音輸入法' for '$longCode', got ${longRes.candidates.take(8).map { it.entry.word }}",
                longRes.candidates.any { it.entry.word == "九宮格注音輸入法" }
            )
        }

        // Restore default HTC_TOUCHPAL_11 and verify < 5ms latency budget
        sharedEngine.rebuildForLayout(ZhuyinLayoutPreset.HTC_TOUCHPAL_11)
        val benchCode = ZhuyinLayoutPreset.HTC_TOUCHPAL_11.encodeZhuyin("ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ")
        repeat(60) { sharedEngine.queryKeyCodes(benchCode) }
        val startNs = System.nanoTime()
        val iterations = 100
        repeat(iterations) { sharedEngine.queryKeyCodes(benchCode) }
        val avgMs = (System.nanoTime() - startNs) / 1_000_000.0 / iterations
        assertTrue("Expected average query latency < 5ms, got ${"%.2f".format(avgMs)}ms", avgMs < 5.0)
    }

    @Test
    fun fiveToneFilteringAnyToneClearAndManualSegmentationWorkCorrectly() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        sharedEngine.rebuildForLayout(preset)

        // Key sequence for ㄅㄚ under HTC_TOUCHPAL_11: ㄅ='0', ㄚ='0' -> "00"
        val baTokens = preset.encodeZhuyin("ㄅㄚ").map { InputToken.Digit(it) }
        val allTonesRes = sharedEngine.query(baTokens)
        val allTonesSet = allTonesRes.candidates
            .filter { it.tier == MatchTier.EXACT }
            .map { it.entry.lastTone }
            .toSet()
        assertTrue("Unfiltered query should span multiple tones, got $allTonesSet", allTonesSet.size >= 3)

        // Filter each of the 5 tones
        val toneChecks = listOf(
            ZhuyinTone.FIRST to preset.encodeZhuyin("ㄅㄚ"),
            ZhuyinTone.SECOND to preset.encodeZhuyin("ㄅㄚˊ"),
            ZhuyinTone.THIRD to preset.encodeZhuyin("ㄅㄚˇ"),
            ZhuyinTone.FOURTH to preset.encodeZhuyin("ㄅㄚˋ"),
            ZhuyinTone.NEUTRAL to preset.encodeZhuyin("ㄉㄜ˙")
        )
        for ((tone, code) in toneChecks) {
            val anchored = code.map { InputToken.Digit(it) } + InputToken.ToneAnchor(tone)
            val filtered = sharedEngine.query(anchored)
            assertTrue("Expected matches for tone $tone", filtered.candidates.isNotEmpty())
            assertTrue(
                "All matches for tone $tone must satisfy lastTone == $tone",
                filtered.candidates.all { it.entry.lastTone == tone }
            )

            // Pressing 「不限」 removes trailing ToneAnchor and restores all tones
            val cleared = anchored.dropLast(1)
            val restored = sharedEngine.query(cleared)
            val restoredTones = restored.candidates
                .filter { it.tier == MatchTier.EXACT }
                .map { it.entry.lastTone }
                .toSet()
            assertTrue(
                "Clearing tone filter ('不限') should restore multiple tones, got $restoredTones",
                restoredTones.size >= 2
            )
        }

        // Manual segmentation mode (autoSegment = false):
        // Using SyllableBreak ('不限') between ㄋㄧ and ㄏㄠ allows matching '你好' without tone lock
        val manualTokens = buildList {
            for (c in preset.encodeZhuyin("ㄋㄧ")) add(InputToken.Digit(c))
            add(InputToken.SyllableBreak)
            for (c in preset.encodeZhuyin("ㄏㄠ")) add(InputToken.Digit(c))
        }
        val manualRes = sharedEngine.query(manualTokens, autoSegment = false)
        assertTrue(
            "Manual segmentation with SyllableBreak should match '你好', got ${manualRes.candidates.take(8).map { it.entry.word }}",
            manualRes.candidates.any { it.entry.word == "你好" }
        )

        // Without a break in manual mode, a 2-syllable sequence should NOT auto-segment into '你好'
        val unsplitTokens = preset.encodeZhuyin("ㄋㄧㄏㄠ").map { InputToken.Digit(it) }
        val unsplitRes = sharedEngine.query(unsplitTokens, autoSegment = false)
        assertFalse(
            "Without delimiter in autoSegment=false mode, 'ㄋㄧㄏㄠ' must not auto-segment into '你好'",
            unsplitRes.candidates.any { it.entry.word == "你好" }
        )

        // Flick exact-symbol anti-collision under HTC_TOUCHPAL_11 (slot '6' = ㄇㄋㄜ; UP = ㄋ)
        assertEquals('ㄋ', preset.symbolForFlick('6', ZhuyinLayout.FlickDirection.UP))
        val exactTokens = listOf(
            InputToken.ExactSymbol('ㄋ'),
            InputToken.Digit(preset.symbolToKey['ㄧ']!!),
            InputToken.ExactSymbol('ㄏ'),
            InputToken.Digit(preset.symbolToKey['ㄠ']!!)
        )
        val exactRes = sharedEngine.query(exactTokens)
        assertTrue(exactRes.candidates.any { it.entry.word == "你好" })
        assertTrue(
            exactRes.candidates
                .filter { it.tier == MatchTier.EXACT }
                .all { it.entry.zhuyin.startsWith("ㄋ") }
        )
    }

    @Test
    fun incrementalSelectionRetainsRemainingTokensAndAnchors() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        sharedEngine.rebuildForLayout(preset)

        val helloCode = preset.encodeZhuyin("ㄋㄧˇㄏㄠˇ")
        val gridCode = preset.encodeZhuyin("ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ")
        val combinedTokens = (helloCode + gridCode).map { InputToken.Digit(it) }

        val step1 = sharedEngine.query(combinedTokens)
        val helloPrefix = step1.candidates.firstOrNull {
            it.entry.word == "你好" && it.tier == MatchTier.PARTIAL_PREFIX
        }
        assertNotNull("Expected leading phrase '你好' in partial-prefix candidates", helloPrefix)
        assertEquals(helloCode.length, helloPrefix!!.consumedTokenCount)

        val remaining = ZhuyinEngine.consumeCandidateTokens(combinedTokens, helloPrefix)
        assertEquals(gridCode, remaining.joinToString("") { it.keyCodeFor(preset).toString() })

        val step2 = sharedEngine.query(remaining)
        val gridExact = step2.candidates.firstOrNull {
            it.entry.word == "九宮格" && it.entry.zhuyin == "ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ"
        }
        assertNotNull("Expected remaining tokens to match '九宮格'", gridExact)
        assertTrue(ZhuyinEngine.consumeCandidateTokens(remaining, gridExact!!).isEmpty())

        // With tone hard anchors attached
        val anchoredTokens = buildList {
            for (c in preset.encodeZhuyin("ㄋㄧ")) add(InputToken.Digit(c))
            add(InputToken.ToneAnchor(ZhuyinTone.THIRD))
            for (c in preset.encodeZhuyin("ㄏㄠ")) add(InputToken.Digit(c))
            add(InputToken.ToneAnchor(ZhuyinTone.THIRD))
        }
        val aStep1 = sharedEngine.query(anchoredTokens)
        val niCand = aStep1.candidates.firstOrNull {
            it.entry.word == "你" && it.tier == MatchTier.PARTIAL_PREFIX
        }
        assertNotNull("Expected partial prefix '你'", niCand)
        assertEquals(3, niCand!!.consumedTokenCount)

        val remainingAnchored = ZhuyinEngine.consumeCandidateTokens(anchoredTokens, niCand)
        assertEquals(3, remainingAnchored.size)
        assertEquals(InputToken.ToneAnchor(ZhuyinTone.THIRD), remainingAnchored.last())

        val aStep2 = sharedEngine.query(remainingAnchored)
        assertTrue(aStep2.candidates.any { it.entry.word == "好" && it.entry.zhuyin == "ㄏㄠˇ" })
    }

    @Test
    fun personalUnigramAndBigramLearningPromotesPreferredCandidates() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val localStore = InMemoryUserFrequencyStore()
        val localEngine = ZhuyinEngine(localStore, initialLayout = preset)
        FileInputStream(locateDictionaryFile()).use { localEngine.loadFromGzipStream(it, preset) }

        val baCode = preset.encodeZhuyin("ㄅㄚ")
        val before = localEngine.queryKeyCodes(baCode, toneFilter = ZhuyinTone.FIRST)
        assertTrue(before.candidates.size >= 3)
        val target = before.candidates[2]
        localEngine.recordCandidateSelection(target)
        localEngine.recordCandidateSelection(target)

        val after = localEngine.queryKeyCodes(baCode, toneFilter = ZhuyinTone.FIRST)
        assertEquals(target.entry.word, after.candidates.first().entry.word)

        val haoCode = preset.encodeZhuyin("ㄏㄠ")
        val contextWord = "測試"
        val beforeBi = localEngine.queryKeyCodes(
            haoCode,
            toneFilter = ZhuyinTone.THIRD,
            previousCommittedWord = contextWord
        )
        assertTrue(beforeBi.candidates.size >= 3)
        val preferredNext = beforeBi.candidates[2]
        localEngine.recordCandidateSelection(preferredNext, previousCommittedWord = contextWord)
        localEngine.recordCandidateSelection(preferredNext, previousCommittedWord = contextWord)

        val afterBi = localEngine.queryKeyCodes(
            haoCode,
            toneFilter = ZhuyinTone.THIRD,
            previousCommittedWord = contextWord
        )
        assertEquals(preferredNext.entry.word, afterBi.candidates.first().entry.word)
    }

    @Test
    fun abnormalKeySequenceNeverOutputsRawDigitsAsComposingPreview() {
        val rawSeq = "08650868"
        val tokens = rawSeq.map { InputToken.Digit(it) }
        for (preset in ZhuyinLayoutPreset.entries) {
            val preview = ZhuyinEngine.formatSafeZhuyinPreview(tokens, preset)
            assertFalse(
                "Safe composing preview for $rawSeq on ${preset.displayName} must not contain digits, got '$preview'",
                preview.any { it in '0'..'9' || it == 'A' }
            )
            assertTrue(
                "Safe composing preview should render representative Zhuyin symbols, got '$preview'",
                preview.isNotEmpty() && preview.all { ZhuyinLayout.isValidBopomofoChar(it) || it == ' ' }
            )
        }
    }

    @Test
    fun spatialAdjacentKeyFuzzyCorrectionRecoversOneKeyTypo() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        sharedEngine.rebuildForLayout(preset)

        // Pick a valid 4-key phrase ("觸寶" = ㄔㄨˋㄅㄠˇ) and corrupt 1 key with an orthogonal neighbor
        val correctTokens = preset.encodeZhuyin("ㄔㄨˋㄅㄠˇ").map { InputToken.Digit(it) }
        assertTrue(
            "Baseline exact query for 觸寶 must succeed",
            sharedEngine.query(correctTokens).candidates.any { it.entry.word == "觸寶" }
        )

        val neighborMap = FullZhuyinLayout.adjacentKeysFor9Grid(preset)
        // Corrupt the first key into an adjacent key that produces no exact/Viterbi match
        val candidatesToCorrupt = neighborMap[correctTokens[0].digit].orEmpty()
        var foundFuzzyRecovery = false
        for (neighbor in candidatesToCorrupt) {
            val typoTokens = correctTokens.toMutableList()
            typoTokens[0] = InputToken.Digit(neighbor)
            val exactOnly = sharedEngine.query(typoTokens, enableFuzzyCorrection = false)
            if (exactOnly.candidates.isEmpty()) {
                val fuzzyRes = sharedEngine.query(typoTokens, enableFuzzyCorrection = true)
                if (fuzzyRes.isFuzzyCorrected && fuzzyRes.candidates.any { it.entry.word == "觸寶" }) {
                    foundFuzzyRecovery = true
                    break
                }
            }
        }
        // Fallback: also verify via a synthetic 1-key typo on 41-key full Zhuyin ('ㄐㄧㄣㄊㄧㄢ' with 1 neighbor typo)
        if (!foundFuzzyRecovery) {
            val fullExact = "ㄐㄧㄣㄊㄧㄢ".map { InputToken.ExactSymbol(it) }
            val fullTypo = fullExact.toMutableList().apply {
                val firstNeighbor = FullZhuyinLayout.ADJACENT_SYMBOLS_41['ㄐ']?.firstOrNull() ?: 'ㄍ'
                this[0] = InputToken.ExactSymbol(firstNeighbor)
            }
            val res = sharedEngine.query(
                fullTypo,
                enableFuzzyCorrection = true,
                useFullKeyboard = true
            )
            foundFuzzyRecovery = res.isFuzzyCorrected && res.candidates.any { it.entry.word == "今天" }
        }
        assertTrue(
            "Expected spatial adjacent-key fuzzy correction to recover target phrase from a 1-key typo",
            foundFuzzyRecovery
        )
    }

    @Test
    fun fullZhuyin41KeyLayoutIsCompleteAndSupportsContinuousInput() {
        assertEquals(41, FullZhuyinLayout.ALL_41_KEYS.size)
        val unique = FullZhuyinLayout.ALL_41_KEYS.toSet()
        assertEquals("41-key layout must have zero duplicates", 41, unique.size)

        val expectedAll = ZhuyinLayout.ALL_37_SYMBOLS + ZhuyinLayout.TONE_MARKS
        assertEquals(
            "41-key layout must cover all 37 Zhuyin symbols and 4 tone marks exactly",
            expectedAll,
            unique
        )

        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        sharedEngine.rebuildForLayout(preset)

        // Continuous full-keyboard input without tone marks: ㄐㄧㄣㄊㄧㄢ -> 今天
        val tokens = "ㄐㄧㄣㄊㄧㄢ".map { InputToken.ExactSymbol(it) }
        val res = sharedEngine.query(tokens, useFullKeyboard = true)
        assertTrue(
            "Expected 41-key continuous input 'ㄐㄧㄣㄊㄧㄢ' to decode '今天', got ${res.candidates.take(5).map { it.entry.word }}",
            res.candidates.any { it.entry.word == "今天" }
        )
    }
}
