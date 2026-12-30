package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Phase 1 unit tests:
 * 1. Unified log-probability calibration & everyday ranking sanity (這樣 > 遮陽, 輸入 #1,
 *    9-grid ㄉㄜ -> 的/得/地 without 電腦, 9-grid ㄊㄚ -> 他/她/它 without 台北).
 * 2. Gramambular2-style DAG-DP Node Override (in-place tap-to-edit preserving trailing syllables).
 * 3. Long-press candidate demotion & user-word deletion with JSON persistence & re-select recovery.
 * 4. Backward compatibility loading legacy user_lexicon.json without `demotedWords`.
 */
class DagGridDecoderAndDemoteTest {

    private class TestDictLookup(
        rows: List<DictHit>,
        private val layout: ZhuyinLayoutPreset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11,
        private val bigrams: Map<Pair<String, String>, Double> = emptyMap()
    ) : DictLookup {
        private data class Row(val hit: DictHit, val base: String, val grid: String)

        private val entries = rows.map { hit ->
            val base = hit.reading.filter { it !in "ˊˇˋ˙ˉ" }
            Row(hit, base, layout.encodeZhuyin(base))
        }.sortedByDescending { it.hit.freq }

        override fun queryByGridCode(code: String, limit: Int): List<DictHit> =
            entries.filter { it.grid == code }.take(limit).map { it.hit }

        override fun queryByBaseReading(baseReading: String, limit: Int): List<DictHit> =
            entries.filter { it.base == baseReading }.take(limit).map { it.hit }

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
    fun unifiedLogProbCalibrationAndEverydayRankingSanity() {
        // Unified log-prob stays cleanly in [-12.0, -0.5] and caps anomalous single-char spikes (處=180k)
        val p0 = UnifiedLogProb.calibrate(0, 1)
        val pCap = UnifiedLogProb.calibrate(120_000, 1)
        val pSpike = UnifiedLogProb.calibrate(180_000, 1)
        assertTrue("min bound >= -12.0", p0 >= UnifiedLogProb.MIN_LOG_PROB)
        assertTrue("max bound <= -0.5", pCap <= UnifiedLogProb.MAX_LOG_PROB)
        assertEquals("Single-char spike above 120k must be capped", pCap, pSpike, 1e-9)
        assertTrue("Override score 0.0 strictly beats any negative logProb", UnifiedLogProb.OVERRIDE_SCORE > pCap)

        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val dict = TestDictLookup(
            rows = listOf(
                DictHit("這樣", "ㄓㄜˋㄧㄤˋ", 82_000),
                DictHit("遮陽", "ㄓㄜㄧㄤˊ", 471),
                DictHit("輸入", "ㄕㄨㄖㄨˋ", 48_000),
                DictHit("書入", "ㄕㄨㄖㄨˋ", 120),
                DictHit("的", "ㄉㄜ˙", 120_000),
                DictHit("得", "ㄉㄜˊ", 65_000),
                DictHit("地", "ㄉㄜ˙", 40_000),
                DictHit("電腦", "ㄉㄧㄢˋㄋㄠˇ", 75_000),
                DictHit("他", "ㄊㄚ", 110_000),
                DictHit("她", "ㄊㄚ", 85_000),
                DictHit("它", "ㄊㄚ", 55_000),
                DictHit("台北", "ㄊㄞˊㄅㄟˇ", 80_000)
            ),
            layout = layout
        )
        val engine = ZhuyinEngine(InMemoryUserFrequencyStore(), layout, dict)

        // ㄓㄜ ㄧㄤ -> 這樣 #1 strictly ahead of 遮陽
        val zheyang = engine.query(
            tokens = listOf('ㄓ', 'ㄜ', 'ㄧ', 'ㄤ').map { InputToken.ExactSymbol(it) },
            useFullKeyboard = true
        )
        assertEquals("這樣", zheyang.candidates.first().entry.word)

        // ㄕㄨ ㄖㄨ -> 輸入 #1
        val shuru = engine.query(
            tokens = listOf('ㄕ', 'ㄨ', 'ㄖ', 'ㄨ').map { InputToken.ExactSymbol(it) },
            useFullKeyboard = true
        )
        assertEquals("輸入", shuru.candidates.first().entry.word)

        // 9-grid ㄉㄜ -> 的/得/地 (no 電腦 initial-only hijacking)
        val deKeys = layout.encodeZhuyin("ㄉㄜ").map { InputToken.Digit(it) }
        val deRes = engine.query(tokens = deKeys, useFullKeyboard = false)
        val deWords = deRes.candidates.map { it.entry.word }
        assertEquals("的", deWords.first())
        assertTrue(deWords.containsAll(listOf("的", "得", "地")))
        assertFalse("9-grid ㄉㄜ must not include 電腦", deWords.contains("電腦"))

        // 9-grid ㄊㄚ -> 他/她/它 (no 台北 initial-only hijacking)
        val taKeys = layout.encodeZhuyin("ㄊㄚ").map { InputToken.Digit(it) }
        val taRes = engine.query(tokens = taKeys, useFullKeyboard = false)
        val taWords = taRes.candidates.map { it.entry.word }
        assertEquals("他", taWords.first())
        assertTrue(taWords.containsAll(listOf("他", "她", "它")))
        assertFalse("9-grid ㄊㄚ must not include 台北", taWords.contains("台北"))
    }

    @Test
    fun dagNodeOverrideUpdatesPositionInPlaceAndPreservesSurroundingSegments() {
        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val dict = TestDictLookup(
            rows = listOf(
                DictHit("今天", "ㄐㄧㄣㄊㄧㄢ", 95_000),
                DictHit("天氣", "ㄊㄧㄢㄑㄧˋ", 88_000),
                DictHit("添", "ㄊㄧㄢ", 4_000),
                DictHit("田", "ㄊㄧㄢˊ", 8_000),
                DictHit("天", "ㄊㄧㄢ", 15_000),
                DictHit("氣", "ㄑㄧˋ", 8_000),
                DictHit("很好", "ㄏㄣˇㄏㄠˇ", 75_000),
                DictHit("很", "ㄏㄣˇ", 40_000),
                DictHit("好", "ㄏㄠˇ", 60_000)
            ),
            layout = layout,
            bigrams = mapOf(
                ("今天" to "天氣") to 3.5,
                ("天氣" to "很好") to 3.2
            )
        )
        val engine = ZhuyinEngine(InMemoryUserFrequencyStore(), layout, dict)
        val tokens = listOf(
            InputToken.ExactSymbol('ㄐ'), InputToken.ExactSymbol('ㄧ'), InputToken.ExactSymbol('ㄣ'),
            InputToken.ExactSymbol('ㄊ'), InputToken.ExactSymbol('ㄧ'), InputToken.ExactSymbol('ㄢ'),
            InputToken.ExactSymbol('ㄊ'), InputToken.ExactSymbol('ㄧ'), InputToken.ExactSymbol('ㄢ'),
            InputToken.ExactSymbol('ㄑ'), InputToken.ExactSymbol('ㄧ'), InputToken.ToneAnchor(ZhuyinTone.FOURTH),
            InputToken.ExactSymbol('ㄏ'), InputToken.ExactSymbol('ㄣ'), InputToken.ToneAnchor(ZhuyinTone.THIRD),
            InputToken.ExactSymbol('ㄏ'), InputToken.ExactSymbol('ㄠ'), InputToken.ToneAnchor(ZhuyinTone.THIRD)
        )

        val initial = engine.query(tokens = tokens, useFullKeyboard = true)
        val initialTop = initial.candidates.first()
        assertEquals("今天天氣很好", initialTop.entry.word)

        // Query candidates at charIndex = 2 ('天' in 今天天氣很好): multi-char 天氣 first, then single chars
        val posOptions = engine.queryCandidatesAtPosition(tokens, charIndex = 2, activeSentence = initialTop, useFullKeyboard = true)
        assertTrue("Should include 天氣 and 添", posOptions.any { it.entry.word == "天氣" } && posOptions.any { it.entry.word == "添" })
        assertEquals("Multi-char option should appear first", "天氣", posOptions.first().entry.word)

        // Override charIndex = 2 (span 1) with "添" -> must become "今天添氣很好" without losing trailing "氣很好"
        val ok = engine.overrideNode(
            charIndex = 2,
            spanChars = 1,
            word = "添",
            tokens = tokens,
            useFullKeyboard = true,
            activeSentence = initialTop
        )
        assertTrue("overrideNode should succeed", ok)

        val afterOverride = engine.query(tokens = tokens, useFullKeyboard = true)
        assertEquals("今天添氣很好", afterOverride.candidates.first().entry.word)

        // Clearing overrides restores original best sentence
        engine.clearNodeOverrides()
        val restored = engine.query(tokens = tokens, useFullKeyboard = true)
        assertEquals("今天天氣很好", restored.candidates.first().entry.word)
    }

    @Test
    fun longPressDemotionPersistsInJsonDropsRankAndRecoversOnExplicitSelection() {
        val tmpFile = File.createTempFile("user_lexicon_demote_test_", ".json")
        try {
            val store = UserDictionaryStore(storageFile = tmpFile, loadSynchronously = true)
            val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
            val dict = TestDictLookup(
                rows = listOf(
                    DictHit("這樣", "ㄓㄜˋㄧㄤˋ", 82_000),
                    DictHit("遮陽", "ㄓㄜㄧㄤˊ", 5_000),
                    DictHit("這", "ㄓㄜˋ", 40_000),
                    DictHit("樣", "ㄧㄤˋ", 20_000)
                ),
                layout = layout
            )
            val engine = ZhuyinEngine(store, layout, dict)
            val tokens = listOf('ㄓ', 'ㄜ', 'ㄧ', 'ㄤ').map { InputToken.ExactSymbol(it) }

            assertEquals("這樣", engine.query(tokens = tokens, useFullKeyboard = true).candidates.first().entry.word)

            // Long-press demote "這樣" -> persists & immediately drops below "遮陽"
            store.demoteWord("這樣")
            store.flushPendingSave()
            engine.invalidateCache()

            val afterDemote = engine.query(tokens = tokens, useFullKeyboard = true)
            assertEquals("遮陽", afterDemote.candidates.first().entry.word)

            // Reload from disk -> demotion persists across restarts
            val reloaded = UserDictionaryStore(storageFile = tmpFile, loadSynchronously = true)
            assertTrue("Demotion must persist in user_lexicon.json", reloaded.isWordDemoted("這樣"))
            assertEquals(UnifiedLogProb.DEMOTION_PENALTY, reloaded.demotionPenalty("這樣"), 0.001)

            // JSON export/import round-trip preserves demotedWords
            val exported = reloaded.exportToJson()
            assertTrue("Exported JSON should contain demotedWords", exported.contains("\"demotedWords\""))
            val importedFile = File.createTempFile("user_lexicon_import_test_", ".json")
            try {
                val importedStore = UserDictionaryStore(storageFile = importedFile, loadSynchronously = true)
                importedStore.importFromJson(exported)
                assertTrue(importedStore.isWordDemoted("這樣"))
            } finally {
                importedFile.delete()
            }

            // Explicitly selecting "這樣" again clears its demotion cleanly
            store.incrementUnigramCount("這樣", "ㄓㄜˋㄧㄤˋ")
            assertFalse("Explicit selection must clear demotion", store.isWordDemoted("這樣"))
            engine.invalidateCache()
            assertEquals("這樣", engine.query(tokens = tokens, useFullKeyboard = true).candidates.first().entry.word)

            // deleteUserWord removes both learned unigrams and custom phrases
            store.addCustomPhrase("ㄋㄧˇㄏㄠˇ", "自訂測試詞")
            assertTrue(store.hasUserWord("自訂測試詞"))
            assertTrue(store.deleteUserWord("自訂測試詞"))
            assertFalse(store.hasUserWord("自訂測試詞"))
        } finally {
            tmpFile.delete()
        }
    }

    @Test
    fun legacyUserLexiconJsonWithoutDemotedWordsLoadsCleanly() {
        val tmpFile = File.createTempFile("user_lexicon_legacy_", ".json")
        try {
            tmpFile.writeText(
                """
                {
                  "version": 2,
                  "unigrams": [
                    {"word": "你好", "zhuyin": "ㄋㄧˇㄏㄠˇ", "count": 5, "ts": 0}
                  ],
                  "bigrams": [],
                  "trigrams": [],
                  "customPhrases": [
                    {"code": "ㄋㄧˇㄏㄠˇ", "phrase": "哈囉"}
                  ]
                }
                """.trimIndent()
            )
            val store = UserDictionaryStore(storageFile = tmpFile, loadSynchronously = true)
            assertEquals(5, store.getUnigramCount("你好", "ㄋㄧˇㄏㄠˇ"))
            assertTrue(store.hasUserWord("哈囉"))
            assertFalse("Legacy JSON without demotedWords must have empty demotions", store.hasDemotions)
            assertEquals(0.0, store.demotionPenalty("你好"), 0.001)
        } finally {
            tmpFile.delete()
        }
    }
}
