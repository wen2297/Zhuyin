package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * End-to-end integration tests for the real-device 41-key abbreviation &
 * ranking bug fixes:
 *  1. Bundled `zhuyin_dict.db` ships with pre-populated `initials_reading`
 *     column and `idx_initials_reading` index (`meta.version = '3'`).
 *  2. Cold-start empty results never poison `ZhuyinEngine.queryCache`.
 *  3. Toggling `enable41KeyAbbreviation` live takes effect immediately while
 *     keeping 9-grid strictly zero-abbreviation.
 *  4. 41-key Step 1 exact-match scoring applies `CorpusTrigramIndex` and
 *     `TaiwanContextScorer` identically to 9-grid / `DagGridDecoder`.
 */
class Live41KeyAbbreviationIntegrationTest {

    private fun locateDbFile(): File {
        val candidates = listOf(
            File("src/main/assets/zhuyin_dict.db"),
            File("app/src/main/assets/zhuyin_dict.db")
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Cannot locate app/src/main/assets/zhuyin_dict.db from ${File(".").absolutePath}")
    }

    private fun toExactTokens(raw: String): List<InputToken> = raw.map { ch ->
        when (ch) {
            'ˊ' -> InputToken.ToneAnchor(ZhuyinTone.SECOND)
            'ˇ' -> InputToken.ToneAnchor(ZhuyinTone.THIRD)
            'ˋ' -> InputToken.ToneAnchor(ZhuyinTone.FOURTH)
            '˙' -> InputToken.ToneAnchor(ZhuyinTone.NEUTRAL)
            'ˉ' -> InputToken.ToneAnchor(ZhuyinTone.FIRST)
            else -> InputToken.ExactSymbol(ch)
        }
    }

    private fun toGridTokens(
        raw: String,
        layout: ZhuyinLayoutPreset = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
    ): List<InputToken> {
        val out = ArrayList<InputToken>(raw.length)
        for (ch in raw) {
            when (ch) {
                'ˊ' -> out.add(InputToken.ToneAnchor(ZhuyinTone.SECOND))
                'ˇ' -> out.add(InputToken.ToneAnchor(ZhuyinTone.THIRD))
                'ˋ' -> out.add(InputToken.ToneAnchor(ZhuyinTone.FOURTH))
                '˙' -> out.add(InputToken.ToneAnchor(ZhuyinTone.NEUTRAL))
                'ˉ' -> out.add(InputToken.ToneAnchor(ZhuyinTone.FIRST))
                else -> {
                    val key = layout.symbolToKey[ch]
                        ?: error("Symbol $ch missing in layout $layout")
                    out.add(InputToken.Digit(key))
                }
            }
        }
        return out
    }

    private class WarmupSimDictLookup(
        private val byBase: Map<String, List<DictHit>>,
        private val byGrid: Map<String, List<DictHit>>,
        private val byInitials: Map<String, List<DictHit>>
    ) : DictLookup {
        @Volatile
        var initialsIndexReady: Boolean = false

        override fun queryByGridCode(code: String, limit: Int): List<DictHit> =
            byGrid[code]?.take(limit) ?: emptyList()

        override fun queryByBaseReading(baseReading: String, limit: Int): List<DictHit> =
            byBase[baseReading]?.take(limit) ?: emptyList()

        override fun queryByInitialsReading(initials: String, limit: Int): List<DictHit> {
            if (!initialsIndexReady) return emptyList()
            return byInitials[initials]?.take(limit) ?: emptyList()
        }

        override fun queryAssociations(firstChar: String, limit: Int): List<String> = emptyList()
        override fun queryWordFreq(word: String): Int = 0
        override fun totalCount(): Int = byBase.values.sumOf { it.size }
        override fun currentMetaLayout(): String = "HTC_11"
    }

    @Test
    fun bundledSqliteDbShipsWithPrebuiltInitialsReadingIndex() {
        val dbFile = locateDbFile()
        val pyScript = """
import sqlite3, sys
con = sqlite3.connect(sys.argv[1])
meta = dict(con.execute("SELECT key, value FROM meta").fetchall())
cols = {r[1] for r in con.execute("PRAGMA table_info(entries)").fetchall()}
idxs = {r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type='index'").fetchall()}
assert meta.get("version") == "3", f"Expected meta.version=3, got {meta}"
assert "initials_reading" in cols, f"Missing initials_reading column: {cols}"
assert "idx_initials_reading" in idxs, f"Missing idx_initials_reading index: {idxs}"
expected = {
    "ㄋㄏ": "你好",
    "ㄆㄧ": "朋友",
    "ㄅㄓㄉ": "不知道",
    "ㄇㄍㄒ": "沒關係",
    "ㄅㄏㄧㄙ": "不好意思",
}
for code, want in expected.items():
    row = con.execute(
        "SELECT word FROM entries WHERE initials_reading = ? ORDER BY freq DESC LIMIT 1",
        (code,)
    ).fetchone()
    assert row is not None and row[0] == want, f"{code}: expected {want}, got {row}"
print("OK")
""".trimIndent()
        val proc = ProcessBuilder("python3", "-c", pyScript, dbFile.absolutePath)
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
        val exitCode = proc.waitFor()
        assertEquals("Bundled zhuyin_dict.db check failed: $output", 0, exitCode)
        assertEquals("OK", output)
    }

    @Test
    fun coldStartEmptyInitialsQueryDoesNotPoisonQueryCache() {
        val layout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        val lookup = WarmupSimDictLookup(
            byBase = mapOf(
                "ㄋㄧㄏㄠ" to listOf(DictHit("你好", "ㄋㄧˇㄏㄠˇ", 350_000)),
                "ㄆㄥㄧㄡ" to listOf(DictHit("朋友", "ㄆㄥˊㄧㄡˇ", 53_774)),
                "ㄅㄨㄓㄉㄠ" to listOf(DictHit("不知道", "ㄅㄨˋㄓㄉㄠˋ", 310_000)),
                "ㄇㄟㄍㄨㄢㄒㄧ" to listOf(DictHit("沒關係", "ㄇㄟˊㄍㄨㄢㄒㄧ", 300_000)),
                "ㄅㄨㄏㄠㄧㄙ" to listOf(DictHit("不好意思", "ㄅㄨˋㄏㄠˇㄧˋㄙ˙", 320_000)),
                "ㄉㄜ" to listOf(DictHit("的", "ㄉㄜ˙", 700_000)),
                "ㄊㄚ" to listOf(DictHit("他", "ㄊㄚ", 400_000))
            ),
            byGrid = mapOf(
                layout.encodeZhuyin("ㄉㄜ") to listOf(DictHit("的", "ㄉㄜ˙", 700_000)),
                layout.encodeZhuyin("ㄊㄚ") to listOf(DictHit("他", "ㄊㄚ", 400_000))
            ),
            byInitials = mapOf(
                "ㄋㄏ" to listOf(DictHit("你好", "ㄋㄧˇㄏㄠˇ", 350_000)),
                "ㄆㄧ" to listOf(DictHit("朋友", "ㄆㄥˊㄧㄡˇ", 53_774)),
                "ㄅㄓㄉ" to listOf(DictHit("不知道", "ㄅㄨˋㄓㄉㄠˋ", 310_000)),
                "ㄇㄍㄒ" to listOf(DictHit("沒關係", "ㄇㄟˊㄍㄨㄢㄒㄧ", 300_000)),
                "ㄅㄏㄧㄙ" to listOf(DictHit("不好意思", "ㄅㄨˋㄏㄠˇㄧˋㄙ˙", 320_000))
            )
        )
        val engine = ZhuyinEngine(
            dictLookup = lookup,
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = layout
        )

        // Step 1: Index not ready yet -> returns empty candidates (must NOT be cached!)
        lookup.initialsIndexReady = false
        val cold = engine.query(
            tokens = toExactTokens("ㄋㄏ"),
            useFullKeyboard = true,
            enable41KeyAbbreviation = true,
            enableFuzzyCorrection = false
        )
        assertTrue("Expected empty candidates while index warming up", cold.candidates.isEmpty())

        // Step 2: Index flips ready WITHOUT even calling invalidateCache() -> immediately hits!
        lookup.initialsIndexReady = true
        val warm = engine.query(
            tokens = toExactTokens("ㄋㄏ"),
            useFullKeyboard = true,
            enable41KeyAbbreviation = true,
            enableFuzzyCorrection = false
        )
        assertEquals("你好", warm.candidates.firstOrNull()?.entry?.word)

        // Step 3: Live preference toggle OFF -> ON -> OFF on the same engine instance
        val disabled = engine.query(
            tokens = toExactTokens("ㄋㄏ"),
            useFullKeyboard = true,
            enable41KeyAbbreviation = false,
            enableFuzzyCorrection = false
        )
        assertFalse(
            "Abbreviation must stay OFF when toggle is disabled",
            disabled.candidates.any { it.entry.word == "你好" }
        )

        engine.invalidateCache()
        val cases = listOf(
            "ㄋㄏ" to "你好",
            "ㄆˊㄧ" to "朋友",
            "ㄅㄓㄉ" to "不知道",
            "ㄇㄍㄒ" to "沒關係",
            "ㄅㄏㄧㄙ" to "不好意思"
        )
        for ((input, expected) in cases) {
            val res = engine.query(
                tokens = toExactTokens(input),
                useFullKeyboard = true,
                enable41KeyAbbreviation = true,
                enableFuzzyCorrection = true
            )
            assertEquals("41-key abbr '$input'", expected, res.candidates.firstOrNull()?.entry?.word)
        }

        // Step 4: 9-grid strictly zero-abbreviation even when enable41KeyAbbreviation = true
        val gridDe = engine.query(
            tokens = toGridTokens("ㄉㄜ", layout),
            useFullKeyboard = false,
            enable41KeyAbbreviation = true
        )
        assertEquals("的", gridDe.candidates.firstOrNull()?.entry?.word)

        val gridTa = engine.query(
            tokens = toGridTokens("ㄊㄚ", layout),
            useFullKeyboard = false,
            enable41KeyAbbreviation = true
        )
        assertEquals("他", gridTa.candidates.firstOrNull()?.entry?.word)
    }

    @Test
    fun exact41KeySingleWordUsesTrigramAndTaiwanContextScoring() {
        // Give competing homophones EQUAL base frequency so only contextual
        // scoring (CorpusTrigramIndex + TaiwanContextScorer) decides rank #1.
        val equalFreq = 10_000
        val lookup = WarmupSimDictLookup(
            byBase = mapOf(
                "ㄍㄨㄥㄩㄢ" to listOf(
                    DictHit("公元", "ㄍㄨㄥㄩㄢˊ", equalFreq),
                    DictHit("公園", "ㄍㄨㄥㄩㄢˊ", equalFreq)
                ),
                "ㄗㄞㄐㄧㄢ" to listOf(
                    DictHit("在建", "ㄗㄞˋㄐㄧㄢˋ", equalFreq),
                    DictHit("再見", "ㄗㄞˋㄐㄧㄢˋ", equalFreq)
                ),
                "ㄗㄞㄐㄧㄚ" to listOf(
                    DictHit("再加", "ㄗㄞˋㄐㄧㄚ", equalFreq),
                    DictHit("在家", "ㄗㄞˋㄐㄧㄚ", equalFreq)
                )
            ),
            byGrid = emptyMap(),
            byInitials = emptyMap()
        )
        val engine = ZhuyinEngine(
            dictLookup = lookup,
            userFreqStore = InMemoryUserFrequencyStore(),
            initialLayout = ZhuyinLayoutPreset.HTC_TOUCHPAL_11
        )

        // CorpusTrigramIndex: "我明天想去" -> "公園" beats equal-freq "公元"
        val park = engine.query(
            tokens = toExactTokens("ㄍㄨㄥㄩㄢ"),
            previousCommittedWord = "想去",
            previousPreviousCommittedWord = "明天",
            prevContext = "我明天想去",
            useFullKeyboard = true,
            enable41KeyAbbreviation = true
        )
        assertEquals("公園", park.candidates.firstOrNull()?.entry?.word)

        // TaiwanContextScorer: "明天" + "ㄗㄞˋㄐㄧㄢˋ" -> "再見" beats equal-freq "在建"
        val bye = engine.query(
            tokens = toExactTokens("ㄗㄞˋㄐㄧㄢˋ"),
            previousCommittedWord = "明天",
            prevContext = "明天",
            useFullKeyboard = true,
            enable41KeyAbbreviation = true
        )
        assertEquals("再見", bye.candidates.firstOrNull()?.entry?.word)

        // TaiwanContextScorer: "我" + "ㄗㄞˋㄐㄧㄚ" -> "在家" beats equal-freq "再加"
        val home = engine.query(
            tokens = toExactTokens("ㄗㄞˋㄐㄧㄚ"),
            previousCommittedWord = "我",
            prevContext = "我",
            useFullKeyboard = true,
            enable41KeyAbbreviation = true
        )
        assertEquals("在家", home.candidates.firstOrNull()?.entry?.word)
    }
}
