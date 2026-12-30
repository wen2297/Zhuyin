package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64

/**
 * End-to-end Taiwan Mandarin Golden Typing Regression Suite.
 *
 * Loads the REAL production `app/src/main/assets/zhuyin_dict.db`, `bigrams.tsv`,
 * and int8 `NeuralModel` embeddings on JVM and runs them through the REAL
 * `ZhuyinEngine` + `DagGridDecoder` + `CorpusTrigramIndex` + `TaiwanContextScorer`
 * + `ValidSyllables` pipeline (zero mocks, zero runtime APK footprint).
 */
class GoldenTypingRegressionTest {

    data class GoldenCase(
        val id: String,
        val category: String,
        val rawZhuyin: String,
        val expectedWord: String,
        val maxRank: Int = 1,
        val forbiddenTopWord: String? = null,
        val prevContext: String = "",
        val previousCommittedWord: String? = null,
        val enable41KeyAbbreviation: Boolean = true,
        val verifyZeroAutoTones: Boolean = false
    )

    companion object {
        private val TONE_MARKS = setOf('ˊ', 'ˇ', 'ˋ', '˙', 'ˉ')

        private fun locateAssetsDir(): File {
            val candidates = listOf(
                File("src/main/assets"),
                File("app/src/main/assets")
            )
            return candidates.firstOrNull { File(it, "zhuyin_dict.db").exists() }
                ?: error("Cannot locate app/src/main/assets/zhuyin_dict.db from ${File(".").absolutePath}")
        }

        private class RealAssetDictLookup(
            private val byBase: Map<String, List<DictHit>>,
            private val byGrid: Map<String, List<DictHit>>,
            private val byInitials: Map<String, List<DictHit>>,
            private val wordFreq: Map<String, Int>,
            private val bigramIndex: CorpusBigramIndex,
            private val neuralModel: NeuralModel?,
            private val count: Int
        ) : DictLookup {
            override fun queryByGridCode(code: String, limit: Int): List<DictHit> =
                byGrid[code]?.take(limit) ?: emptyList()

            override fun queryByBaseReading(baseReading: String, limit: Int): List<DictHit> =
                byBase[baseReading]?.take(limit) ?: emptyList()

            override fun queryByInitialsReading(initials: String, limit: Int): List<DictHit> =
                byInitials[initials]?.take(limit) ?: emptyList()

            override fun queryAssociations(firstChar: String, limit: Int): List<String> = emptyList()

            override fun queryWordFreq(word: String): Int = wordFreq[word] ?: 0

            override fun bigramScore(prevWord: String, nextWord: String): Double =
                bigramIndex.score(prevWord, nextWord)

            override fun queryBigramNext(prevWord: String, limit: Int): List<Pair<String, Double>> =
                bigramIndex.topNext(prevWord, limit)

            override fun neuralScore(prevWord: String, nextWord: String): Double =
                neuralModel?.score(prevWord, nextWord) ?: 0.0

            override fun neuralContextWindowScore(
                contextTokens: List<String>,
                candidateTokens: List<String>
            ): Double = neuralModel?.scoreContextWindow(contextTokens, candidateTokens) ?: 0.0

            override fun totalCount(): Int = count
            override fun currentMetaLayout(): String = "HTC_11"
        }

        private val realEngine: ZhuyinEngine by lazy {
            val assetsDir = locateAssetsDir()
            val dbFile = File(assetsDir, "zhuyin_dict.db")

            val byBase = HashMap<String, MutableList<DictHit>>(120_000)
            val byGrid = HashMap<String, MutableList<DictHit>>(120_000)
            val byInitials = HashMap<String, MutableList<DictHit>>(60_000)
            val wordFreq = HashMap<String, Int>(120_000)
            var totalRows = 0

            val pyScript = """
import sqlite3, sys
con = sqlite3.connect(sys.argv[1])
for w, r, br, gc, f in con.execute(
    "SELECT word, reading, base_reading, grid_code, freq FROM entries ORDER BY freq DESC"
):
    sys.stdout.write(f"{w}\t{r}\t{br}\t{gc}\t{f}\n")
""".trimIndent()
            val proc = ProcessBuilder("python3", "-c", pyScript, dbFile.absolutePath)
                .redirectErrorStream(false)
                .start()
            proc.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    val parts = line.split('\t')
                    if (parts.size < 5) continue
                    val word = parts[0]
                    val reading = parts[1]
                    val base = parts[2]
                    val grid = parts[3]
                    val freq = parts[4].toIntOrNull() ?: continue
                    val hit = DictHit(word, reading, freq)
                    byBase.getOrPut(base) { ArrayList(4) }.add(hit)
                    byGrid.getOrPut(grid) { ArrayList(4) }.add(hit)
                    val prevBest = wordFreq[word]
                    if (prevBest == null || freq > prevBest) wordFreq[word] = freq
                    val charLen = word.codePointCount(0, word.length)
                    if (charLen in 2..6 && freq >= 500) {
                        val syls = ZhuyinEngine.splitSyllables(
                            reading, charLen, ZhuyinLayoutPreset.HTC_TOUCHPAL_11
                        )
                        if (syls != null && syls.size == charLen) {
                            val initKey = buildString(charLen) {
                                for (s in syls) append(s.phonetic[0])
                            }
                            val list = byInitials.getOrPut(initKey) { ArrayList(4) }
                            if (list.size < 40) list.add(hit)
                        }
                    }
                    totalRows++
                }
            }
            val exitCode = proc.waitFor()
            check(exitCode == 0 && totalRows >= 160_000) {
                "Failed to load zhuyin_dict.db via python3 sqlite3 (exit=$exitCode, rows=$totalRows)"
            }

            // Load real 300k corpus bigrams
            val bigramBuilder = CorpusBigramIndex.Builder()
            val bigramsFile = File(assetsDir, "bigrams.tsv")
            if (bigramsFile.exists()) {
                bigramsFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        val t1 = line.indexOf('\t')
                        if (t1 <= 0) continue
                        val t2 = line.indexOf('\t', t1 + 1)
                        if (t2 <= t1 + 1) continue
                        val score = line.substring(t2 + 1).toIntOrNull() ?: continue
                        bigramBuilder.add(line.substring(0, t1), line.substring(t1 + 1, t2), score)
                    }
                }
            }
            val bigramIndex = bigramBuilder.build()

            // Load real int8 NeuralModel embeddings
            val neuralModel: NeuralModel? = run {
                val vocabFile = File(assetsDir, "model_vocab.tsv")
                if (!vocabFile.exists()) return@run null
                val vocab = vocabFile.readLines(Charsets.UTF_8).filter { it.isNotEmpty() }
                val rawOut = ByteArrayOutputStream(vocab.size * 48 * 2)
                val decoder = Base64.getMimeDecoder()
                for (i in 1..5) {
                    val part = File(assetsDir, "model_emb_$i.b64")
                    if (!part.exists()) return@run null
                    rawOut.write(decoder.decode(part.readText(Charsets.UTF_8)))
                }
                val bytes = rawOut.toByteArray()
                val half = vocab.size * 48
                if (bytes.size < half * 2) return@run null
                val ctxEmb = bytes.copyOfRange(0, half)
                val candEmb = bytes.copyOfRange(half, half * 2)
                NeuralModel.createForTest(
                    vocab = vocab,
                    contextEmb = ctxEmb,
                    candidateEmb = candEmb,
                    dim = 48,
                    scale = 0.023972438076349693f * 0.024446365401500792f
                )
            }

            val lookup = RealAssetDictLookup(
                byBase = byBase,
                byGrid = byGrid,
                byInitials = byInitials,
                wordFreq = wordFreq,
                bigramIndex = bigramIndex,
                neuralModel = neuralModel,
                count = totalRows
            )
            ZhuyinEngine(
                dictLookup = lookup,
                userFreqStore = InMemoryUserFrequencyStore(),
                initialLayout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
            )
        }

        private fun exactTokens(rawZhuyin: String): List<InputToken> =
            rawZhuyin.filter { it != ' ' }.map { ch ->
                when (ch) {
                    'ˊ' -> InputToken.ToneAnchor(ZhuyinTone.SECOND)
                    'ˇ' -> InputToken.ToneAnchor(ZhuyinTone.THIRD)
                    'ˋ' -> InputToken.ToneAnchor(ZhuyinTone.FOURTH)
                    '˙' -> InputToken.ToneAnchor(ZhuyinTone.NEUTRAL)
                    'ˉ' -> InputToken.ToneAnchor(ZhuyinTone.FIRST)
                    else -> InputToken.ExactSymbol(ch)
                }
            }

        /** Extensible list of 46 Taiwan Mandarin golden regression cases. */
        val GOLDEN_CASES: List<GoldenCase> = listOf(
            // === 1. 41-key long sentences without false syllable splitting ===
            GoldenCase("long_01", "long_no_split", "ㄉㄢㄕㄨㄣㄔㄤㄉㄨㄋㄜ", "但順暢度呢", maxRank = 1, forbiddenTopWord = "但是問長度呢", verifyZeroAutoTones = true),
            GoldenCase("long_02", "long_no_split", "ㄐㄧㄣㄊㄧㄢㄓㄨㄤㄎㄨㄤ", "今天狀況", maxRank = 1, verifyZeroAutoTones = true),
            GoldenCase("long_03", "long_no_split", "ㄔㄨㄢㄊㄨㄥㄨㄣㄏㄨㄚ", "傳統文化", maxRank = 1, verifyZeroAutoTones = true),
            GoldenCase("long_04", "long_no_split", "ㄕㄨㄤㄈㄤㄉㄡㄎㄜㄧ", "雙方都可以", maxRank = 1, verifyZeroAutoTones = true),
            GoldenCase("long_05", "long_no_split", "ㄓㄨㄢㄧㄝㄉㄜ", "專業的", maxRank = 1, verifyZeroAutoTones = true),
            GoldenCase("long_06", "long_no_split", "ㄉㄚㄧㄥˋ", "答應", maxRank = 1),

            // === 2. McBopomofo-merged modern Taiwan high-frequency words ===
            GoldenCase("tw_01", "modern_tw", "ㄧㄡㄏㄨㄚˋ", "優化", maxRank = 1),
            GoldenCase("tw_02", "modern_tw", "ㄧㄡㄏㄨㄚ", "優化", maxRank = 3, verifyZeroAutoTones = true),
            GoldenCase("tw_03", "modern_tw", "ㄐㄧㄝㄇㄧㄢ", "介面", maxRank = 1, forbiddenTopWord = "界面"),
            GoldenCase("tw_04", "modern_tw", "ㄐㄧㄝˋㄇㄧㄢˋ", "介面", maxRank = 1),
            GoldenCase("tw_05", "modern_tw", "ㄔㄨㄎㄨㄥ", "觸控", maxRank = 1),
            GoldenCase("tw_06", "modern_tw", "ㄩㄣㄉㄨㄢ", "雲端", maxRank = 1),
            GoldenCase("tw_07", "modern_tw", "ㄅㄟㄈㄣ", "備份", maxRank = 1),
            GoldenCase("tw_08", "modern_tw", "ㄗㄞㄐㄩ", "載具", maxRank = 1),
            GoldenCase("tw_09", "modern_tw", "ㄔㄠㄕㄤ", "超商", maxRank = 1),
            GoldenCase("tw_10", "modern_tw", "ㄕㄨㄣㄔㄤ", "順暢", maxRank = 1),
            GoldenCase("tw_11", "modern_tw", "ㄐㄧㄝㄊㄨ", "截圖", maxRank = 1),
            GoldenCase("tw_12", "modern_tw", "ㄕㄨㄚㄐㄧ", "刷機", maxRank = 1),
            GoldenCase("tw_13", "modern_tw", "ㄧㄢㄙㄨㄢㄈㄚ", "演算法", maxRank = 1),
            GoldenCase("tw_14", "modern_tw", "ㄕㄨㄖㄨㄈㄚ", "輸入法", maxRank = 1),
            GoldenCase("tw_15", "modern_tw", "ㄐㄧㄡㄍㄨㄥㄍㄜ", "九宮格", maxRank = 1),

            // === 3. 41-key safe SuperZhuyin initial abbreviations (Tier 4) ===
            GoldenCase("abbr_01", "abbreviation", "ㄋㄏ", "你好", maxRank = 1),
            GoldenCase("abbr_02", "abbreviation", "ㄅㄓㄉ", "不知道", maxRank = 1),
            GoldenCase("abbr_03", "abbreviation", "ㄆˊㄧ", "朋友", maxRank = 2),
            GoldenCase("abbr_04", "abbreviation", "ㄇㄍㄒ", "沒關係", maxRank = 3),
            GoldenCase("abbr_05", "abbreviation", "ㄅㄏㄧㄙ", "不好意思", maxRank = 3),

            // === 4. 41-key out-of-order syllable rescue (Tier 2) ===
            GoldenCase("ooo_01", "out_of_order", "ㄛㄨˇ", "我", maxRank = 1),
            GoldenCase("ooo_02", "out_of_order", "ㄠㄏˇ", "好", maxRank = 25),
            GoldenCase("ooo_03", "out_of_order", "ㄊㄢㄧ", "天", maxRank = 1),
            GoldenCase("ooo_04", "out_of_order", "ㄧㄋˇㄠㄏˇ", "你好", maxRank = 1),
            GoldenCase("ooo_05", "out_of_order", "ㄐㄧㄣㄊㄢㄧㄊㄧㄢㄑㄧˋ", "今天天氣", maxRank = 1),

            // === 5. Taiwan homophone disambiguation (再/在, 得/的/地, 做/作, 已/以) ===
            GoldenCase("ctx_01", "homophone_ctx", "ㄇㄧㄥㄊㄧㄢㄗㄞㄐㄧㄢ", "明天再見", maxRank = 1),
            GoldenCase("ctx_02", "homophone_ctx", "ㄨㄛㄗㄞㄐㄧㄚㄌㄧ", "我在家裡", maxRank = 1),
            GoldenCase("ctx_03", "homophone_ctx", "ㄆㄠㄉㄜㄏㄣㄎㄨㄞ", "跑得很快", maxRank = 1),
            GoldenCase("ctx_04", "homophone_ctx", "ㄨㄛㄉㄜㄕㄡㄐㄧ", "我的手機", maxRank = 1),
            GoldenCase("ctx_05", "homophone_ctx", "ㄇㄢㄇㄢㄉㄧㄗㄡ", "慢慢地走", maxRank = 3),
            GoldenCase("ctx_06", "homophone_ctx", "ㄋㄧㄗㄞㄗㄨㄛㄕㄣㄇㄜ", "你在做什麼", maxRank = 1),
            GoldenCase("ctx_07", "homophone_ctx", "ㄍㄨㄥㄗㄨㄛ", "工作", maxRank = 1),
            GoldenCase("ctx_08", "homophone_ctx", "ㄨㄛㄧㄐㄧㄥㄉㄠㄌㄜ", "我已經到了", maxRank = 1),
            GoldenCase("ctx_09", "homophone_ctx", "ㄨㄛㄧㄨㄟ", "我以為", maxRank = 1),

            // === 6. Everyday Taiwan conversational phrases ===
            GoldenCase("chat_01", "taiwan_chat", "ㄇㄨㄑㄧㄢˊ", "目前", maxRank = 1),
            GoldenCase("chat_02", "taiwan_chat", "ㄩˋㄆㄢˋ", "預判", maxRank = 1),
            GoldenCase("chat_03", "taiwan_chat", "ㄗㄣㄇㄜㄏㄨㄟㄓㄜㄧㄤ", "怎麼會這樣", maxRank = 1),
            GoldenCase("chat_04", "taiwan_chat", "ㄓㄣㄉㄜㄐㄧㄚㄉㄜ", "真的假的", maxRank = 1),
            GoldenCase("chat_05", "taiwan_chat", "ㄨㄛㄐㄩㄝㄉㄜㄎㄜㄧ", "我覺得可以", maxRank = 1),
            GoldenCase("chat_06", "taiwan_chat", "ㄧㄥㄍㄞㄇㄟㄨㄣㄊㄧ", "應該沒問題", maxRank = 1),
            GoldenCase("chat_07", "taiwan_chat", "ㄨㄢㄉㄧㄢㄗㄞㄕㄨㄛ", "晚點再說", maxRank = 1),
            GoldenCase("chat_08", "taiwan_chat", "ㄅㄤㄨㄛㄎㄢㄧㄒㄧㄚ", "幫我看一下", maxRank = 1),
            GoldenCase("chat_09", "taiwan_chat", "ㄉㄥㄧㄒㄧㄚㄗㄞㄕㄨㄛ", "等一下再說", maxRank = 1),
            GoldenCase("chat_10", "taiwan_chat", "ㄅㄨㄏㄠㄧㄙ", "不好意思", maxRank = 1)
        )
    }

    @Test
    fun allGoldenTaiwanTypingCasesPassOnRealMergedDatabase() {
        assertTrue(
            "Golden suite must contain >= 35 cases, got ${GOLDEN_CASES.size}",
            GOLDEN_CASES.size >= 35
        )
        val failures = ArrayList<String>()
        for (tc in GOLDEN_CASES) {
            val tokens = exactTokens(tc.rawZhuyin)
            if (tc.verifyZeroAutoTones) {
                val preview = ZhuyinEngine.formatSafeZhuyinPreview(
                    tokens, ZhuyinLayoutPreset.HTC_TOUCHPAL_11
                )
                if (preview.any { it in TONE_MARKS }) {
                    failures.add("[${tc.id}] auto-tone leaked into raw preview: $preview")
                }
            }
            val result = realEngine.query(
                tokens = tokens,
                previousCommittedWord = tc.previousCommittedWord,
                prevContext = tc.prevContext,
                useFullKeyboard = true,
                enable41KeyAbbreviation = tc.enable41KeyAbbreviation
            )
            val words = result.candidates.map { it.entry.word }
            val rankIndex = words.indexOf(tc.expectedWord)
            if (rankIndex < 0 || rankIndex >= tc.maxRank) {
                failures.add(
                    "[${tc.id}/${tc.category}] input=${tc.rawZhuyin} expected='${tc.expectedWord}' " +
                        "within top-${tc.maxRank}, got top5=${words.take(5)}"
                )
            }
            if (tc.forbiddenTopWord != null && words.firstOrNull() == tc.forbiddenTopWord) {
                failures.add(
                    "[${tc.id}/${tc.category}] input=${tc.rawZhuyin} hit forbidden top word '${tc.forbiddenTopWord}'"
                )
            }
        }
        assertTrue(
            "Golden regression failures (${failures.size}/${GOLDEN_CASES.size}):\n" +
                failures.joinToString("\n"),
            failures.isEmpty()
        )
    }

    @Test
    fun youHuaExactAndTonelessRankingOnRealDatabase() {
        // Explicit toned "ㄧㄡ ㄏㄨㄚˋ" MUST rank "優化" #1
        val toned = realEngine.query(exactTokens("ㄧㄡ ㄏㄨㄚˋ"), useFullKeyboard = true).candidates
        assertTrue("Expected non-empty candidates for ㄧㄡ ㄏㄨㄚˋ", toned.isNotEmpty())
        assertEquals("優化", toned.first().entry.word)

        // Toneless "ㄧㄡㄏㄨㄚ" MUST include "優化" at top of candidate list (and never 有化/又化 #1)
        val toneless = realEngine.query(exactTokens("ㄧㄡㄏㄨㄚ"), useFullKeyboard = true).candidates
        val words = toneless.map { it.entry.word }
        val rank = words.indexOf("優化")
        assertTrue("Expected 優化 in top-3 for toneless ㄧㄡㄏㄨㄚ, got ${words.take(5)}", rank in 0..2)
        assertNotEquals("有化", words.firstOrNull())
        assertNotEquals("又化", words.firstOrNull())
    }

    @Test
    fun nineGridCoreWordsStayIsolatedFromAbbreviation() {
        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val deRes = realEngine.queryKeyCodes(layout.encodeZhuyin("ㄉㄜ")).candidates
        assertTrue(deRes.none { it.tier == MatchTier.INITIALS })
        assertTrue("的" in deRes.take(5).map { it.entry.word })

        val taRes = realEngine.queryKeyCodes(layout.encodeZhuyin("ㄊㄚ")).candidates
        assertTrue(taRes.none { it.tier == MatchTier.INITIALS })
        assertTrue("他" in taRes.take(5).map { it.entry.word })
        assertFalse("台北" in taRes.take(3).map { it.entry.word })
    }
}
