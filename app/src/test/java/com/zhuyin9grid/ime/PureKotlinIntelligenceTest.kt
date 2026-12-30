package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-Kotlin intelligence upgrade regression tests (zero ONNX / zero native JNI):
 * - 41-key mixed toneless+toned `"ㄇㄨㄑㄧㄢˊ"` -> `"目前"` #1
 * - 41-key `"ㄩˋㄆㄢˋ"` -> `"預判"` #1
 * - 41-key `"ㄗㄣㄇㄜㄏㄨㄟㄓㄜㄧㄤ"` -> `"怎麼會這樣"` #1 (never `"遮陽"`)
 * - Taiwan homophone context disambiguation (`再見/再說`, `在家/在哪裡`, `得很快`)
 * - 9-grid isolation (`ㄉㄜ` -> `的/得/地`, `ㄊㄚ` -> `他/她/它`, zero abbreviation)
 * - Contextual user bigram learning (`溫室` -> `嘉玉` x2) & demotion clearing
 * - Pure-Kotlin `NeuralModel.scoreContextWindow` recency weighting & coherence.
 */
class PureKotlinIntelligenceTest {

    private class SimpleDictLookup(
        rows: List<DictHit>,
        private val layout: ZhuyinLayoutPreset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11,
        private val bigrams: Map<Pair<String, String>, Double> = emptyMap(),
        private val neuralModel: NeuralModel? = null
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

        override fun queryAssociations(firstChar: String, limit: Int): List<String> = emptyList()

        override fun bigramScore(prevWord: String, nextWord: String): Double =
            bigrams[prevWord to nextWord] ?: 0.0

        override fun queryBigramNext(prevWord: String, limit: Int): List<Pair<String, Double>> =
            bigrams.entries.filter { it.key.first == prevWord }
                .sortedByDescending { it.value }
                .take(limit)
                .map { it.key.second to it.value }

        override fun neuralScore(prevWord: String, nextWord: String): Double =
            neuralModel?.score(prevWord, nextWord) ?: 0.0

        override fun neuralContextWindowScore(
            contextTokens: List<String>,
            candidateTokens: List<String>
        ): Double = neuralModel?.scoreContextWindow(contextTokens, candidateTokens) ?: 0.0

        override fun totalCount(): Int = entries.size
        override fun currentMetaLayout(): String = ZhuyinEngineHolder.layoutMetaId(layout)
    }

    private fun exactTokens(s: String): List<InputToken> = buildList {
        for (ch in s) {
            when (ch) {
                'ˊ' -> add(InputToken.ToneAnchor(ZhuyinTone.SECOND))
                'ˇ' -> add(InputToken.ToneAnchor(ZhuyinTone.THIRD))
                'ˋ' -> add(InputToken.ToneAnchor(ZhuyinTone.FOURTH))
                '˙' -> add(InputToken.ToneAnchor(ZhuyinTone.NEUTRAL))
                'ˉ' -> add(InputToken.ToneAnchor(ZhuyinTone.FIRST))
                else -> add(InputToken.ExactSymbol(ch))
            }
        }
    }

    @Test
    fun modernTaiwanWordsAndPhrasesRankFirst() {
        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val dict = SimpleDictLookup(
            rows = listOf(
                DictHit("目前", "ㄇㄨˋㄑㄧㄢˊ", 20_000), // ModernTaiwanLexicon lifts floor to 92_000
                DictHit("幕前", "ㄇㄨˋㄑㄧㄢˊ", 300),
                DictHit("木", "ㄇㄨˋ", 17_155),
                DictHit("預判", "ㄩˋㄆㄢˋ", 500), // ModernTaiwanLexicon lifts floor to 42_000
                DictHit("欲判", "ㄩˋㄆㄢˋ", 600),
                DictHit("怎麼會這樣", "ㄗㄣˇㄇㄜ˙ㄏㄨㄟˋㄓㄜˋㄧㄤˋ", 2_000),
                DictHit("怎麼會", "ㄗㄣˇㄇㄜ˙ㄏㄨㄟˋ", 35_000),
                DictHit("這樣", "ㄓㄜˋㄧㄤˋ", 82_000),
                DictHit("遮陽", "ㄓㄜㄧㄤˊ", 1_200),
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
        val engine = ZhuyinEngine(initialLayout = layout, dictLookup = dict)

        // 1. Mixed toneless + toned 41-key: ㄇㄨㄑㄧㄢˊ -> 目前 #1
        assertEquals(
            "目前",
            engine.query(exactTokens("ㄇㄨㄑㄧㄢˊ"), useFullKeyboard = true).candidates.firstOrNull()?.entry?.word
        )

        // 2. 41-key: ㄩˋㄆㄢˋ -> 預判 #1 (not 欲判)
        assertEquals(
            "預判",
            engine.query(exactTokens("ㄩˋㄆㄢˋ"), useFullKeyboard = true).candidates.firstOrNull()?.entry?.word
        )

        // 3. 41-key: ㄗㄣㄇㄜㄏㄨㄟㄓㄜㄧㄤ -> 怎麼會這樣 #1 (never beats 怎麼會這樣 with 遮陽)
        val resLong = engine.query(exactTokens("ㄗㄣㄇㄜㄏㄨㄟㄓㄜㄧㄤ"), useFullKeyboard = true)
        assertEquals("怎麼會這樣", resLong.candidates.firstOrNull()?.entry?.word)
        assertFalse(resLong.candidates.first().entry.word.contains("遮陽"))

        // 4. 9-grid isolation: ㄉㄜ -> 的/得/地 (no 電腦), ㄊㄚ -> 他/她/它 (no 台北)
        val de9 = engine.query(layout.encodeZhuyin("ㄉㄜ").map { InputToken.Digit(it) }, useFullKeyboard = false)
        assertTrue(de9.candidates.take(3).any { it.entry.word == "的" })
        assertFalse(de9.candidates.take(5).any { it.entry.word == "電腦" })

        val ta9 = engine.query(layout.encodeZhuyin("ㄊㄚ").map { InputToken.Digit(it) }, useFullKeyboard = false)
        assertTrue(ta9.candidates.take(3).any { it.entry.word == "他" })
        assertFalse(ta9.candidates.take(5).any { it.entry.word == "台北" })
    }

    @Test
    fun taiwanHomophoneContextDisambiguationWorksForZaiAndDe() {
        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val dict = SimpleDictLookup(
            rows = listOf(
                // 再見 vs 在見 (deliberately inverted raw freq to prove context scorer wins)
                DictHit("在見", "ㄗㄞˋㄐㄧㄢˋ", 50_000),
                DictHit("再見", "ㄗㄞˋㄐㄧㄢˋ", 48_000),
                DictHit("在", "ㄗㄞˋ", 110_000),
                DictHit("再", "ㄗㄞˋ", 105_000),
                DictHit("見", "ㄐㄧㄢˋ", 40_000),
                // 再說 vs 在說
                DictHit("在說", "ㄗㄞˋㄕㄨㄛ", 48_000),
                DictHit("再說", "ㄗㄞˋㄕㄨㄛ", 46_000),
                DictHit("說", "ㄕㄨㄛ", 90_000),
                // 在家 vs 再家
                DictHit("再家", "ㄗㄞˋㄐㄧㄚ", 40_000),
                DictHit("在家", "ㄗㄞˋㄐㄧㄚ", 38_000),
                DictHit("家", "ㄐㄧㄚ", 85_000),
                // 在哪裡 vs 再哪裡
                DictHit("再哪裡", "ㄗㄞˋㄋㄚˇㄌㄧˇ", 35_000),
                DictHit("在哪裡", "ㄗㄞˋㄋㄚˇㄌㄧˇ", 33_000),
                // 得很快 vs 的很快
                DictHit("的", "ㄉㄜ˙", 120_000),
                DictHit("得", "ㄉㄜˊ", 60_000),
                DictHit("很快", "ㄏㄣˇㄎㄨㄞˋ", 70_000)
            ),
            layout = layout
        )
        val engine = ZhuyinEngine(initialLayout = layout, dictLookup = dict)

        assertEquals(
            "再見",
            engine.query(exactTokens("ㄗㄞㄐㄧㄢ"), previousCommittedWord = "明天", useFullKeyboard = true)
                .candidates.firstOrNull()?.entry?.word
        )
        assertEquals(
            "再說",
            engine.query(exactTokens("ㄗㄞㄕㄨㄛ"), previousCommittedWord = "晚點", useFullKeyboard = true)
                .candidates.firstOrNull()?.entry?.word
        )
        assertEquals(
            "在家",
            engine.query(exactTokens("ㄗㄞㄐㄧㄚ"), previousCommittedWord = "我", useFullKeyboard = true)
                .candidates.firstOrNull()?.entry?.word
        )
        assertEquals(
            "在哪裡",
            engine.query(exactTokens("ㄗㄞㄋㄚㄌㄧ"), previousCommittedWord = "你", useFullKeyboard = true)
                .candidates.firstOrNull()?.entry?.word
        )
        assertEquals(
            "得很快",
            engine.query(exactTokens("ㄉㄜㄏㄣㄎㄨㄞ"), previousCommittedWord = "跑", useFullKeyboard = true)
                .candidates.firstOrNull()?.entry?.word
        )
    }

    @Test
    fun contextualUserBigramLearningBoostsAndDemoteClears() {
        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val dict = SimpleDictLookup(
            rows = listOf(
                DictHit("家喻", "ㄐㄧㄚㄩˋ", 25_000),
                DictHit("嘉玉", "ㄐㄧㄚㄩˋ", 800),
                DictHit("佳玉", "ㄐㄧㄚㄩˋ", 500)
            ),
            layout = layout
        )
        val userStore = InMemoryUserFrequencyStore()
        val engine = ZhuyinEngine(userFreqStore = userStore, initialLayout = layout, dictLookup = dict)

        // Before learning, higher-freq 家喻 leads
        assertEquals("家喻", engine.query(exactTokens("ㄐㄧㄚㄩˋ"), previousCommittedWord = "溫室", useFullKeyboard = true).candidates.firstOrNull()?.entry?.word)

        // Commit 溫室 -> 嘉玉 twice
        userStore.incrementUnigramCount("嘉玉", "ㄐㄧㄚㄩˋ", weight = 1)
        userStore.incrementBigramCount("溫室", "嘉玉", weight = 1)
        userStore.incrementUnigramCount("嘉玉", "ㄐㄧㄚㄩˋ", weight = 1)
        userStore.incrementBigramCount("溫室", "嘉玉", weight = 1)
        engine.invalidateCache()

        assertEquals(
            "嘉玉",
            engine.query(exactTokens("ㄐㄧㄚㄩˋ"), previousCommittedWord = "溫室", useFullKeyboard = true)
                .candidates.firstOrNull()?.entry?.word
        )

        // Demoting 嘉玉 clears both unigram and incoming bigram boost
        userStore.demoteWord("嘉玉")
        engine.invalidateCache()
        assertEquals(
            "家喻",
            engine.query(exactTokens("ㄐㄧㄚㄩˋ"), previousCommittedWord = "溫室", useFullKeyboard = true)
                .candidates.firstOrNull()?.entry?.word
        )
    }

    @Test
    fun neuralModelContextWindowFavorsAlignedContextAndCoherence() {
        val vocab = listOf("今天", "天氣", "公園", "公元")
        val dim = 4
        // Context vector aligned with dim 0 for 天氣 / 公園, orthogonal for 公元
        val ctx = byteArrayOf(
            100, 0, 0, 0,   // 今天
            90, 10, 0, 0,   // 天氣
            80, 0, 10, 0,   // 公園
            0, 0, 0, 100    // 公元
        )
        val cand = byteArrayOf(
            100, 0, 0, 0,   // 今天
            90, 10, 0, 0,   // 天氣
            100, 0, 0, 0,   // 公園
            0, 0, 0, 100    // 公元
        )
        val model = NeuralModel.createForTest(vocab, ctx, cand, dim, scale = 0.01f)
        val good = model.scoreContextWindow(listOf("今天", "天氣"), listOf("公園"))
        val bad = model.scoreContextWindow(listOf("今天", "天氣"), listOf("公元"))
        assertTrue("Expected 公園 ($good) > 公元 ($bad)", good > bad)
    }
}
