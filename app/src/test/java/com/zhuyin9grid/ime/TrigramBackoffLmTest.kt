package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Unit tests for the Stupid-Backoff Trigram Language Model + Personal Trigram Learning:
 * 1. Curated Taiwan Mandarin 3-gram coverage & Stupid-Backoff ranking beating bigram-only ties
 *    (我明天想去 + ㄍㄨㄥㄩㄢ -> 公園, 今天外面 + ㄊㄧㄢㄑㄧ -> 天氣,
 *    怎麼會 + ㄓㄜㄧㄤ -> 這樣, 跑得 + ㄏㄣㄎㄨㄞ -> 很快).
 * 2. Personal trigram learning round-trip (去 -> 溫室 -> 看 twice boosts 看 specifically
 *    after 去溫室; demoteWord revokes it; legacy JSON without "trigrams" loads cleanly).
 * 3. Latency sanity check on a 10-syllable sentence with 2-word DP state (< 15ms on JVM).
 */
class TrigramBackoffLmTest {

    private class FakeLookup(
        rows: List<DictHit>,
        private val layout: ZhuyinLayoutPreset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11,
        private val bigrams: Map<Pair<String, String>, Double> = emptyMap()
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

        override fun bigramScore(prevWord: String, nextWord: String): Double =
            bigrams[prevWord to nextWord] ?: 0.0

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
    fun corpusTrigramIndexHasBroadTaiwanCoverage() {
        assertTrue(
            "Expected >= 350 curated Taiwan Mandarin 3-grams, got ${CorpusTrigramIndex.size}",
            CorpusTrigramIndex.size >= 350
        )
        assertTrue(CorpusTrigramIndex.score("明天", "想去", "公園") > 0.0)
        assertTrue(CorpusTrigramIndex.score("今天", "外面", "天氣") > 0.0)
        assertTrue(CorpusTrigramIndex.score("怎麼", "會", "這樣") > 0.0)
        assertTrue(CorpusTrigramIndex.score("跑", "得", "很快") > 0.0)
    }

    @Test
    fun stupidBackoffTrigramResolvesLeftContextAndInSentenceTies() {
        val dict = FakeLookup(
            rows = listOf(
                // Intentional equal frequencies to verify trigram context breaks ties cleanly
                DictHit("公元", "ㄍㄨㄥㄩㄢˊ", 50_000),
                DictHit("公園", "ㄍㄨㄥㄩㄢˊ", 50_000),
                DictHit("天啟", "ㄊㄧㄢㄑㄧˇ", 50_000),
                DictHit("天氣", "ㄊㄧㄢㄑㄧˋ", 50_000),
                DictHit("這養", "ㄓㄜˋㄧㄤˇ", 50_000),
                DictHit("這樣", "ㄓㄜˋㄧㄤˋ", 50_000),
                DictHit("很塊", "ㄏㄣˇㄎㄨㄞˋ", 50_000),
                DictHit("很快", "ㄏㄣˇㄎㄨㄞˋ", 50_000),
                DictHit("跑", "ㄆㄠˇ", 40_000),
                DictHit("得", "ㄉㄜˊ", 40_000),
                DictHit("的", "ㄉㄜ˙", 120_000),
                DictHit("怎麼", "ㄗㄣˇㄇㄜ˙", 90_000),
                DictHit("會", "ㄏㄨㄟˋ", 90_000),
                DictHit("明天", "ㄇㄧㄥˊㄊㄧㄢ", 85_000),
                DictHit("想去", "ㄒㄧㄤˇㄑㄩˋ", 80_000),
                DictHit("今天", "ㄐㄧㄣㄊㄧㄢ", 90_000),
                DictHit("外面", "ㄨㄞˋㄇㄧㄢˋ", 80_000)
            )
        )
        val engine = ZhuyinEngine(dictLookup = dict, userFreqStore = InMemoryUserFrequencyStore())

        // 1. In-sentence 3-gram: 明天想去 + ㄍㄨㄥㄩㄢ -> 明天想去公園 beats 公元
        val parkRes = engine.query(
            exactTokens("ㄇㄧㄥㄊㄧㄢㄒㄧㄤㄑㄩㄍㄨㄥㄩㄢ"),
            useFullKeyboard = true
        ).candidates
        assertEquals("明天想去公園", parkRes.first().entry.word)

        // 2. In-sentence 3-gram: 今天外面 + ㄊㄧㄢㄑㄧ -> 今天外面天氣 beats 天啟
        val weatherRes = engine.query(
            exactTokens("ㄐㄧㄣㄊㄧㄢㄨㄞㄇㄧㄢㄊㄧㄢㄑㄧ"),
            useFullKeyboard = true
        ).candidates
        assertEquals("今天外面天氣", weatherRes.first().entry.word)

        // 3. In-sentence 3-gram: 怎麼會 + ㄓㄜㄧㄤ -> 怎麼會這樣
        val howRes = engine.query(
            exactTokens("ㄗㄣㄇㄜㄏㄨㄟㄓㄜㄧㄤ"),
            useFullKeyboard = true
        ).candidates
        assertEquals("怎麼會這樣", howRes.first().entry.word)

        // 4. In-sentence 3-gram: 跑得很快
        val runRes = engine.query(
            exactTokens("ㄆㄠㄉㄜㄏㄣㄎㄨㄞ"),
            useFullKeyboard = true
        ).candidates
        assertEquals("跑得很快", runRes.first().entry.word)
    }

    @Test
    fun personalTrigramRoundTripDemotionAndLegacyJsonCompatibility() {
        val dir = Files.createTempDirectory("trigram_test_").toFile()
        try {
            val legacyFile = File(dir, "legacy_lexicon.json")
            // Legacy JSON without "trigrams" field must load cleanly
            legacyFile.writeText(
                """
                {
                  "version": 1,
                  "unigrams": [{"word": "溫室", "zhuyin": "ㄨㄣㄕˋ", "count": 3, "ts": 1700000000000}],
                  "bigrams": [],
                  "customPhrases": []
                }
                """.trimIndent()
            )
            val store = UserDictionaryStore(legacyFile)
            assertEquals(0, store.totalTrigramCount())

            // Commit 去 -> 溫室 -> 看 twice
            store.recordSelection(
                word = "看",
                reading = "ㄎㄢˋ",
                prevWord = "溫室",
                isExplicitCorrection = true,
                prev2Word = "去"
            )
            store.recordSelection(
                word = "看",
                reading = "ㄎㄢˋ",
                prevWord = "溫室",
                isExplicitCorrection = false,
                prev2Word = "去"
            )
            assertTrue(store.getTrigramCount("去", "溫室", "看") >= 3)

            // Verify JSON export -> import preserves trigrams
            val exported = store.exportToJson()
            val importStore = UserDictionaryStore(File(dir, "imported.json"))
            val summary = importStore.importFromJson(exported)
            assertTrue("Expected trigrams imported, got ${summary.addedOrUpdatedTrigrams}", summary.addedOrUpdatedTrigrams >= 1)
            assertTrue(importStore.getTrigramCount("去", "溫室", "看") >= 3)

            // Verify engine boosts 看 specifically after 去溫室 over higher-freq 勘
            val dict = FakeLookup(
                listOf(
                    DictHit("去", "ㄑㄩˋ", 90_000),
                    DictHit("溫室", "ㄨㄣㄕˋ", 45_000),
                    DictHit("勘", "ㄎㄢˋ", 90_000),
                    DictHit("看", "ㄎㄢˋ", 20_000)
                )
            )
            val engine = ZhuyinEngine(dictLookup = dict, userFreqStore = importStore)
            val boosted = engine.query(
                exactTokens("ㄑㄩˋㄨㄣㄕˋㄎㄢˋ"),
                useFullKeyboard = true
            ).candidates
            assertEquals("去溫室看", boosted.first().entry.word)

            // Demoting 看 cleanly revokes personal trigram boost
            importStore.demoteWord("看")
            engine.invalidateCache()
            assertEquals(0.0, importStore.personalTrigramScore("去", "溫室", "看"), 1e-9)
            val afterDemote = engine.query(
                exactTokens("ㄑㄩˋㄨㄣㄕˋㄎㄢˋ"),
                useFullKeyboard = true
            ).candidates
            assertEquals("去溫室勘", afterDemote.first().entry.word)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun tenSyllableSentenceLatencyWithTrigramDpStaysFast() {
        val dict = FakeLookup(
            listOf(
                DictHit("我", "ㄨㄛˇ", 120_000),
                DictHit("今天", "ㄐㄧㄣㄊㄧㄢ", 95_000),
                DictHit("外面", "ㄨㄞˋㄇㄧㄢˋ", 80_000),
                DictHit("天氣", "ㄊㄧㄢㄑㄧˋ", 85_000),
                DictHit("很好", "ㄏㄣˇㄏㄠˇ", 85_000),
                DictHit("去", "ㄑㄩˋ", 90_000)
            )
        )
        val engine = ZhuyinEngine(dictLookup = dict, userFreqStore = InMemoryUserFrequencyStore())
        val tokens = exactTokens("ㄨㄛㄐㄧㄣㄊㄧㄢㄨㄞㄇㄧㄢㄊㄧㄢㄑㄧㄏㄣㄏㄠㄑㄩ")
        // Warmup
        repeat(10) {
            engine.invalidateCache()
            engine.query(tokens, useFullKeyboard = true)
        }
        val runs = 50
        val startNs = System.nanoTime()
        var topWord = ""
        repeat(runs) {
            engine.invalidateCache()
            topWord = engine.query(tokens, useFullKeyboard = true).candidates.first().entry.word
        }
        val avgMs = (System.nanoTime() - startNs) / 1_000_000.0 / runs
        assertEquals("我今天外面天氣很好去", topWord)
        assertTrue("Expected avg decode < 15ms on JVM, got %.2f ms".format(avgMs), avgMs < 15.0)
    }
}
