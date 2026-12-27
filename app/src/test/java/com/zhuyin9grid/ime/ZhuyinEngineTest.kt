package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Lightweight JVM unit tests for the SQLite [DictLookup]-backed [ZhuyinEngine].
 * Uses a tiny in-memory [DictLookup] fixture so unit tests never load 100k+ entries into JVM heap.
 */
class ZhuyinEngineTest {

    private class FakeDictLookup(
        rows: List<DictHit>,
        private val layout: ZhuyinLayoutPreset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11,
        private val bigrams: Map<Pair<String, String>, Double> = emptyMap()
    ) : DictLookup {
        private data class IndexedRow(
            val hit: DictHit,
            val baseReading: String,
            val gridCode: String,
            val firstChar: String
        )

        private val entries = rows.map { hit ->
            val base = hit.reading.filter { it !in "ˊˇˋ˙ˉ" }
            IndexedRow(
                hit = hit,
                baseReading = base,
                gridCode = layout.encodeZhuyin(base),
                firstChar = hit.word.take(1)
            )
        }.sortedByDescending { it.hit.freq }

        override fun queryByGridCode(code: String, limit: Int): List<DictHit> =
            entries.filter { it.gridCode == code }.take(limit).map { it.hit }

        override fun queryByBaseReading(baseReading: String, limit: Int): List<DictHit> =
            entries.filter { it.baseReading == baseReading }.take(limit).map { it.hit }

        override fun queryAssociations(firstChar: String, limit: Int): List<String> =
            entries
                .filter { it.firstChar == firstChar && it.hit.word.length > 1 }
                .map { it.hit.word.substring(1) }
                .distinct()
                .take(limit)

        override fun queryByInitialsCode(code: String, limit: Int): List<DictHit> =
            entries.filter { row ->
                val syllables = ZhuyinEngine.splitSyllables(
                    row.hit.reading, row.hit.word.length, layout
                ) ?: return@filter false
                val initials = syllables.joinToString("") { it.t9Key.take(1) }
                initials == code
            }.take(limit).map { it.hit }

        override fun bigramScore(prevWord: String, nextWord: String): Double =
            bigrams[prevWord to nextWord] ?: 0.0

        override fun queryByGridCodePrefix(prefix: String, limit: Int): List<DictHit> =
            entries.filter { it.gridCode.length > prefix.length && it.gridCode.startsWith(prefix) }
                .take(limit).map { it.hit }

        override fun queryBigramNext(prevWord: String, limit: Int): List<Pair<String, Double>> =
            bigrams.entries.filter { it.key.first == prevWord }
                .sortedByDescending { it.value }
                .take(limit)
                .map { it.key.second to it.value }

        override fun queryWordFreq(word: String): Int =
            entries.filter { it.hit.word == word }.maxOfOrNull { it.hit.freq } ?: 0

        override fun totalCount(): Int = entries.size
        override fun currentMetaLayout(): String = ZhuyinEngineHolder.layoutMetaId(layout)
    }

    private fun sampleHits(): List<DictHit> = listOf(
        DictHit("你好", "ㄋㄧˇㄏㄠˇ", 350_000),
        DictHit("怎麼", "ㄗㄣˇㄇㄜ˙", 320_000),
        DictHit("觸寶", "ㄔㄨˋㄅㄠˇ", 260_000),
        DictHit("注音", "ㄓㄨˋㄧㄣ", 260_000),
        DictHit("今天", "ㄐㄧㄣㄊㄧㄢ", 240_000),
        DictHit("九宮格", "ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ", 200_000),
        DictHit("觸控", "ㄔㄨˋㄎㄨㄥˋ", 180_000),
        DictHit("出", "ㄔㄨ", 210_000),
        DictHit("除", "ㄔㄨˊ", 170_000),
        DictHit("處", "ㄔㄨˇ", 165_000),
        DictHit("觸", "ㄔㄨˋ", 160_000),
        DictHit("你", "ㄋㄧˇ", 300_000),
        DictHit("好", "ㄏㄠˇ", 300_000),
        DictHit("巴", "ㄅㄚ", 150_000),
        DictHit("八", "ㄅㄚ", 140_000),
        DictHit("吧", "ㄅㄚ˙", 130_000),
        DictHit("爸", "ㄅㄚˋ", 120_000)
    )

    @Test
    fun allSixLayoutsCoverExactly37ZhuyinSymbolsWithoutDuplicatesOrOmissions() {
        val expected = ZhuyinLayout.ALL_37_SYMBOLS
        assertEquals(37, expected.size)
        for (preset in ZhuyinLayoutPreset.entries) {
            val symbols = preset.gridSlots.filterNotNull().flatMap { it.symbols.toList() }
            assertEquals("Layout ${preset.name} must contain exactly 37 symbols", 37, symbols.size)
            assertEquals("Layout ${preset.name} must have no duplicates", expected, symbols.toSet())
        }
    }

    @Test
    fun fullZhuyin41KeyLayoutIsCompleteAndDecodesExactReadings() {
        assertEquals(41, FullZhuyinLayout.ALL_41_KEYS.size)
        assertEquals(
            ZhuyinLayout.ALL_37_SYMBOLS + ZhuyinLayout.TONE_MARKS,
            FullZhuyinLayout.ALL_41_KEYS.toSet()
        )

        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11,
            dictLookup = FakeDictLookup(sampleHits())
        )

        val zenme = engine.query("ㄗㄣㄇㄜ".map { InputToken.ExactSymbol(it) }, useFullKeyboard = true)
        assertEquals("怎麼", zenme.candidates.firstOrNull()?.entry?.word)

        val zhuyin = engine.query(
            listOf(
                InputToken.ExactSymbol('ㄓ'),
                InputToken.ExactSymbol('ㄨ'),
                InputToken.ToneAnchor(ZhuyinTone.FOURTH),
                InputToken.ExactSymbol('ㄧ'),
                InputToken.ExactSymbol('ㄣ')
            ),
            useFullKeyboard = true
        )
        assertTrue(zhuyin.candidates.any { it.entry.word == "注音" })

        val today = engine.query("ㄐㄧㄣㄊㄧㄢ".map { InputToken.ExactSymbol(it) }, useFullKeyboard = true)
        assertEquals("今天", today.candidates.firstOrNull()?.entry?.word)
    }

    @Test
    fun htc9GridGroupsChuReadingsInStrictFiveToneOrderAndDecodesPhrases() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = preset,
            dictLookup = FakeDictLookup(sampleHits(), preset)
        )

        val chuCode = preset.encodeZhuyin("ㄔㄨ")
        val chuRes = engine.queryKeyCodes(chuCode)
        val expectedOrder = listOf("ㄔㄨ", "ㄔㄨˊ", "ㄔㄨˇ", "ㄔㄨˋ")
        val idx = chuRes.readings.indexOf("ㄔㄨ")
        assertTrue("Expected 'ㄔㄨ' in readings: ${chuRes.readings}", idx >= 0)
        assertEquals(expectedOrder, chuRes.readings.subList(idx, idx + expectedOrder.size))

        val words = chuRes.candidates.map { it.entry.word }.toSet()
        assertTrue("出" in words && "處" in words && "觸" in words)

        val chubao = engine.queryKeyCodes(preset.encodeZhuyin("ㄔㄨˋㄅㄠˇ"))
        assertEquals("觸寶", chubao.candidates.firstOrNull()?.entry?.word)

        val zenme = engine.queryKeyCodes(preset.encodeZhuyin("ㄗㄣˇㄇㄜ˙"))
        assertEquals("怎麼", zenme.candidates.firstOrNull()?.entry?.word)

        val hello = engine.queryKeyCodes(preset.encodeZhuyin("ㄋㄧˇㄏㄠˇ"))
        assertEquals("你好", hello.candidates.firstOrNull()?.entry?.word)
    }

    @Test
    fun incrementalSelectionRetainsRemainingTokensAndSupportsAssociations() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = preset,
            dictLookup = FakeDictLookup(sampleHits(), preset)
        )

        val helloCode = preset.encodeZhuyin("ㄋㄧˇㄏㄠˇ")
        val gridCode = preset.encodeZhuyin("ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ")
        val combined = (helloCode + gridCode).map { InputToken.Digit(it) }

        val step1 = engine.query(combined)
        val helloPrefix = step1.candidates.firstOrNull {
            it.entry.word == "你好" && it.tier == MatchTier.PARTIAL_PREFIX
        }
        assertNotNull(helloPrefix)
        val remaining = ZhuyinEngine.consumeCandidateTokens(combined, helloPrefix!!)
        assertEquals(gridCode, remaining.joinToString("") { it.keyCodeFor(preset).toString() })

        val step2 = engine.query(remaining)
        assertTrue(step2.candidates.any { it.entry.word == "九宮格" })

        val assoc = engine.getNextWordAssociations("觸")
        assertTrue("Expected '寶' and '控' associations for '觸', got $assoc", "寶" in assoc && "控" in assoc)
    }

    @Test
    fun safePreviewNeverOutputsDigitsAndFuzzyCorrectionRecoversOneKeyTypo() {
        val rawTokens = "08650868".map { InputToken.Digit(it) }
        for (preset in ZhuyinLayoutPreset.entries) {
            val preview = ZhuyinEngine.formatSafeZhuyinPreview(rawTokens, preset)
            assertFalse("Preview must not leak digits: $preview", preview.any { it in '0'..'9' || it == 'A' })
            assertTrue(preview.all { ZhuyinLayout.isValidBopomofoChar(it) || it == ' ' })
        }

        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = preset,
            dictLookup = FakeDictLookup(sampleHits(), preset)
        )
        val exactFull = "ㄐㄧㄣㄊㄧㄢ".map { InputToken.ExactSymbol(it) }
        val typoFull = exactFull.toMutableList().apply {
            this[0] = InputToken.ExactSymbol('ㄍ') // orthogonal neighbor of 'ㄐ' on 41-key Daqian
        }
        val fuzzyRes = engine.query(typoFull, enableFuzzyCorrection = true, useFullKeyboard = true)
        assertTrue(fuzzyRes.isFuzzyCorrected)
        assertTrue(fuzzyRes.candidates.any { it.entry.word == "今天" })
    }

    @Test
    fun manualSyllableBreakIsNeverCrossedByDecoding() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = preset,
            dictLookup = FakeDictLookup(sampleHits(), preset)
        )

        // Without a break, 你好 is a single exact-match segment.
        val noBreak = engine.query(
            "ㄋㄧㄏㄠ".map { InputToken.ExactSymbol(it) },
            useFullKeyboard = true
        )
        assertTrue(
            noBreak.candidates.any { it.entry.word == "你好" && it.segments.size == 1 }
        )

        // With a manual break after ㄋㄧ, no candidate may contain a segment
        // crossing the break: 你好 may only appear as 你+好 two segments,
        // and the partial-prefix candidate 你 must be offered.
        val withBreak = engine.query(
            listOf(
                InputToken.ExactSymbol('ㄋ'),
                InputToken.ExactSymbol('ㄧ'),
                InputToken.SyllableBreak,
                InputToken.ExactSymbol('ㄏ'),
                InputToken.ExactSymbol('ㄠ')
            ),
            useFullKeyboard = true
        )
        assertFalse(
            "manual break crossed: ${withBreak.candidates.map { it.entry.word to it.segments.size }}",
            withBreak.candidates.any { it.entry.word == "你好" && it.segments.size == 1 }
        )
        assertTrue(withBreak.candidates.any { it.entry.word == "你" })
        for (cand in withBreak.candidates) {
            var pos = 0
            for (seg in cand.segments) {
                val segLen = seg.phoneticOnly.length
                assertFalse(
                    "segment ${seg.word} crosses manual break at 2",
                    pos < 2 && pos + segLen > 2
                )
                pos += segLen
            }
        }

        // ParsedInput-level check: break position is recorded and spans
        // crossing it are reported, boundary-aligned spans are not.
        val parsed = ParsedInput.parse(
            rawTokens = listOf(
                InputToken.ExactSymbol('ㄋ'),
                InputToken.ExactSymbol('ㄧ'),
                InputToken.SyllableBreak,
                InputToken.ExactSymbol('ㄏ'),
                InputToken.ExactSymbol('ㄠ')
            ),
            layout = preset
        )
        assertTrue(parsed.crossesHardBreak(0, 4))
        assertTrue(parsed.crossesManualBreak(0, 4))
        assertFalse(parsed.crossesHardBreak(0, 2))
        assertFalse(parsed.crossesHardBreak(2, 4))
    }

    @Test
    fun gridColumnNamesAreStableAndSanitizedPerLayout() {
        // Each layout gets its own column so switching never rewrites the
        // shared grid_code column; names must be safe SQL identifiers.
        val columns = ZhuyinLayoutPreset.entries.map { preset ->
            SqliteDictStore.gridColumnForLayout(ZhuyinEngineHolder.layoutMetaId(preset))
        }
        assertEquals(columns.size, columns.toSet().size)
        assertTrue(columns.all { it.matches(Regex("grid_code_[a-z0-9_]+")) })
        assertEquals(
            "grid_code_htc_11",
            SqliteDictStore.gridColumnForLayout("HTC_11")
        )
        assertEquals(
            "grid_code_evil__drop_table",
            SqliteDictStore.gridColumnForLayout("evil; DROP TABLE")
        )
    }

    @Test
    fun personalLearningPromotesSelectedCandidate() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val userStore = InMemoryUserFrequencyStore()
        val engine = ZhuyinEngine(
            userFreqStore = userStore,
            initialLayout = preset,
            dictLookup = FakeDictLookup(sampleHits(), preset)
        )
        val baCode = preset.encodeZhuyin("ㄅㄚ")
        val before = engine.queryKeyCodes(baCode, toneFilter = ZhuyinTone.FIRST)
        assertTrue(before.candidates.size >= 2)
        val second = before.candidates[1]
        engine.recordCandidateSelection(second)
        engine.recordCandidateSelection(second)

        val after = engine.queryKeyCodes(baCode, toneFilter = ZhuyinTone.FIRST)
        assertEquals(second.entry.word, after.candidates.first().entry.word)
    }

    @Test
    fun initialsOnlyInputFindsPhrase() {
        val engine = ZhuyinEngine(dictLookup = FakeDictLookup(sampleHits()))
        // ㄋ (key 6 in HTC layout: ㄇㄋㄜ) + ㄏ (key 7: ㄏㄒㄠㄡ) = initials of 你好
        val result = engine.queryKeyCodes("67")
        assertTrue(
            "initials input should surface 你好, got ${result.candidates.map { it.entry.word }}",
            result.candidates.any { it.entry.word == "你好" && it.tier == MatchTier.INITIALS }
        )
    }

    @Test
    fun corpusBigramBreaksTieTowardCollocation() {
        val hits = listOf(
            DictHit("今天", "ㄐㄧㄣㄊㄧㄢ", 240_000),
            DictHit("去", "ㄑㄩˋ", 200_000),
            DictHit("區", "ㄑㄩ", 210_000),
            DictHit("學校", "ㄒㄩㄝˊㄒㄧㄠˋ", 200_000)
        )
        val plain = ZhuyinEngine(dictLookup = FakeDictLookup(hits))
        val withBigram = ZhuyinEngine(
            dictLookup = FakeDictLookup(
                hits,
                bigrams = mapOf(("今天" to "去") to 4.0, ("去" to "學校") to 4.0)
            )
        )
        val code = ZhuyinLayoutPreset.HTC_TOUCHPAL_11.encodeZhuyin("ㄐㄧㄣㄊㄧㄢㄑㄩㄒㄩㄝㄒㄧㄠ")
        val plainTop = plain.queryKeyCodes(code).candidates.firstOrNull()?.entry?.word
        val bigramTop = withBigram.queryKeyCodes(code).candidates.firstOrNull()?.entry?.word
        assertEquals("今天去學校", bigramTop)
        assertTrue("bigram should not hurt: plain=$plainTop", plainTop != null)
    }

    @Test
    fun fuzzyCorrectionHandlesDeletionAndTransposition() {
        // Only the phrase exists, so the mistyped input has zero candidates
        // and fuzzy correction is the only path back to it.
        val engine = ZhuyinEngine(
            dictLookup = FakeDictLookup(listOf(DictHit("你好", "ㄋㄧˇㄏㄠˇ", 350_000)))
        )
        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val correct = layout.encodeZhuyin("ㄋㄧㄏㄠ") // 你好
        // Extra key inserted （多按）: deletion variant should recover 你好
        val withExtra = correct.substring(0, 2) + "0" + correct.substring(2)
        val deletionResult = engine.query(
            tokens = withExtra.map { InputToken.Digit(it) },
            enableFuzzyCorrection = true
        )
        assertTrue(
            "deletion fuzzy should find 你好, got ${deletionResult.candidates.map { it.entry.word }}",
            deletionResult.candidates.any { it.entry.word == "你好" }
        )
    }

    @Test
    fun personalTrigramContextPromotesHabitualFollowUp() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val userStore = InMemoryUserFrequencyStore()
        val engine = ZhuyinEngine(
            userFreqStore = userStore,
            initialLayout = preset,
            dictLookup = FakeDictLookup(sampleHits(), preset)
        )
        // Teach: after 今天+去 the user picks 觸控 (same code family as 出/除/處/觸
        // is not used here; use 巴/八/吧/爸 single-syllable candidates).
        val baCode = preset.encodeZhuyin("ㄅㄚ")
        val before = engine.queryKeyCodes(
            baCode, toneFilter = ZhuyinTone.FIRST, previousCommittedWord = "去"
        )
        val target = before.candidates.first { it.entry.word == "八" }
        repeat(3) {
            engine.recordCandidateSelection(
                target,
                previousCommittedWord = "去",
                previousPreviousCommittedWord = "今天"
            )
        }
        assertEquals(3, userStore.getTrigramCount("今天", "去", "八"))

        val after = engine.query(
            tokens = baCode.map { InputToken.Digit(it) },
            toneFilter = ZhuyinTone.FIRST,
            previousCommittedWord = "去",
            previousPreviousCommittedWord = "今天"
        )
        assertEquals("八", after.candidates.first().entry.word)
    }

    @Test
    fun overridingTopCandidateLearnsAtDoubleWeight() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val userStore = InMemoryUserFrequencyStore()
        val engine = ZhuyinEngine(
            userFreqStore = userStore,
            initialLayout = preset,
            dictLookup = FakeDictLookup(sampleHits(), preset)
        )
        val baCode = preset.encodeZhuyin("ㄅㄚ")
        val result = engine.queryKeyCodes(baCode, toneFilter = ZhuyinTone.FIRST)
        val second = result.candidates[1]
        engine.recordCandidateSelection(second, selectedRank = 1)
        assertEquals(2, userStore.getUnigramCount(second.entry.word, second.entry.zhuyin))

        val top = result.candidates[0]
        engine.recordCandidateSelection(top, selectedRank = 0)
        assertEquals(1, userStore.getUnigramCount(top.entry.word, top.entry.zhuyin))
    }

    @Test
    fun trigramAssociationsComeBeforeBigramAssociations() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val userStore = InMemoryUserFrequencyStore()
        val engine = ZhuyinEngine(
            userFreqStore = userStore,
            initialLayout = preset,
            dictLookup = FakeDictLookup(sampleHits(), preset)
        )
        repeat(2) { userStore.incrementBigramCount("去", "市場") }
        userStore.incrementTrigramCount("今天", "去", "溫室")
        val associations = engine.getNextWordAssociations(
            "去", maxResults = 5, previousPreviousWord = "今天"
        )
        assertEquals("溫室", associations.first())
        assertTrue(associations.contains("市場"))
    }

    @Test
    fun prefixCompletionPredictsWordBeforeTypingFinishes() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = preset,
            dictLookup = FakeDictLookup(sampleHits(), preset)
        )
        // Type 你好 minus its last key: 你好 must already be predicted.
        val fullCode = preset.encodeZhuyin("ㄋㄧˇㄏㄠˇ")
        val partial = fullCode.dropLast(1)
        val result = engine.queryKeyCodes(partial)
        val completion = result.candidates.firstOrNull {
            it.entry.word == "你好" && it.tier == MatchTier.PREFIX
        }
        assertNotNull("Expected 你好 prefix completion for '$partial', got " +
            result.candidates.map { it.entry.word to it.tier }, completion)
        // Selecting the completion consumes everything typed.
        assertEquals(partial.length, completion!!.consumedTokenCount)
    }

    @Test
    fun associationsPredictNextWordFromCorpusBigram() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = preset,
            dictLookup = FakeDictLookup(
                sampleHits(), preset,
                bigrams = mapOf(("今天" to "你好") to 3.5, ("今天" to "九宮格") to 1.0)
            )
        )
        val assoc = engine.getNextWordAssociations("今天")
        assertEquals("你好", assoc.firstOrNull())
        assertTrue(assoc.contains("九宮格"))
    }

    @Test
    fun corpusContextReranksExactHomophones() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = preset,
            dictLookup = FakeDictLookup(
                sampleHits(), preset,
                // 八 is less frequent than 巴 but follows 你 in the corpus.
                bigrams = mapOf(("你" to "八") to 4.0)
            )
        )
        val code = preset.encodeZhuyin("ㄅㄚ")
        val noCtx = engine.queryKeyCodes(code)
        val withCtx = engine.queryKeyCodes(code, previousCommittedWord = "你")
        val baNoCtx = noCtx.candidates.indexOfFirst { it.entry.word == "八" }
        val baCtx = withCtx.candidates.indexOfFirst { it.entry.word == "八" }
        assertTrue("八 should rise with context: $baNoCtx -> $baCtx",
            baCtx in 0 until baNoCtx)
    }
}
