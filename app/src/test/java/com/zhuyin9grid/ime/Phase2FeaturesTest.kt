package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 2 unit tests:
 * 1. 41-key Spatial Soft-Key whole-sentence correction integrated into DagGridDecoder
 *    (dead-center primary only, border tap rescues 6-char sentence, single-syllable
 *    primary safeguard, fuzzy toggle OFF literal behavior).
 * 2. Safe 41-key SuperZhuyin-style abbreviation (ㄋㄏ -> 你好, ㄆˊㄧ -> 朋友,
 *    ㄅㄓㄉ -> 不知道; zero hijack on ㄊㄚ; strictly disabled in 9-grid; respects
 *    enable41KeyAbbreviation toggle and Phase 1 demotedWords).
 * 3. Thick-thumb expanded categorized candidate grid helper (Phrase vs. Single-Char
 *    partitioning and quick tone filter pills).
 */
class Phase2FeaturesTest {

    private class Phase2DictLookup(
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

        override fun queryByInitialsCode(code: String, limit: Int): List<DictHit> =
            entries.filter { row ->
                val syls = ZhuyinEngine.splitSyllables(row.hit.reading, row.hit.word.length, layout)
                    ?: return@filter false
                syls.joinToString("") { it.t9Key.take(1) } == code
            }.take(limit).map { it.hit }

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

    @Test
    fun spatialSoftKeyDeadCenterAndBorderPenaltyCalibration() {
        val keys = listOf(
            KeyBounds("ㄉ", 100f, 0f, 200f, 100f),
            KeyBounds("ㄊ", 100f, 100f, 200f, 200f),
            KeyBounds("ㄅ", 0f, 0f, 100f, 100f)
        )
        // Dead-center tap (within inner 55% core): primary only, zero neighbor
        val centerStroke = SpatialSoftKeyResolver.resolve(
            keys = keys,
            tappedKey = keys[0],
            calibratedX = 155f,
            calibratedY = 55f,
            fuzzyCorrectionEnabled = true
        )
        assertEquals(1, centerStroke.alternatives.size)
        assertEquals('ㄉ', centerStroke.alternatives[0].symbol)
        assertEquals(0.0, centerStroke.alternatives[0].spatialPenalty, 1e-9)

        // Border tap near ㄊ (bottom edge of ㄉ): emits ㄉ (0.0) and ㄊ with penalty in [-5.0, -1.8]
        val borderStroke = SpatialSoftKeyResolver.resolve(
            keys = keys,
            tappedKey = keys[0],
            calibratedX = 150f,
            calibratedY = 96f,
            fuzzyCorrectionEnabled = true
        )
        assertEquals(2, borderStroke.alternatives.size)
        assertEquals('ㄉ', borderStroke.alternatives[0].symbol)
        assertEquals('ㄊ', borderStroke.alternatives[1].symbol)
        assertTrue(
            "Expected calibrated penalty in [-5.0, -1.8], got ${borderStroke.alternatives[1].spatialPenalty}",
            borderStroke.alternatives[1].spatialPenalty in -5.0..-1.8
        )

        // Toggle OFF: even a border tap emits strictly primary only
        val offStroke = SpatialSoftKeyResolver.resolve(
            keys = keys,
            tappedKey = keys[0],
            calibratedX = 150f,
            calibratedY = 96f,
            fuzzyCorrectionEnabled = false
        )
        assertEquals(1, offStroke.alternatives.size)
    }

    @Test
    fun spatialSoftKeyRescuesSixCharSentenceViaDagGridDecoderAndRespectsGuards() {
        val dict = Phase2DictLookup(
            rows = listOf(
                DictHit("今天", "ㄐㄧㄣㄊㄧㄢ", 120_000),
                DictHit("天氣", "ㄊㄧㄢㄑㄧˋ", 95_000),
                DictHit("電氣", "ㄉㄧㄢˋㄑㄧˋ", 4_000),
                DictHit("很好", "ㄏㄣˇㄏㄠˇ", 110_000),
                DictHit("的", "ㄉㄜ˙", 120_000),
                DictHit("特", "ㄊㄜˋ", 35_000)
            ),
            bigrams = mapOf(
                ("今天" to "天氣") to 3.8,
                ("天氣" to "很好") to 3.6
            )
        )
        val engine = ZhuyinEngine(dictLookup = dict)

        // Simulate typing 今天天氣很好 where ㄊ drifted onto ㄉ border with soft neighbor ㄊ (-2.0)
        val drifted = listOf(
            InputToken.ExactSymbol('ㄐ'), InputToken.ExactSymbol('ㄧ'), InputToken.ExactSymbol('ㄣ'),
            InputToken.ExactSymbol('ㄊ'), InputToken.ExactSymbol('ㄧ'), InputToken.ExactSymbol('ㄢ'),
            InputToken.ExactSymbol(
                'ㄉ',
                listOf(WeightedSymbol('ㄉ', 0.0), WeightedSymbol('ㄊ', -2.0))
            ),
            InputToken.ExactSymbol('ㄧ'), InputToken.ExactSymbol('ㄢ'),
            InputToken.ExactSymbol('ㄑ'), InputToken.ExactSymbol('ㄧ'),
            InputToken.ExactSymbol('ㄏ'), InputToken.ExactSymbol('ㄣ'),
            InputToken.ExactSymbol('ㄏ'), InputToken.ExactSymbol('ㄠ')
        )

        val rescued = engine.query(
            tokens = drifted,
            useFullKeyboard = true,
            enableFuzzyCorrection = true
        )
        assertEquals("今天天氣很好", rescued.candidates.firstOrNull()?.entry?.word)

        // Toggle OFF: strictly literal primary keys (no soft neighbor rescue)
        val literal = engine.query(
            tokens = drifted,
            useFullKeyboard = true,
            enableFuzzyCorrection = false
        )
        assertEquals("今天電氣很好", literal.candidates.firstOrNull()?.entry?.word)

        // Single-syllable safeguard: primary ㄉㄜ (的) stays #1 over border neighbor ㄊㄜ (特)
        val singleSyl = listOf(
            InputToken.ExactSymbol(
                'ㄉ',
                listOf(WeightedSymbol('ㄉ', 0.0), WeightedSymbol('ㄊ', -1.9))
            ),
            InputToken.ExactSymbol('ㄜ')
        )
        val singleRes = engine.query(
            tokens = singleSyl,
            useFullKeyboard = true,
            enableFuzzyCorrection = true
        )
        assertEquals("的", singleRes.candidates.firstOrNull()?.entry?.word)
    }

    @Test
    fun safe41KeySuperZhuyinAbbreviationWorksAndNeverHijacksOrRunsIn9Grid() {
        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val dict = Phase2DictLookup(
            rows = listOf(
                DictHit("你好", "ㄋㄧˇㄏㄠˇ", 320_000),
                DictHit("女孩", "ㄋㄩˇㄏㄞˊ", 60_000),
                DictHit("朋友", "ㄆㄥˊㄧㄡˇ", 260_000),
                DictHit("便宜", "ㄆㄧㄢˊㄧˊ", 120_000),
                DictHit("評語", "ㄆㄧㄥˊㄩˇ", 18_000),
                DictHit("配音", "ㄆㄟˋㄧㄣ", 30_000),
                DictHit("不知道", "ㄅㄨˋㄓㄉㄠˋ", 310_000),
                DictHit("他", "ㄊㄚ", 110_000),
                DictHit("她", "ㄊㄚ", 85_000),
                DictHit("它", "ㄊㄚ", 55_000),
                DictHit("的", "ㄉㄜ˙", 120_000),
                DictHit("電腦", "ㄉㄧㄢˋㄋㄠˇ", 80_000),
                DictHit("台北", "ㄊㄞˊㄅㄟˇ", 85_000)
            ),
            layout = layout
        )
        val userStore = InMemoryUserFrequencyStore()
        val engine = ZhuyinEngine(userFreqStore = userStore, initialLayout = layout, dictLookup = dict)

        // 1. 41-key ㄋㄏ -> 你好 #1
        val nh = engine.query(
            tokens = listOf(InputToken.ExactSymbol('ㄋ'), InputToken.ExactSymbol('ㄏ')),
            useFullKeyboard = true,
            enable41KeyAbbreviation = true
        )
        assertEquals("你好", nh.candidates.firstOrNull()?.entry?.word)

        // 2. 41-key ㄆˊㄧ -> 朋友 #1 (tone 2 anchor filters out 配音 ㄆㄟˋㄧㄣ)
        val py = engine.query(
            tokens = listOf(
                InputToken.ExactSymbol('ㄆ'),
                InputToken.ToneAnchor(ZhuyinTone.SECOND),
                InputToken.ExactSymbol('ㄧ')
            ),
            useFullKeyboard = true,
            enable41KeyAbbreviation = true
        )
        assertEquals("朋友", py.candidates.firstOrNull()?.entry?.word)
        assertFalse("配音 (4th tone) must be filtered out by ㄆˊㄧ", py.candidates.any { it.entry.word == "配音" })

        // 3. 41-key ㄅㄓㄉ -> 不知道 #1
        val bzd = engine.query(
            tokens = listOf(
                InputToken.ExactSymbol('ㄅ'),
                InputToken.ExactSymbol('ㄓ'),
                InputToken.ExactSymbol('ㄉ')
            ),
            useFullKeyboard = true,
            enable41KeyAbbreviation = true
        )
        assertEquals("不知道", bzd.candidates.firstOrNull()?.entry?.word)

        // 4. 41-key exact single syllable ㄊㄚ -> 他/她/它, never hijacked
        val ta41 = engine.query(
            tokens = listOf(InputToken.ExactSymbol('ㄊ'), InputToken.ExactSymbol('ㄚ')),
            useFullKeyboard = true,
            enable41KeyAbbreviation = true
        )
        assertEquals("他", ta41.candidates.firstOrNull()?.entry?.word)
        assertTrue(ta41.candidates.none { it.tier == MatchTier.INITIALS })

        // 5. 9-grid isolation: ㄉㄜ and ㄊㄚ NEVER trigger abbreviation
        val de9 = engine.query(
            tokens = layout.encodeZhuyin("ㄉㄜ").map { InputToken.Digit(it) },
            useFullKeyboard = false,
            enable41KeyAbbreviation = true
        )
        assertTrue("9-grid ㄉㄜ must never emit INITIALS candidates", de9.candidates.none { it.tier == MatchTier.INITIALS })
        assertFalse("9-grid ㄉㄜ must not surface 電腦", de9.candidates.take(5).any { it.entry.word == "電腦" })

        val ta9 = engine.query(
            tokens = layout.encodeZhuyin("ㄊㄚ").map { InputToken.Digit(it) },
            useFullKeyboard = false,
            enable41KeyAbbreviation = true
        )
        assertTrue("9-grid ㄊㄚ must never emit INITIALS candidates", ta9.candidates.none { it.tier == MatchTier.INITIALS })
        assertFalse("9-grid ㄊㄚ must not surface 台北", ta9.candidates.take(5).any { it.entry.word == "台北" })

        // 6. Toggle OFF disables 41-key abbreviation
        val nhOff = engine.query(
            tokens = listOf(InputToken.ExactSymbol('ㄋ'), InputToken.ExactSymbol('ㄏ')),
            useFullKeyboard = true,
            enable41KeyAbbreviation = false
        )
        assertTrue("Abbreviation OFF must not emit INITIALS", nhOff.candidates.none { it.tier == MatchTier.INITIALS })

        // 7. Phase 1 demotedWords respected for abbreviation candidates
        userStore.demoteWord("你好")
        engine.invalidateCache()
        val nhDemoted = engine.query(
            tokens = listOf(InputToken.ExactSymbol('ㄋ'), InputToken.ExactSymbol('ㄏ')),
            useFullKeyboard = true,
            enable41KeyAbbreviation = true
        )
        assertEquals("女孩", nhDemoted.candidates.firstOrNull()?.entry?.word)
    }

    @Test
    fun expandedCandidateHelperPartitionsPhrasesAndSingleCharsWithToneFilter() {
        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        fun mkCand(word: String, reading: String, freq: Int): Candidate {
            val syls = ZhuyinEngine.splitSyllables(reading, word.length, layout)!!
            val phonetic = syls.joinToString("") { it.phonetic }
            val entry = DictEntry(
                word = word,
                zhuyin = reading,
                phoneticOnly = phonetic,
                t9Key = layout.encodeZhuyin(phonetic),
                initialsKey = syls.joinToString("") { it.t9Key.take(1) },
                syllables = syls,
                lastTone = syls.last().tone,
                baseFreq = freq
            )
            return Candidate(entry, MatchTier.EXACT, freq.toLong(), phonetic.length)
        }

        val input = listOf(
            mkCand("觸寶", "ㄔㄨˋㄅㄠˇ", 100_000),
            mkCand("出發", "ㄔㄨㄈㄚ", 90_000),
            mkCand("觸", "ㄔㄨˋ", 80_000),
            mkCand("出", "ㄔㄨ", 75_000),
            mkCand("除", "ㄔㄨˊ", 70_000),
            mkCand("處", "ㄔㄨˇ", 65_000),
            mkCand("觸", "ㄔㄨˋ", 50_000) // duplicate word
        )

        val all = ExpandedCandidateHelper.partitionAndFilter(input, ZhuyinTone.ANY)
        assertEquals(listOf("觸寶", "出發"), all.phrases.map { it.entry.word })
        assertEquals(listOf("觸", "出", "除", "處"), all.singleChars.map { it.entry.word })

        val fourth = ExpandedCandidateHelper.partitionAndFilter(input, ZhuyinTone.FOURTH)
        assertEquals(listOf("觸寶"), fourth.phrases.map { it.entry.word })
        assertEquals(listOf("觸"), fourth.singleChars.map { it.entry.word })

        val first = ExpandedCandidateHelper.partitionAndFilter(input, ZhuyinTone.FIRST)
        assertEquals(listOf("出發"), first.phrases.map { it.entry.word })
        assertEquals(listOf("出"), first.singleChars.map { it.entry.word })

        val second = ExpandedCandidateHelper.partitionAndFilter(input, ZhuyinTone.SECOND)
        assertTrue(second.phrases.isEmpty())
        assertEquals(listOf("除"), second.singleChars.map { it.entry.word })
    }
}
