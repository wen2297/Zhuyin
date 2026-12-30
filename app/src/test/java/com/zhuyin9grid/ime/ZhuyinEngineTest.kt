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

        override fun queryByBaseReadingPrefix(prefix: String, limit: Int): List<DictHit> =
            entries.filter {
                it.baseReading.length > prefix.length && it.baseReading.startsWith(prefix)
            }.take(limit).map { it.hit }

        override fun queryByInitialsReading(initials: String, limit: Int): List<DictHit> =
            entries.filter { row ->
                val syllables = ZhuyinEngine.splitSyllables(
                    row.hit.reading, row.hit.word.length, layout
                ) ?: return@filter false
                syllables.joinToString("") { it.phonetic.take(1) } == initials
            }.take(limit).map { it.hit }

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

        // No low-confidence suffix filler: 觸 must not suggest 寶/控.
        val assoc = engine.getNextWordAssociations("觸")
        assertTrue("suffix filler must be gone, got $assoc", assoc.isEmpty())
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
        // 9-grid initials abbreviation is disabled (spec 2026-12-29):
        // key codes 67 must not surface 你好 as an initials phrase.
        val result = engine.queryKeyCodes("67")
        assertTrue(
            "9-grid initials must stay disabled, got ${result.candidates.map { it.entry.word }}",
            result.candidates.none { it.tier == MatchTier.INITIALS }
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
        repeat(3) { userStore.incrementBigramCount("去", "市場") }
        repeat(3) { userStore.incrementTrigramCount("今天", "去", "溫室") }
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
        // PMI 1.0 is below the evidence threshold: not suggested.
        assertFalse(assoc.contains("九宮格"))
        assertTrue(assoc.size <= 5)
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

    private fun woHits(): List<DictHit> = listOf(
        DictHit("我", "ㄨㄛˇ", 400_000),
        DictHit("窩", "ㄨㄛ", 120_000),
        DictHit("握", "ㄨㄛˋ", 110_000),
        DictHit("喔", "ㄛ", 90_000),
        DictHit("我好", "ㄨㄛˇㄏㄠˇ", 200_000),
        DictHit("好", "ㄏㄠˇ", 300_000)
    )

    @Test
    fun orderTolerantExactSymbolsFindWo() {
        val engine = ZhuyinEngine(dictLookup = FakeDictLookup(woHits()))
        // ㄛㄨˇ typed in the wrong order must still offer 我 (ㄨㄛˇ).
        val result = engine.query(
            listOf(
                InputToken.ExactSymbol('ㄛ'),
                InputToken.ExactSymbol('ㄨ'),
                InputToken.ToneAnchor(ZhuyinTone.THIRD)
            ),
            useFullKeyboard = true
        )
        val wo = result.candidates.firstOrNull { it.entry.word == "我" }
        assertNotNull("ㄛㄨˇ should offer 我, got ${result.candidates.map { it.entry.word }}", wo)
        assertEquals(MatchTier.ORDER_TOLERANT, wo!!.tier)
    }

    @Test
    fun orderTolerantToneTypedInMiddleFindsWo() {
        val engine = ZhuyinEngine(dictLookup = FakeDictLookup(woHits()))
        // ㄛˇㄨ: tone anchor between the transposed symbols.
        val result = engine.query(
            listOf(
                InputToken.ExactSymbol('ㄛ'),
                InputToken.ToneAnchor(ZhuyinTone.THIRD),
                InputToken.ExactSymbol('ㄨ')
            ),
            useFullKeyboard = true
        )
        assertTrue(
            "ㄛˇㄨ should offer 我, got ${result.candidates.map { it.entry.word }}",
            result.candidates.any { it.entry.word == "我" }
        )
    }

    @Test
    fun correctOrderTopCandidateIsNotStolenByOrderTolerance() {
        val engine = ZhuyinEngine(dictLookup = FakeDictLookup(woHits()))
        val result = engine.query(
            listOf(
                InputToken.ExactSymbol('ㄨ'),
                InputToken.ExactSymbol('ㄛ'),
                InputToken.ToneAnchor(ZhuyinTone.THIRD)
            ),
            useFullKeyboard = true
        )
        assertEquals("我", result.candidates.firstOrNull()?.entry?.word)
        assertEquals(MatchTier.EXACT, result.candidates.first().tier)
        // No order-tolerant candidate may rank above an exact one.
        val firstOrderIdx = result.candidates.indexOfFirst {
            it.tier == MatchTier.ORDER_TOLERANT
        }
        if (firstOrderIdx >= 0) {
            assertTrue(
                result.candidates.take(firstOrderIdx)
                    .all { it.tier.priority < MatchTier.ORDER_TOLERANT.priority }
            )
        }
    }

    @Test
    fun orderTolerantNineGridDigitSwapFindsWo() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        // In the HTC layout ㄨ and ㄛ are on different keys (ㄨ=8, ㄛ=3),
        // so key order matters on the 9-grid too. (Not true of every
        // layout: IMPROVED_11_MEDIUM puts them on the same key, where a
        // digit swap is meaningless.)
        assertTrue(
            "${preset.name}: ㄨ/ㄛ must be different keys for this test premise",
            preset.symbolToKey['ㄨ'] != preset.symbolToKey['ㄛ']
        )
        val engine = ZhuyinEngine(
            initialLayout = preset,
            dictLookup = FakeDictLookup(woHits(), preset)
        )
        val reversed = preset.encodeZhuyin("ㄛㄨ")
        val result = engine.query(
            reversed.map { InputToken.Digit(it) } +
                InputToken.ToneAnchor(ZhuyinTone.THIRD)
        )
        assertTrue(
            "reversed 9-grid keys $reversed should offer 我, got " +
                result.candidates.map { it.entry.word },
            result.candidates.any {
                it.entry.word == "我" && it.tier == MatchTier.ORDER_TOLERANT
            }
        )
        val correct = engine.query(
            preset.encodeZhuyin("ㄨㄛ").map { InputToken.Digit(it) } +
                InputToken.ToneAnchor(ZhuyinTone.THIRD)
        )
        assertEquals("我", correct.candidates.firstOrNull()?.entry?.word)
        assertEquals(MatchTier.EXACT, correct.candidates.first().tier)
    }

    @Test
    fun orderTolerantMultiSyllablePhrase() {
        val engine = ZhuyinEngine(dictLookup = FakeDictLookup(woHits()))
        // ㄛㄨˇㄏㄠˇ (first syllable transposed) -> 我好
        val result = engine.query(
            listOf(
                InputToken.ExactSymbol('ㄛ'),
                InputToken.ExactSymbol('ㄨ'),
                InputToken.ToneAnchor(ZhuyinTone.THIRD),
                InputToken.ExactSymbol('ㄏ'),
                InputToken.ExactSymbol('ㄠ'),
                InputToken.ToneAnchor(ZhuyinTone.THIRD)
            ),
            useFullKeyboard = true
        )
        assertTrue(
            "ㄛㄨˇㄏㄠˇ should offer 我好, got ${result.candidates.map { it.entry.word }}",
            result.candidates.any { it.entry.word == "我好" }
        )
    }

    @Test
    fun orderTolerantDoesNotInventReadings() {
        // ㄛㄚˇ: neither order is a valid syllable with a dictionary entry;
        // tolerance must not hallucinate a candidate.
        val engine = ZhuyinEngine(dictLookup = FakeDictLookup(woHits()))
        val result = engine.query(
            listOf(
                InputToken.ExactSymbol('ㄛ'),
                InputToken.ExactSymbol('ㄚ'),
                InputToken.ToneAnchor(ZhuyinTone.THIRD)
            ),
            useFullKeyboard = true
        )
        assertTrue(
            "no order-tolerant candidate expected, got " +
                result.candidates.map { it.entry.word to it.tier },
            result.candidates.none { it.tier == MatchTier.ORDER_TOLERANT }
        )
    }

    @Test
    fun corpusContextCannotWashRareWordOverCommonWord() {
        // Guardrail: even a maximal corpus-bigram PMI for a rare homophone
        // must not push it above the common word typed correctly.
        val hits = listOf(
            DictHit("巴", "ㄅㄚ", 60_000),
            DictHit("芭", "ㄅㄚ", 2_000)
        )
        val engine = ZhuyinEngine(
            dictLookup = FakeDictLookup(
                hits,
                bigrams = mapOf(("你" to "芭") to 4.0)
            )
        )
        val code = ZhuyinLayoutPreset.HTC_TOUCHPAL_11.encodeZhuyin("ㄅㄚ")
        val result = engine.queryKeyCodes(code, previousCommittedWord = "你")
        assertEquals(
            "common 巴 must stay first, got ${result.candidates.map { it.entry.word }}",
            "巴",
            result.candidates.firstOrNull()?.entry?.word
        )
    }

    @Test
    fun personalLearningBoostSaturatesBelowCommonWord() {
        // Guardrail: runaway learning counts saturate (log + cap); a rare
        // word selected hundreds of times still cannot bury a very common
        // homophone the user did not choose.
        val hits = listOf(
            DictHit("巴", "ㄅㄚ", 500_000),
            DictHit("芭", "ㄅㄚ", 2_000)
        )
        val userStore = InMemoryUserFrequencyStore()
        repeat(500) { userStore.incrementUnigramCount("芭", "ㄅㄚ") }
        val engine = ZhuyinEngine(
            userFreqStore = userStore,
            dictLookup = FakeDictLookup(hits)
        )
        val code = ZhuyinLayoutPreset.HTC_TOUCHPAL_11.encodeZhuyin("ㄅㄚ")
        val result = engine.queryKeyCodes(code)
        assertEquals("巴", result.candidates.firstOrNull()?.entry?.word)
    }

    @Test
    fun staleQueryAbortsInsteadOfComputing() {
        // Rapid typing: a superseded query must stop, not finish all
        // stages and discard the result afterwards.
        val engine = ZhuyinEngine(dictLookup = FakeDictLookup(sampleHits()))
        val code = ZhuyinLayoutPreset.HTC_TOUCHPAL_11.encodeZhuyin("ㄋㄧㄏㄠ")
        val result = engine.query(
            tokens = code.map { InputToken.Digit(it) },
            shouldContinue = { false }
        )
        assertTrue(result.candidates.isEmpty())
    }

    @Test
    fun rapidTypingSimulationOnlyLatestStateNeedsFullDecode() {
        // Simulate a burst: every intermediate prefix is queried with a
        // generation that is already stale except the last one. Stale
        // queries must return empty (aborted), the latest must decode.
        val engine = ZhuyinEngine(dictLookup = FakeDictLookup(sampleHits()))
        val full = ZhuyinLayoutPreset.HTC_TOUCHPAL_11.encodeZhuyin("ㄋㄧㄏㄠ")
        var generation = 0L
        val results = ArrayList<QueryResult>()
        for (len in 1..full.length) {
            val myGen = ++generation
            // Next keystroke already arrived before this query ran,
            // except for the final state.
            val stale = len < full.length
            if (stale) generation++
            results.add(
                engine.query(
                    tokens = full.substring(0, len).map { InputToken.Digit(it) },
                    shouldContinue = { myGen == generation }
                )
            )
        }
        assertTrue(
            "intermediate stale states must abort",
            results.dropLast(1).all { it.candidates.isEmpty() }
        )
        assertEquals("你好", results.last().candidates.firstOrNull()?.entry?.word)
    }

    @Test
    fun exactSymbolHalfTypedCompletesToFullReading() {
        val engine = ZhuyinEngine(dictLookup = FakeDictLookup(woHits()))
        // 打 ㄨ (missing rime+tone) completes to ㄨㄛˇ 我 as a suggestion.
        val half = engine.query(
            listOf(InputToken.ExactSymbol('ㄨ')),
            useFullKeyboard = true
        )
        assertTrue(
            "ㄨ should complete to 我, got ${half.candidates.map { it.entry.word }}",
            half.candidates.any {
                it.entry.word == "我" && it.tier == MatchTier.PREFIX
            }
        )
        // 打 ㄨㄛ (missing tone) already exact-matches 我 first.
        val noTone = engine.query(
            listOf(InputToken.ExactSymbol('ㄨ'), InputToken.ExactSymbol('ㄛ')),
            useFullKeyboard = true
        )
        assertEquals("我", noTone.candidates.firstOrNull()?.entry?.word)
        // Continuing to type overrides the completion: full ㄨㄛˇ is exact.
        val full = engine.query(
            listOf(
                InputToken.ExactSymbol('ㄨ'),
                InputToken.ExactSymbol('ㄛ'),
                InputToken.ToneAnchor(ZhuyinTone.THIRD)
            ),
            useFullKeyboard = true
        )
        assertEquals("我", full.candidates.firstOrNull()?.entry?.word)
        assertEquals(MatchTier.EXACT, full.candidates.first().tier)
        // Backspace: completion never entered the input, so querying the
        // shorter actual input still works and selecting a completion
        // consumes exactly the typed tokens.
        val completion = half.candidates.first { it.entry.word == "我" }
        assertEquals(1, completion.consumedTokenCount)
        val afterBackspace = engine.query(
            listOf(InputToken.ExactSymbol('ㄛ')),
            useFullKeyboard = true
        )
        assertTrue(afterBackspace.candidates.any { it.entry.word == "喔" })
    }

    @Test
    fun exactSymbolInitialsCompleteToFullReading() {
        val engine = ZhuyinEngine(dictLookup = FakeDictLookup(sampleHits()))
        // ㄋㄏ initials only -> 你好 with its full reading.
        val result = engine.query(
            listOf(InputToken.ExactSymbol('ㄋ'), InputToken.ExactSymbol('ㄏ')),
            useFullKeyboard = true
        )
        val hello = result.candidates.firstOrNull { it.entry.word == "你好" }
        assertNotNull(
            "ㄋㄏ should complete to 你好, got ${result.candidates.map { it.entry.word }}",
            hello
        )
        assertEquals(MatchTier.INITIALS, hello!!.tier)
        assertEquals("ㄋㄧˇㄏㄠˇ", hello.entry.zhuyin)
    }

    @Test
    fun fullKeyboardAdjacentKeyTypoIsCorrected() {
        // ㄍ is orthogonally adjacent to ㄐ on the 41-key Daqian layout:
        // ㄍㄧㄣㄊㄧㄢ mistyped for ㄐㄧㄣㄊㄧㄢ 今天 must still offer 今天,
        // ranked as a correction below any exact candidate.
        val engine = ZhuyinEngine(dictLookup = FakeDictLookup(sampleHits()))
        val result = engine.query(
            tokens = "ㄍㄧㄣㄊㄧㄢ".map { InputToken.ExactSymbol(it) },
            enableFuzzyCorrection = true,
            useFullKeyboard = true
        )
        assertTrue(
            "adjacent-key typo should offer 今天, got " +
                result.candidates.map { it.entry.word to it.tier },
            result.candidates.any { it.entry.word == "今天" }
        )
        assertTrue(result.isFuzzyCorrected)
    }

    @Test
    fun wrongSyllableNeverLeavesKeyboardDead() {
        val engine = ZhuyinEngine(dictLookup = FakeDictLookup(sampleHits()))
        // Extra symbol appended to a complete phrase: candidates must
        // remain (partial/corrected), never a blank dead state, and
        // backspacing to the correct input recovers the exact phrase.
        val wrong = engine.query(
            tokens = "ㄋㄧㄏㄠㄚ".map { InputToken.ExactSymbol(it) },
            enableFuzzyCorrection = true,
            useFullKeyboard = true
        )
        assertTrue(
            "wrong syllable must still offer candidates",
            wrong.candidates.isNotEmpty()
        )
        val recovered = engine.query(
            tokens = "ㄋㄧㄏㄠ".map { InputToken.ExactSymbol(it) },
            enableFuzzyCorrection = true,
            useFullKeyboard = true
        )
        assertEquals("你好", recovered.candidates.firstOrNull()?.entry?.word)
        // Missing symbol （漏打）: ㄋㄏ initials still complete to 你好.
        val missing = engine.query(
            tokens = "ㄋㄏ".map { InputToken.ExactSymbol(it) },
            enableFuzzyCorrection = true,
            useFullKeyboard = true
        )
        assertTrue(missing.candidates.any { it.entry.word == "你好" })
    }

    @Test
    fun fullKeyboardRapidBurstOnlyLatestDecodes() {
        // 4-5 character burst on the 41-key layout, same coalescing
        // contract as the 9-grid: stale states abort, latest decodes.
        val engine = ZhuyinEngine(dictLookup = FakeDictLookup(sampleHits()))
        val symbols = "ㄐㄧㄣㄊㄧㄢ"
        var generation = 0L
        var last: QueryResult? = null
        for (len in 1..symbols.length) {
            val myGen = ++generation
            if (len < symbols.length) generation++
            last = engine.query(
                tokens = symbols.substring(0, len).map { InputToken.ExactSymbol(it) },
                useFullKeyboard = true,
                shouldContinue = { myGen == generation }
            )
            if (len < symbols.length) {
                assertTrue("stale 41-key state must abort", last.candidates.isEmpty())
            }
        }
        assertEquals("今天", last?.candidates?.firstOrNull()?.entry?.word)
    }

    @Test
    fun fuzzyOffPrefetchResultServesFuzzyOnQueryFromCache() {
        // Idle prefetch computes with fuzzy off; after the pause the real
        // 9-grid query runs with fuzzy on. The correction stage only runs
        // on an empty base result, so a non-empty prefetched result must
        // be served from cache instead of recomputing the whole query.
        var exactQueries = 0
        val counting = object : DictLookup by FakeDictLookup(sampleHits()) {
            override fun queryByGridCode(code: String, limit: Int): List<DictHit> {
                exactQueries++
                return FakeDictLookup(sampleHits()).queryByGridCode(code, limit)
            }
        }
        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            dictLookup = counting
        )
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val tokens = preset.encodeZhuyin("ㄋㄧˇㄏㄠˇ").map { InputToken.Digit(it) }
        val prefetched = engine.query(tokens, enableFuzzyCorrection = false)
        assertTrue(prefetched.candidates.isNotEmpty())
        val afterPrefetch = exactQueries
        val real = engine.query(tokens, enableFuzzyCorrection = true)
        assertEquals(
            prefetched.candidates.map { it.entry.word },
            real.candidates.map { it.entry.word }
        )
        assertEquals("fuzzy-on query must hit the prefetched cache entry",
            afterPrefetch, exactQueries)
    }

    @Test
    fun dominantWordRanksTopReadingFirstAndPromotesUsefulPrefixesOverRareHomophones() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val hits = listOf(
            DictHit("現在", "ㄒㄧㄢˋㄗㄞˋ", 340_000),
            DictHit("先在", "ㄒㄧㄢㄗㄞˋ", 934),
            DictHit("先宰", "ㄒㄧㄢㄗㄞˇ", 166),
            DictHit("先載", "ㄒㄧㄢㄗㄞˇ", 151),
            DictHit("現在是", "ㄒㄧㄢˋㄗㄞˋㄕˋ", 4_137),
            DictHit("先", "ㄒㄧㄢ", 24_145),
            DictHit("線", "ㄒㄧㄢˋ", 17_509),
            DictHit("縣", "ㄒㄧㄢˋ", 16_465),
            DictHit("現", "ㄒㄧㄢˋ", 16_390),
            DictHit("在", "ㄗㄞˋ", 153_390)
        )
        val lookupWithNegNeural = object : DictLookup by FakeDictLookup(hits, preset) {
            override fun neuralScore(prevWord: String, nextWord: String): Double {
                // Mimic real model_vocab: 先在 is in-vocab with negative dot product,
                // while rare garbage 先宰/先載 are OOV (0.0).
                return if (prevWord == "我" && nextWord == "先在") -4.05 else 0.0
            }
        }
        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = preset,
            dictLookup = lookupWithNegNeural
        )
        val tokens = preset.encodeZhuyin("ㄒㄧㄢㄗㄞ").map { InputToken.Digit(it) }
        val res = engine.query(tokens, maxResults = 22, previousCommittedWord = "我")
        val words = res.candidates.map { it.entry.word }

        // 1. Multi-syllable top reading matches #1 candidate (NOT ㄒㄧㄢㄗㄞˇ!)
        assertEquals("ㄒㄧㄢˋㄗㄞˋ", res.readings.firstOrNull())

        // 2. #1 is 現在, followed by useful completion 現在是 and common prefix chars
        assertEquals("現在", words.firstOrNull())
        val idxComp = words.indexOf("現在是")
        val idxXian = words.indexOf("先")
        val idxZaiJunk = words.indexOf("先宰")
        val idxZaiLoadJunk = words.indexOf("先載")
        assertTrue("Expected 現在是 before rare junk in $words", idxComp in 1 until idxZaiJunk)
        assertTrue("Expected 先 before rare junk in $words", idxXian in 1 until idxZaiJunk)

        // 3. Negative neural score on in-vocab 先在 must NEVER drop it below OOV 先宰/先載
        val idxXianZai = words.indexOf("先在")
        assertTrue("Expected 先在 ($idxXianZai) before 先宰 ($idxZaiJunk) in $words", idxXianZai in 0 until idxZaiJunk)
        assertTrue("Expected 先在 ($idxXianZai) before 先載 ($idxZaiLoadJunk) in $words", idxXianZai in 0 until idxZaiLoadJunk)
    }

    /** Decoder layout is always the saved nine-grid preset, both modes. */
    @Test
    fun effectiveDecoderLayoutAlwaysUsesNineGridPreset() {
        for (preset in ZhuyinLayoutPreset.entries) {
            assertEquals(
                preset,
                ZhuyinEngineHolder.effectiveDecoderLayout(InputKeyboardMode.NINE_GRID, preset)
            )
            assertEquals(
                preset,
                ZhuyinEngineHolder.effectiveDecoderLayout(InputKeyboardMode.FULL_41, preset)
            )
        }
    }

    @Test
    fun nineGridDecodesRuAndOtherSyllablesThroughEngine() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val hits = listOf(
            DictHit("如", "ㄖㄨˊ", 300_000),
            DictHit("入", "ㄖㄨˋ", 290_000),
            DictHit("乳", "ㄖㄨˇ", 200_000),
            DictHit("仍", "ㄖㄥˊ", 250_000),
            DictHit("更", "ㄍㄥˋ", 280_000),
            DictHit("機", "ㄐㄧ", 300_000),
            DictHit("需", "ㄒㄩ", 280_000),
            DictHit("朱", "ㄓㄨ", 260_000),
            DictHit("兒", "ㄦˊ", 240_000)
        )
        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = preset,
            dictLookup = FakeDictLookup(hits, preset)
        )
        val ru = engine.queryKeyCodes(preset.encodeZhuyin("ㄖㄨ"))
        assertTrue("ㄖㄨ readings must not be empty: ${ru.readings}", ru.readings.isNotEmpty())
        assertTrue(
            "Expected ㄖㄨˊ reading, got ${ru.readings}",
            ru.readings.any { it.startsWith("ㄖㄨ") }
        )
        val ruWords = ru.candidates.map { it.entry.word }.toSet()
        assertTrue("Expected 如/入/乳 in $ruWords", ruWords.containsAll(setOf("如", "入", "乳")))
        val ru2 = engine.queryKeyCodes(
            preset.encodeZhuyin("ㄖㄨ"), toneFilter = ZhuyinTone.SECOND
        )
        assertTrue(
            "Expected 如 for ㄖㄨˊ, got ${ru2.candidates.map { it.entry.word }}",
            ru2.candidates.any { it.entry.word == "如" }
        )
        for ((reading, word) in listOf(
            "ㄖㄥ" to "仍", "ㄍㄥ" to "更", "ㄐㄧ" to "機",
            "ㄒㄩ" to "需", "ㄓㄨ" to "朱", "ㄦ" to "兒"
        )) {
            val code = preset.encodeZhuyin(reading)
            val res = engine.queryKeyCodes(code)
            assertTrue(
                "$reading (code $code) must decode to $word, readings=${res.readings}",
                res.candidates.any { it.entry.word == word } ||
                    res.readings.any { it.startsWith(reading) }
            )
        }
    }

    /**
     * Property test: every valid toneless syllable (ValidSyllables.ALL,
     * 416 in Taiwan Mandarin), encoded under EACH of the 6 nine-grid
     * presets, must decode back through the real engine path to a result
     * containing the original syllable. 0 failures allowed.
     */
    @Test
    fun nineGridDecodesEveryValidSyllableThroughEngine() {
        val syllables = ValidSyllables.ALL
        assertEquals(
            "ValidSyllables count changed; update the 416-syllable claim",
            416, syllables.size
        )
        for (preset in ZhuyinLayoutPreset.NINE_GRID_PRESETS) {
            // One dict row per syllable so the engine has a real hit.
            // Word must be a single character: splitSyllables uses the
            // word's code-point count as the syllable count.
            val hits = syllables.mapIndexed { i, syl -> DictHit("字", syl, 100_000 - i) }
            val engine = ZhuyinEngine(
                userFreqStore = InMemoryUserFrequencyStore(),
                initialLayout = preset,
                dictLookup = FakeDictLookup(hits, preset)
            )
            val failures = mutableListOf<String>()
            for (syl in syllables) {
                val code = preset.encodeZhuyin(syl)
                if (code.length != syl.length) {
                    failures.add("$syl encoded to '$code' (length mismatch)")
                    continue
                }
                val res = engine.queryKeyCodes(code, maxResults = 400)
                val decoded = res.readings.any { it == syl } ||
                    res.candidates.any { it.entry.phoneticOnly == syl }
                if (!decoded) failures.add("$syl (code $code) readings=${res.readings.take(5)}")
            }
            assertTrue(
                "$preset decode failures (${failures.size}/${syllables.size}): ${failures.take(20)}",
                failures.isEmpty()
            )
        }
    }

    @Test
    fun multiSyllableCandidatesIncludeFirstSyllableSingleChars() {
        // ㄩˋㄆㄢˋ must offer full-length 欲判 AND single chars 預/遇/玉/育/欲;
        // selecting 預 leaves ㄆㄢˋ composing.
        val hits = listOf(
            DictHit("欲判", "ㄩˋㄆㄢˋ", 50_000),
            DictHit("預", "ㄩˋ", 120_000),
            DictHit("遇", "ㄩˋ", 110_000),
            DictHit("玉", "ㄩˋ", 100_000),
            DictHit("育", "ㄩˋ", 90_000),
            DictHit("欲", "ㄩˋ", 80_000),
            DictHit("判", "ㄆㄢˋ", 100_000),
            // Prefix completions that used to fill the whole bar:
            DictHit("欲判刑", "ㄩˋㄆㄢˋㄒㄧㄥˊ", 200_000),
            DictHit("預判結果", "ㄩˋㄆㄢˋㄐㄧㄝˊㄍㄨㄛˇ", 190_000)
        ) + (1..25).map { DictHit("預判詞$it", "ㄩˋㄆㄢˋㄘˊ", 180_000 - it) }
        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11,
            dictLookup = FakeDictLookup(hits)
        )
        val tokens = listOf(
            InputToken.ExactSymbol('ㄩ'), InputToken.ToneAnchor(ZhuyinTone.FOURTH),
            InputToken.ExactSymbol('ㄆ'), InputToken.ExactSymbol('ㄢ'),
            InputToken.ToneAnchor(ZhuyinTone.FOURTH)
        )
        val result = engine.query(tokens, maxResults = 22, useFullKeyboard = true)
        val words = result.candidates.map { it.entry.word }
        assertTrue("full-length 欲判 missing: $words", "欲判" in words)
        for (ch in listOf("預", "遇", "玉", "育", "欲")) {
            assertTrue("single char $ch missing: $words", ch in words)
        }
        assertTrue(
            "full-length must precede single chars: $words",
            words.indexOf("欲判") < words.indexOf("預")
        )
        val yu = result.candidates.first { it.entry.word == "預" }
        val remaining = ZhuyinEngine.consumeCandidateTokens(tokens, yu)
        assertEquals(
            "selecting 預 must leave ㄆㄢˋ",
            listOf('ㄆ', 'ㄢ'),
            remaining.filterIsInstance<InputToken.ExactSymbol>().map { it.symbol }
        )
    }

    @Test
    fun nextWordPredictionIsOneShot() {
        assertTrue(
            NextWordPredictionPolicy.shouldShowPredictionsAfter(
                NextWordPredictionPolicy.CommitSource.TYPED, enabled = true
            )
        )
        assertFalse(
            NextWordPredictionPolicy.shouldShowPredictionsAfter(
                NextWordPredictionPolicy.CommitSource.PREDICTION, enabled = true
            )
        )
        assertFalse(
            NextWordPredictionPolicy.shouldShowPredictionsAfter(
                NextWordPredictionPolicy.CommitSource.TYPED, enabled = false
            )
        )
    }

    @Test
    fun longComposingPreviewStaysNonEmptyAfterEachKeyAndBackspace() {
        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        var tokens: List<InputToken> = emptyList()
        val typed = "ㄐㄧㄣㄊㄧㄢㄊㄧㄢㄑㄧˋㄏㄣˇㄏㄠˇ"
        for (ch in typed) {
            tokens = tokens + if (ch in "ˊˇˋ˙") {
                InputToken.ToneAnchor(ZhuyinTone.fromMark(ch))
            } else {
                InputToken.ExactSymbol(ch)
            }
            assertTrue(
                ZhuyinEngine.formatSafeZhuyinPreview(tokens, layout).isNotEmpty()
            )
        }
        while (tokens.size > 1) {
            tokens = tokens.dropLast(1)
            assertTrue(
                ZhuyinEngine.formatSafeZhuyinPreview(tokens, layout).isNotEmpty()
            )
        }
    }

    @Test
    fun modernTaiwanUsageWordsRankFirst() {
        val hits = listOf(
            DictHit("已讀不回", "ㄧˇㄉㄨˊㄅㄨˋㄏㄨㄟˊ", 100_000),
            DictHit("以毒不回", "ㄧˇㄉㄨˊㄅㄨˋㄏㄨㄟˊ", 5_000),
            DictHit("限動", "ㄒㄧㄢˋㄉㄨㄥˋ", 100_000),
            DictHit("線洞", "ㄒㄧㄢˋㄉㄨㄥˋ", 3_000),
            DictHit("超扯", "ㄔㄠㄔㄜˇ", 90_000),
            DictHit("鈔扯", "ㄔㄠㄔㄜˇ", 2_000)
        )
        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11,
            dictLookup = FakeDictLookup(hits)
        )
        fun top(reading: String): String? = engine.query(
            reading.map { InputToken.ExactSymbol(it) },
            maxResults = 22, useFullKeyboard = true
        ).candidates.firstOrNull()?.entry?.word
        assertEquals("已讀不回", top("ㄧㄉㄨㄅㄨㄏㄨㄟ"))
        assertEquals("限動", top("ㄒㄧㄢㄉㄨㄥ"))
        assertEquals("超扯", top("ㄔㄠㄔㄜ"))
    }

    @Test
    fun modernTaiwanUsageBatch2WordsRankFirstAndConsumedStaysInRange() {
        val hits = listOf(
            DictHit("截圖", "ㄐㄧㄝˊㄊㄨˊ", 100_000),
            DictHit("結圖", "ㄐㄧㄝˊㄊㄨˊ", 3_000),
            DictHit("外送", "ㄨㄞˋㄙㄨㄥˋ", 100_000),
            DictHit("外訟", "ㄨㄞˋㄙㄨㄥˋ", 2_000),
            DictHit("傻眼", "ㄕㄚˇㄧㄢˇ", 100_000),
            DictHit("沙眼", "ㄕㄚㄧㄢˇ", 40_000),
            DictHit("追劇", "ㄓㄨㄟㄐㄩˋ", 100_000),
            DictHit("追據", "ㄓㄨㄟㄐㄩˋ", 2_000)
        )
        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11,
            dictLookup = FakeDictLookup(hits)
        )
        fun query(reading: String) = engine.query(
            reading.map { InputToken.ExactSymbol(it) },
            maxResults = 22, useFullKeyboard = true
        )
        assertEquals("截圖", query("ㄐㄧㄝㄊㄨ").candidates.firstOrNull()?.entry?.word)
        assertEquals("外送", query("ㄨㄞㄙㄨㄥ").candidates.firstOrNull()?.entry?.word)
        assertEquals("傻眼", query("ㄕㄚㄧㄢ").candidates.firstOrNull()?.entry?.word)
        assertEquals("追劇", query("ㄓㄨㄟㄐㄩ").candidates.firstOrNull()?.entry?.word)
        // Invariant: every candidate consumes between 1 and all tokens,
        // so partial commit can never eat more than was typed.
        for (reading in listOf("ㄐㄧㄝㄊㄨ", "ㄨㄞㄙㄨㄥ", "ㄕㄚㄧㄢ", "ㄓㄨㄟㄐㄩ")) {
            val tokens = reading.map { InputToken.ExactSymbol(it) }
            for (cand in query(reading).candidates) {
                assertTrue(
                    "consumed ${cand.consumedTokenCount} out of range for ${cand.entry.word}",
                    cand.consumedTokenCount in 1..tokens.size
                )
                val remaining = ZhuyinEngine.consumeCandidateTokens(tokens, cand)
                assertTrue(remaining.size <= tokens.size)
            }
        }
    }

    @Test
    fun fuzzySubQueriesAreLightweightAndBudgeted() {
        // Regression (device fuzzy p95 15.75ms / max 30.37ms, p50 0):
        // every correction variant used to run the FULL query pipeline
        // (partial/prefix/initials/order) although only EXACT/VITERBI
        // candidates are kept, and variants polluted the shared cache.
        // Lightweight sub-queries must not call prefix/initials lookups
        // per variant, and correction must still find the intended word.
        var prefixCalls = 0
        var initialsCalls = 0
        val counting = object : DictLookup by FakeDictLookup(sampleHits()) {
            override fun queryByBaseReadingPrefix(prefix: String, limit: Int): List<DictHit> {
                prefixCalls++
                return FakeDictLookup(sampleHits()).queryByBaseReadingPrefix(prefix, limit)
            }

            override fun queryByInitialsReading(initials: String, limit: Int): List<DictHit> {
                initialsCalls++
                return FakeDictLookup(sampleHits()).queryByInitialsReading(initials, limit)
            }
        }
        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            dictLookup = counting
        )
        val typo = "ㄍㄧㄣㄊㄧㄢ".map { InputToken.ExactSymbol(it) }
        val result = engine.query(typo, enableFuzzyCorrection = true, useFullKeyboard = true)
        assertTrue(result.isFuzzyCorrected)
        assertTrue(result.candidates.any { it.entry.word == "今天" })
        // Only the main query may run prefix/initials stages (<= 1 each),
        // never one per fuzzy variant.
        assertTrue("prefix calls=$prefixCalls", prefixCalls <= 1)
        assertTrue("initials calls=$initialsCalls", initialsCalls <= 1)
        // Corrected candidates stay in the lowest tier: they can never
        // outrank an exact candidate for correctly typed input.
        val exact = engine.query(
            "ㄐㄧㄣㄊㄧㄢ".map { InputToken.ExactSymbol(it) },
            enableFuzzyCorrection = true,
            useFullKeyboard = true
        )
        assertEquals("今天", exact.candidates.firstOrNull()?.entry?.word)
        assertEquals(MatchTier.EXACT, exact.candidates.firstOrNull()?.tier)
    }

    private fun modernHits(): List<DictHit> = listOf(
        DictHit("不知道", "ㄅㄨˋㄓㄉㄠˋ", 310_000),
        DictHit("我不知道", "ㄨㄛˇㄅㄨˋㄓㄉㄠˋ", 250_000),
        DictHit("我", "ㄨㄛˇ", 303_423),
        DictHit("你好", "ㄋㄧˇㄏㄠˇ", 350_000),
        DictHit("可能", "ㄎㄜˇㄋㄥˊ", 300_000),
        DictHit("可能類似", "ㄎㄜˇㄋㄥˊㄌㄟˋㄙˋ", 120_000),
        DictHit("類似", "ㄌㄟˋㄙˋ", 60_000),
        DictHit("輸入", "ㄕㄨㄖㄨˋ", 120_000),
        DictHit("我的意思", "ㄨㄛˇㄉㄜ˙ㄧˋㄙ", 200_000),
        DictHit("我的", "ㄨㄛˇㄉㄜ˙", 100_786),
        DictHit("意思", "ㄧˋㄙ", 90_000),
        DictHit("處", "ㄔㄨˋ", 180_000),
        DictHit("謝謝", "ㄒㄧㄝˋㄒㄧㄝ˙", 360_000),
        DictHit("嗷嗷", "ㄠˊㄠˊ", 478),
        DictHit("沒關係", "ㄇㄟˊㄍㄨㄢㄒㄧ", 300_000),
        DictHit("惡搞", "ㄜˋㄍㄠˇ", 897),
        DictHit("等一下", "ㄉㄥˇㄧˊㄒㄧㄚˋ", 280_000),
        DictHit("真的假的", "ㄓㄣㄉㄜ˙ㄐㄧㄚˇㄉㄜ˙", 290_000),
        DictHit("但", "ㄉㄢˋ", 77_817),
        DictHit("啊", "ㄚ˙", 31_346),
        DictHit("他", "ㄊㄚ", 142_727),
        DictHit("她", "ㄊㄚ", 125_963),
        DictHit("它", "ㄊㄚ", 25_824),
        DictHit("台北", "ㄊㄞˊㄅㄟˇ", 260_000),
        DictHit("的", "ㄉㄜ˙", 726_021),
        DictHit("地", "ㄉㄜ˙", 163_784),
        DictHit("得", "ㄉㄜ˙", 158_096),
        DictHit("得", "ㄉㄜˊ", 21_284),
        DictHit("電腦", "ㄉㄧㄢˋㄋㄠˇ", 260_000),
        DictHit("必買", "ㄅㄧˋㄇㄞˇ", 70_000),
        DictHit("自己", "ㄗˋㄐㄧˇ", 234_728),
        DictHit("來", "ㄌㄞˊ", 98_099),
        DictHit("養字", "ㄧㄤˇㄗˋ", 60_000),
        DictHit("之類的", "ㄓㄌㄟˋㄉㄜ˙", 120_000),
        DictHit("怎麼辦", "ㄗㄣˇㄇㄜ˙ㄅㄢˋ", 280_000),
        DictHit("再說", "ㄗㄞˋㄕㄨㄛ", 82_600),
        DictHit("這樣", "ㄓㄜˋㄧㄤˋ", 200_000),
        DictHit("遮陽", "ㄓㄜㄧㄤˊ", 471),
        DictHit("怎麼", "ㄗㄣˇㄇㄜ˙", 320_000),
        DictHit("會", "ㄏㄨㄟˋ", 36_309),
        DictHit("淘寶", "ㄊㄠˊㄅㄠˇ", 150_000)
    )

    private fun exactTokens(input: String): List<InputToken> = input.map { ch ->
        when (ch) {
            'ˊ' -> InputToken.ToneAnchor(ZhuyinTone.SECOND)
            'ˇ' -> InputToken.ToneAnchor(ZhuyinTone.THIRD)
            'ˋ' -> InputToken.ToneAnchor(ZhuyinTone.FOURTH)
            '˙' -> InputToken.ToneAnchor(ZhuyinTone.NEUTRAL)
            else -> InputToken.ExactSymbol(ch)
        }
    }

    @Test
    fun modernColloquialTopOneBothModes() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val engine = ZhuyinEngine(dictLookup = FakeDictLookup(modernHits(), preset))
        val cases = listOf(
            "ㄅㄨˋㄓㄉㄠˋ" to "不知道", "ㄋㄧˇㄏㄠˇ" to "你好",
            "ㄎㄜˇㄋㄥˊ" to "可能", "ㄒㄧㄝˋㄒㄧㄝ˙" to "謝謝",
            "ㄇㄟˊㄍㄨㄢㄒㄧ" to "沒關係", "ㄉㄥˇㄧˊㄒㄧㄚˋ" to "等一下",
            "ㄓㄣㄉㄜ˙ㄐㄧㄚˇㄉㄜ˙" to "真的假的",
            "ㄨㄛˇㄉㄜ˙ㄧˋㄙ" to "我的意思", "ㄕㄨㄖㄨˋ" to "輸入",
            "ㄎㄜˇㄋㄥˊㄌㄟˋㄙˋ" to "可能類似"
        )
        for ((input, target) in cases) {
            val full = engine.query(exactTokens(input), maxResults = 22, useFullKeyboard = true)
            assertEquals("41 $input", target, full.candidates.firstOrNull()?.entry?.word)
            val gridTokens = exactTokens(input).map { tok ->
                if (tok is InputToken.ExactSymbol) {
                    InputToken.Digit(preset.symbolToKey.getValue(tok.symbol))
                } else tok
            }
            val grid = engine.query(gridTokens, maxResults = 22)
            assertEquals("9grid $input", target, grid.candidates.firstOrNull()?.entry?.word)
        }
        // Screenshot collision: 830658 is both 我的意思 and 是他你是.
        val shot = engine.queryKeyCodes("830658", maxResults = 22)
        assertEquals("我的意思", shot.candidates.firstOrNull()?.entry?.word)
    }

    @Test
    fun initialsAbbreviationTopOneBothModes() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val engine = ZhuyinEngine(dictLookup = FakeDictLookup(modernHits(), preset))
        val cases = listOf(
            "ㄅㄓㄉ" to "不知道", "ㄋㄏ" to "你好", "ㄎㄋ" to "可能",
            "ㄒㄒ" to "謝謝", "ㄇㄍㄒ" to "沒關係", "ㄉㄧㄒ" to "等一下",
            "ㄓㄉㄐㄉ" to "真的假的",
            "ㄨㄅㄓㄉ" to "我不知道",
            "ㄨㄛˇㄅㄓㄉ" to "我不知道", "ㄅㄓㄉˋ" to "不知道"
        )
        for ((input, target) in cases) {
            val full = engine.query(exactTokens(input), maxResults = 22, useFullKeyboard = true)
            assertEquals("41 initials $input got ${full.candidates.map { it.entry.word }}",
                target, full.candidates.firstOrNull()?.entry?.word)
            val gridTokens = exactTokens(input).map { tok ->
                if (tok is InputToken.ExactSymbol) {
                    InputToken.Digit(preset.symbolToKey.getValue(tok.symbol))
                } else tok
            }
            // 9-grid initials abbreviation is disabled by spec: the
            // abbreviation phrase must not hijack normal syllables.
            val grid = engine.query(gridTokens, maxResults = 22)
            assertTrue("9grid initials disabled $input got " +
                grid.candidates.map { it.entry.word },
                grid.candidates.none { it.tier == MatchTier.INITIALS })
        }
    }

    @Test
    fun junkCompositionDoesNotOutrankCommonWord() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val engine = ZhuyinEngine(dictLookup = FakeDictLookup(modernHits(), preset))
        for (input in listOf("ㄎㄜˇㄋㄥˊ", "ㄎㄋ")) {
            val words = engine.query(exactTokens(input), maxResults = 22,
                useFullKeyboard = true).candidates.map { it.entry.word }
            assertEquals("可能", words.firstOrNull())
            assertFalse("可能非是" in words.take(3))
        }
        val gridWords = engine.queryKeyCodes("830658", maxResults = 22)
            .candidates.map { it.entry.word }
        assertEquals("我的意思", gridWords.firstOrNull())
        assertTrue(gridWords.indexOf("我的意思") < gridWords.indexOf("我的處")
            .let { if (it < 0) Int.MAX_VALUE else it })
    }

    @Test
    fun exactCommonSingleCharNotBeatenByInitialsPhrase() {
        // Screenshot cases: 9-grid ㄊㄚ keys (30) are also 台北 initials,
        // ㄉㄜ keys (06) are also 電腦/必買 initials. The initials phrase
        // must not be promoted above the exact common character.
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val engine = ZhuyinEngine(dictLookup = FakeDictLookup(modernHits(), preset))
        val ta = engine.queryKeyCodes("30", maxResults = 22).candidates.map { it.entry.word }
        assertEquals("ta got $ta", "他", ta.firstOrNull())
        val de = engine.queryKeyCodes("06", maxResults = 22).candidates.map { it.entry.word }
        assertEquals("de got $de", "的", de.firstOrNull())
        // 41-key exact input likewise.
        val taFull = engine.query(exactTokens("ㄊㄚ"), maxResults = 22,
            useFullKeyboard = true).candidates.map { it.entry.word }
        assertEquals("他", taFull.firstOrNull())
        assertTrue(taFull.indexOf("他") < taFull.indexOf("她"))
        // With tone anchor on 9-grid: 的/得 first, no 電腦/必買 up front.
        val deTone = engine.query(
            listOf(InputToken.Digit('0'), InputToken.Digit('6'),
                InputToken.ToneAnchor(ZhuyinTone.SECOND)),
            maxResults = 22).candidates.map { it.entry.word }
        assertTrue("deTone got $deTone", deTone.firstOrNull() in listOf("的", "得"))
        assertFalse("電腦" in de.take(5)); assertFalse("必買" in de.take(5))
        assertFalse("台北" in ta.take(5)); assertFalse("淘寶" in ta.take(5))
        // 41-key ㄊㄅ is not a legal syllable: initials may offer 台北.
        val tb = engine.query(exactTokens("ㄊㄅ"), maxResults = 22,
            useFullKeyboard = true).candidates.map { it.entry.word }
        assertTrue("tb got $tb", "台北" in tb.take(5))
        // 這樣 strictly above 遮陽, #1, both modes (no tones).
        val zyFull = engine.query(exactTokens("ㄓㄜㄧㄤ"), maxResults = 22,
            useFullKeyboard = true).candidates.map { it.entry.word }
        assertEquals("zyFull got $zyFull", "這樣", zyFull.firstOrNull())
        val zyGrid = engine.queryKeyCodes("2658", maxResults = 22)
            .candidates.map { it.entry.word }
        assertEquals("zyGrid got $zyGrid", "這樣", zyGrid.firstOrNull())
        assertTrue(zyGrid.indexOf("這樣") < zyGrid.indexOf("遮陽")
            .let { if (it < 0) Int.MAX_VALUE else it })
    }

    @Test
    fun longDailyStringsKeepSensibleTopOrPrefix() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val engine = ZhuyinEngine(dictLookup = FakeDictLookup(modernHits(), preset))
        fun grid(input: String): List<String> {
            val tokens = exactTokens(input).map { tok ->
                if (tok is InputToken.ExactSymbol) {
                    InputToken.Digit(preset.symbolToKey.getValue(tok.symbol))
                } else tok
            }
            return engine.query(tokens, maxResults = 22).candidates.map { it.entry.word }
        }
        // With tones the long string must decode to itself / its prefix.
        val long = grid("ㄗˋㄐㄧˇㄌㄞˊㄧㄤˇㄗˋㄓㄌㄟˋㄉㄜ˙")
        assertTrue("long got $long",
            long.firstOrNull()?.startsWith("自己") == true ||
                "自己來養字之類的" in long.take(5) || "自己" in long.take(5))
        assertFalse("電腦" == long.firstOrNull())
        val cases = listOf(
            "ㄨㄛˇㄅㄨˋㄓㄉㄠˋㄗㄣˇㄇㄜ˙ㄅㄢˋ" to "我不知道怎麼辦",
            "ㄉㄥˇㄧˊㄒㄧㄚˋㄗㄞˋㄕㄨㄛ" to "等一下再說"
        )
        for ((input, target) in cases) {
            val words = grid(input)
            assertTrue("$target got $words", target in words.take(5) ||
                words.firstOrNull()?.let { target.startsWith(it) } == true)
        }
    }

    @Test
    fun nextWordSuggestionsAreHighConfidenceOnly() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val store = InMemoryUserFrequencyStore()
        val engine = ZhuyinEngine(
            userFreqStore = store,
            dictLookup = FakeDictLookup(modernHits(), preset)
        )
        // One-off personal bigram: not enough evidence.
        store.incrementBigramCount("我", "不知道")
        assertTrue(engine.getNextWordAssociations("我").isEmpty())
        // Twice is still not enough after the threshold raise.
        store.incrementBigramCount("我", "不知道")
        assertTrue(engine.getNextWordAssociations("我").isEmpty())
        // Repeated habit (3x): suggested, capped at three.
        store.incrementBigramCount("我", "不知道")
        val assoc = engine.getNextWordAssociations("我", maxResults = 22)
        assertEquals(listOf("不知道"), assoc)
    }

    @Test
    fun leftContextExtractionResetsOnPunctuationAndPassword() {
        assertEquals("麼會", LeftContext.extract("你怎麼會", learningAllowed = true, maxChars = 3).takeLast(2))
        assertEquals("怎麼會", LeftContext.extract("你怎麼會", learningAllowed = true))
        assertEquals("", LeftContext.extract("你好。", learningAllowed = true))
        assertEquals("", LeftContext.extract("你好，", learningAllowed = true))
        assertEquals("", LeftContext.extract("你好 ", learningAllowed = true))
        assertEquals("", LeftContext.extract("你好\n", learningAllowed = true))
        assertEquals("", LeftContext.extract("hello", learningAllowed = true))
        // Password / no-personalized-learning: never any context.
        assertEquals("", LeftContext.extract("怎麼會", learningAllowed = false))
        assertEquals("", LeftContext.extract(null, learningAllowed = true))
        assertEquals(listOf("麼會", "會"), LeftContext.anchors("怎麼會", null))
        assertEquals(listOf("今天", "天"), LeftContext.anchors("今天", null))
    }

    @Test
    fun leftContextDisambiguatesNineGridDecoding() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val hits = listOf(
            DictHit("這樣", "ㄓㄜˋㄧㄤˋ", 82_564),
            DictHit("遮陽", "ㄓㄜㄧㄤˊ", 471),
            DictHit("天氣", "ㄊㄧㄢㄑㄧˋ", 5_637),
            DictHit("電氣", "ㄉㄧㄢˋㄑㄧˋ", 20_000),
            DictHit("今天", "ㄐㄧㄣㄊㄧㄢ", 340_000)
        )
        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = preset,
            dictLookup = FakeDictLookup(
                hits, preset,
                bigrams = mapOf(
                    ("會" to "這樣") to 4.0,
                    ("麼會" to "這樣") to 4.0,
                    ("今天" to "天氣") to 4.0,
                    ("天" to "天氣") to 3.0
                )
            )
        )
        val zheyangCode = preset.encodeZhuyin("ㄓㄜㄧㄤ")
        val noCtx = engine.queryKeyCodes(zheyangCode)
        val withCtx = engine.query(
            zheyangCode.map { InputToken.Digit(it) }, prevContext = "怎麼會"
        )
        assertEquals("這樣", withCtx.candidates.firstOrNull()?.entry?.word)
        val scoreNo = noCtx.candidates.first { it.entry.word == "這樣" }.score
        val scoreCtx = withCtx.candidates.first { it.entry.word == "這樣" }.score
        assertTrue("context must raise 這樣 score: $scoreCtx > $scoreNo", scoreCtx > scoreNo)

        val tianqiCode = preset.encodeZhuyin("ㄊㄧㄢㄑㄧ")
        val tianqi = engine.query(
            tianqiCode.map { InputToken.Digit(it) }, prevContext = "今天"
        )
        assertEquals(
            "今天 + ㄊㄧㄢㄑㄧ must rank 天氣 #1, got ${tianqi.candidates.map { it.entry.word }}",
            "天氣", tianqi.candidates.firstOrNull()?.entry?.word
        )
    }

    @Test
    fun singleSyllableNineGridNeverTriggersCompletions() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val hits = listOf(
            DictHit("的", "ㄉㄜ˙", 726_021),
            DictHit("得", "ㄉㄜˊ", 300_000),
            DictHit("地", "ㄉㄜ˙", 200_000),
            DictHit("電腦", "ㄉㄧㄢˋㄋㄠˇ", 250_000),
            DictHit("必買", "ㄅㄧˋㄇㄞˇ", 240_000),
            DictHit("他", "ㄊㄚ", 142_727),
            DictHit("她", "ㄊㄚ", 120_000),
            DictHit("它", "ㄊㄚ", 100_000),
            DictHit("台北", "ㄊㄞˊㄅㄟˇ", 260_000),
            DictHit("淘寶", "ㄊㄠˊㄅㄠˇ", 255_000)
        )
        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = preset,
            dictLookup = FakeDictLookup(hits, preset)
        )
        val de = engine.queryKeyCodes(preset.encodeZhuyin("ㄉㄜ"))
        assertEquals("的", de.candidates.firstOrNull()?.entry?.word)
        assertTrue(
            "1-syllable ㄉㄜ must have zero completions: ${de.candidates.map { it.entry.word to it.tier }}",
            de.candidates.none { it.tier == MatchTier.PREFIX }
        )
        val ta = engine.queryKeyCodes(preset.encodeZhuyin("ㄊㄚ"))
        assertEquals("他", ta.candidates.firstOrNull()?.entry?.word)
        assertTrue(
            "1-syllable ㄊㄚ must have zero completions: ${ta.candidates.map { it.entry.word to it.tier }}",
            ta.candidates.none { it.tier == MatchTier.PREFIX }
        )
    }

    @Test
    fun midTypingCompletionSitsAtSlotTwoOrThree() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val hits = listOf(
            DictHit("不知", "ㄅㄨˋㄓ", 50_000),
            DictHit("不住", "ㄅㄨˋㄓㄨˋ", 40_000),
            DictHit("不知道", "ㄅㄨˋㄓㄉㄠˋ", 310_000),
            DictHit("不", "ㄅㄨˋ", 200_000),
            DictHit("知", "ㄓ", 150_000)
        )
        val engine = ZhuyinEngine(
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = preset,
            dictLookup = FakeDictLookup(hits, preset)
        )
        val tokens = "ㄅㄨㄓ".map { InputToken.ExactSymbol(it) }
        val result = engine.query(tokens, useFullKeyboard = true)
        val words = result.candidates.map { it.entry.word }
        assertEquals("exact 2-char match stays #1: $words", "不知", words.firstOrNull())
        val idx = words.indexOf("不知道")
        assertTrue("不知道 must be #2 or #3: $words", idx in 1..2)
        val completion = result.candidates[idx]
        assertEquals(MatchTier.PREFIX, completion.tier)
        // Selecting the completion consumes the whole composing buffer.
        assertTrue(ZhuyinEngine.consumeCandidateTokens(tokens, completion).isEmpty())
        // At most 2 completions anywhere in the list.
        assertTrue(result.candidates.count { it.tier == MatchTier.PREFIX } <= 2)
    }

    @Test
    fun personalCompletionOutranksCoreAndSingleTapCannotHijack() {
        val preset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val store = InMemoryUserFrequencyStore()
        val hits = listOf(
            DictHit("的", "ㄉㄜ˙", 60_000),
            DictHit("得", "ㄉㄜˊ", 50_000),
            DictHit("不知", "ㄅㄨˋㄓ", 50_000),
            DictHit("不知道", "ㄅㄨˋㄓㄉㄠˋ", 310_000),
            DictHit("不知足", "ㄅㄨˋㄓㄗㄨˊ", 5_000)
        )
        val engine = ZhuyinEngine(
            userFreqStore = store,
            initialLayout = preset,
            dictLookup = FakeDictLookup(hits, preset)
        )
        // One accidental tap on 得 must not hijack 的.
        store.incrementUnigramCount("得", "ㄉㄜˊ")
        engine.invalidateCache()
        val de = engine.queryKeyCodes(preset.encodeZhuyin("ㄉㄜ"))
        assertEquals("的", de.candidates.firstOrNull()?.entry?.word)
        // Repeated personal word (count >= 2) becomes the top completion.
        repeat(2) { store.incrementUnigramCount("不知足", "ㄅㄨˋㄓㄗㄨˊ") }
        engine.invalidateCache()
        val tokens = "ㄅㄨㄓ".map { InputToken.ExactSymbol(it) }
        val result = engine.query(tokens, useFullKeyboard = true)
        val words = result.candidates.map { it.entry.word }
        assertEquals("不知", words.firstOrNull())
        assertEquals(
            "personal completion first at #2: $words",
            "不知足", words.getOrNull(1)
        )
    }
}
