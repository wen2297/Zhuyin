package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UserDictionaryStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun jsonSerializationAndDeserializationRoundTripPreservesAllRecords() {
        val file = File(tempFolder.newFolder("lexicon_rt"), UserDictionaryStore.FILE_NAME)
        val store = UserDictionaryStore(file)

        store.incrementUnigramCount("你好", "ㄋㄧˇㄏㄠˇ")
        store.incrementUnigramCount("你好", "ㄋㄧˇㄏㄠˇ")
        store.incrementUnigramCount("超讚", "ㄔㄠㄗㄢˋ")
        store.incrementBigramCount("你好", "謝謝")
        store.incrementBigramCount("你好", "謝謝")
        store.incrementBigramCount("你好", "謝謝")
        store.addCustomPhrase("ㄋㄧˇㄏㄠˇ", "你好呀\"測試\"")
        store.addCustomPhrase("ㄅㄅ", "掰掰晚安")

        val exportedJson = store.exportToJson()
        assertTrue(exportedJson.contains("\"version\": 2"))
        assertTrue(exportedJson.contains("你好呀\\\"測試\\\""))

        // Reload in a fresh store instance backed by the same file
        store.flushPendingSave()
        val reloaded = UserDictionaryStore(file)
        assertEquals(2, reloaded.getUnigramCount("你好", "ㄋㄧˇㄏㄠˇ"))
        assertEquals(1, reloaded.getUnigramCount("超讚", "ㄔㄠㄗㄢˋ"))
        assertEquals(3, reloaded.getBigramCount("你好", "謝謝"))
        assertEquals(2, reloaded.totalCustomPhraseCount())
        assertTrue(reloaded.getCustomPhrases().any { it.code == "ㄋㄧˇㄏㄠˇ" && it.phrase == "你好呀\"測試\"" })
        assertTrue(reloaded.getCustomPhrases().any { it.code == "ㄅㄅ" && it.phrase == "掰掰晚安" })
    }

    @Test
    fun importMergesAndDeduplicatesWithoutLosingHigherCounts() {
        val dir = tempFolder.newFolder("lexicon_merge")
        val sourceStore = UserDictionaryStore(File(dir, "source.json"))
        sourceStore.incrementUnigramCount("謝謝", "ㄒㄧㄝˋㄒㄧㄝ˙")
        sourceStore.incrementUnigramCount("謝謝", "ㄒㄧㄝˋㄒㄧㄝ˙")
        sourceStore.incrementUnigramCount("謝謝", "ㄒㄧㄝˋㄒㄧㄝ˙")
        sourceStore.incrementUnigramCount("真的假的", "ㄓㄣㄉㄜ˙ㄐㄧㄚˇㄉㄜ˙")
        sourceStore.incrementBigramCount("今天", "超讚")
        sourceStore.addCustomPhrase("ㄇㄨˋ", "沒問題喔")
        sourceStore.addCustomPhrase("ㄅㄅ", "掰掰")
        val backupJson = sourceStore.exportToJson()

        val targetStore = UserDictionaryStore(File(dir, "target.json"))
        // Target already has a higher count for 謝謝 and one overlapping custom phrase
        repeat(5) { targetStore.incrementUnigramCount("謝謝", "ㄒㄧㄝˋㄒㄧㄝ˙") }
        targetStore.addCustomPhrase("ㄅㄅ", "掰掰")

        val summary = targetStore.importFromJson(backupJson)
        assertEquals(5, targetStore.getUnigramCount("謝謝", "ㄒㄧㄝˋㄒㄧㄝ˙"))
        assertEquals(1, targetStore.getUnigramCount("真的假的", "ㄓㄣㄉㄜ˙ㄐㄧㄚˇㄉㄜ˙"))
        assertEquals(1, targetStore.getBigramCount("今天", "超讚"))
        assertEquals(2, targetStore.totalCustomPhraseCount())
        assertEquals(1, summary.addedCustomPhrases)

        // Importing the exact same backup again should produce zero duplicates
        val secondSummary = targetStore.importFromJson(backupJson)
        assertEquals(0, secondSummary.addedOrUpdatedUnigrams)
        assertEquals(0, secondSummary.addedOrUpdatedBigrams)
        assertEquals(0, secondSummary.addedCustomPhrases)
        assertEquals(2, targetStore.totalCustomPhraseCount())
    }

    @Test
    fun singleItemDeletionRemovesLearnedWordCustomPhraseAndOrphanBigrams() {
        val file = File(tempFolder.newFolder("lexicon_del"), UserDictionaryStore.FILE_NAME)
        val store = UserDictionaryStore(file)

        store.incrementUnigramCount("誤記詞", "ㄨˋㄐㄧˋㄘˊ")
        store.incrementUnigramCount("常用詞", "ㄔㄤˊㄩㄥˋㄘˊ")
        store.incrementBigramCount("誤記詞", "常用詞")
        store.addCustomPhrase("ㄗㄉ", "自訂短語")

        assertTrue(store.removeLearnedWord("誤記詞", "ㄨˋㄐㄧˋㄘˊ"))
        assertFalse(store.removeLearnedWord("誤記詞", "ㄨˋㄐㄧˋㄘˊ"))
        assertEquals(0, store.getUnigramCount("誤記詞", "ㄨˋㄐㄧˋㄘˊ"))
        assertEquals(0, store.getBigramCount("誤記詞", "常用詞"))
        assertEquals(1, store.getUnigramCount("常用詞", "ㄔㄤˊㄩㄥˋㄘˊ"))

        assertTrue(store.removeCustomPhrase("ㄗㄉ", "自訂短語"))
        assertEquals(0, store.totalCustomPhraseCount())

        // Verify deletion persisted to disk
        store.flushPendingSave()
        val reloaded = UserDictionaryStore(file)
        assertEquals(0, reloaded.getUnigramCount("誤記詞", "ㄨˋㄐㄧˋㄘˊ"))
        assertEquals(0, reloaded.totalCustomPhraseCount())
        assertEquals(1, reloaded.getUnigramCount("常用詞", "ㄔㄤˊㄩㄥˋㄘˊ"))
    }

    @Test
    fun customPhraseLookupMatchesAcrossZhuyinLayouts() {
        val file = File(tempFolder.newFolder("lexicon_lookup"), UserDictionaryStore.FILE_NAME)
        val store = UserDictionaryStore(file)
        store.addCustomPhrase("ㄋㄧˇㄏㄠˇ", "哈囉你好")

        val ultra = ZhuyinLayoutPreset.ULTRA_LOW_COLLISION_11
        val codeUltra = ultra.encodeZhuyin("ㄋㄧˇㄏㄠˇ")
        val matchesUltra = store.findMatchingCustomPhrases(codeUltra, ultra)
        assertEquals(1, matchesUltra.size)
        assertEquals("哈囉你好", matchesUltra.first().phrase)

        val trad = ZhuyinLayoutPreset.TRADITIONAL_10
        val codeTrad = trad.encodeZhuyin("ㄋㄧˇㄏㄠˇ")
        val matchesTrad = store.findMatchingCustomPhrases(codeTrad, trad)
        assertEquals(1, matchesTrad.size)
        assertEquals("哈囉你好", matchesTrad.first().phrase)
    }

    @Test
    fun learnedCountsDecayWithAge() {
        val dir = tempFolder.newFolder("lexicon_decay")
        val store = UserDictionaryStore(File(dir, "decay.json"))
        val ninetyDaysAgo = System.currentTimeMillis() - 90L * 24 * 60 * 60 * 1000
        val json = """
            {"version": 1,
             "unigrams": [{"word": "舊習慣", "zhuyin": "ㄐㄧㄡˋㄒㄧˊㄍㄨㄢˋ", "count": 80, "ts": $ninetyDaysAgo}],
             "bigrams": [], "customPhrases": []}
        """.trimIndent()
        store.importFromJson(json)
        // 90 days = 3 half-lives -> 80 / 8 = 10
        assertEquals(10, store.getUnigramCount("舊習慣", "ㄐㄧㄡˋㄒㄧˊㄍㄨㄢˋ"))
    }

    @Test
    fun clearAllLearningRemovesEverythingAndPersists() {
        val file = File(tempFolder.newFolder("lexicon_clear"), UserDictionaryStore.FILE_NAME)
        val store = UserDictionaryStore(file)
        store.incrementUnigramCount("嘉玉美濃瓜", "ㄐㄧㄚㄩˋㄇㄟˇㄋㄨㄥˊㄍㄨㄚ")
        store.incrementBigramCount("嘉玉美濃瓜", "超甜")
        store.addCustomPhrase("ㄍㄨㄚ", "美濃瓜禮盒")
        store.clearAllLearning()
        assertEquals(0, store.totalLearnedWordCount())
        assertEquals(0, store.totalBigramCount())
        assertEquals(0, store.totalCustomPhraseCount())
        store.flushPendingSave()
        val reloaded = UserDictionaryStore(file)
        assertEquals(0, reloaded.totalLearnedWordCount())
        assertEquals(0, reloaded.getBigramCount("嘉玉美濃瓜", "超甜"))
    }

    @Test
    fun personalBigramSurvivesReload() {
        val file = File(tempFolder.newFolder("lexicon_pbigram"), UserDictionaryStore.FILE_NAME)
        val store = UserDictionaryStore(file)
        repeat(3) { store.incrementBigramCount("今天", "採收") }
        store.flushPendingSave()
        val reloaded = UserDictionaryStore(file)
        assertEquals(3, reloaded.getBigramCount("今天", "採收"))
        assertEquals(listOf("採收" to 3), reloaded.getBigramsAfter("今天"))
    }

    @Test
    fun personalTrigramRoundTripsAndClears() {
        val file = File(tempFolder.newFolder("lexicon_trigram"), UserDictionaryStore.FILE_NAME)
        val store = UserDictionaryStore(file)
        repeat(3) { store.incrementTrigramCount("今天", "去", "溫室") }
        store.incrementTrigramCount("今天", "去", "市場")
        assertEquals(3, store.getTrigramCount("今天", "去", "溫室"))
        assertEquals(
            listOf("溫室" to 3, "市場" to 1),
            store.getTrigramsAfter("今天", "去")
        )
        store.flushPendingSave()
        val reloaded = UserDictionaryStore(file)
        assertEquals(3, reloaded.getTrigramCount("今天", "去", "溫室"))
        assertEquals(2, reloaded.totalTrigramCount())

        reloaded.clearAllLearning()
        assertEquals(0, reloaded.totalTrigramCount())
        assertEquals(0, reloaded.getTrigramCount("今天", "去", "溫室"))
    }

    @Test
    fun adaptiveBigramScoreRewardsDominantFollowUp() {
        val dir = tempFolder.newFolder("lexicon_adaptive")
        val store = UserDictionaryStore(File(dir, "adaptive.json"))
        // Same count (4), different share: 採收 is the only follow-up of
        // 今天, while 市場 is one of many follow-ups of 明天.
        repeat(4) { store.incrementBigramCount("今天", "採收") }
        repeat(4) { store.incrementBigramCount("明天", "市場") }
        repeat(12) { store.incrementBigramCount("明天", "休息") }
        val dominant = store.personalBigramScore("今天", "採收")
        val diffuse = store.personalBigramScore("明天", "市場")
        assertTrue("dominant=$dominant diffuse=$diffuse", dominant > diffuse)
        // Unknown pairs score zero.
        assertEquals(0.0, store.personalBigramScore("今天", "市場"), 0.0)
    }

    @Test
    fun weightedIncrementLearnsFasterAndIndexSurvivesReload() {
        val file = File(tempFolder.newFolder("lexicon_weight"), UserDictionaryStore.FILE_NAME)
        val store = UserDictionaryStore(file)
        store.incrementUnigramCount("美濃瓜", "ㄇㄟˇㄋㄨㄥˊㄍㄨㄚ", weight = 2)
        store.incrementBigramCount("嘉玉", "美濃瓜", weight = 2)
        store.incrementBigramCount("嘉玉", "禮盒")
        assertEquals(2, store.getUnigramCount("美濃瓜", "ㄇㄟˇㄋㄨㄥˊㄍㄨㄚ"))
        assertEquals(
            listOf("美濃瓜" to 2, "禮盒" to 1),
            store.getBigramsAfter("嘉玉")
        )
        store.flushPendingSave()
        val reloaded = UserDictionaryStore(file)
        assertEquals(
            listOf("美濃瓜" to 2, "禮盒" to 1),
            reloaded.getBigramsAfter("嘉玉")
        )
    }

    @Test
    fun rollbackRecentLearnDecrementsAndRemovesZeroedEntries() {
        val file = File(tempFolder.newFolder("lexicon_rollback"), UserDictionaryStore.FILE_NAME)
        val store = UserDictionaryStore(file)

        // Learn once then roll back -> both unigram and bigram removed completely
        store.incrementUnigramCount("誤選詞", "ㄨˋㄒㄩㄢˇㄘˊ")
        store.incrementBigramCount("我", "誤選詞")
        assertEquals(1, store.getUnigramCount("誤選詞", "ㄨˋㄒㄩㄢˇㄘˊ"))
        assertEquals(1, store.getBigramCount("我", "誤選詞"))

        assertTrue(store.rollbackRecentLearn("誤選詞", prevWord = "我", zhuyin = "ㄨˋㄒㄩㄢˇㄘˊ"))
        assertEquals(0, store.getUnigramCount("誤選詞", "ㄨˋㄒㄩㄢˇㄘˊ"))
        assertEquals(0, store.getBigramCount("我", "誤選詞"))

        // Learn twice then roll back once -> count decrements from 2 to 1
        store.incrementUnigramCount("常選", "ㄔㄤˊㄒㄩㄢˇ")
        store.incrementUnigramCount("常選", "ㄔㄤˊㄒㄩㄢˇ")
        store.incrementBigramCount("很", "常選")
        store.incrementBigramCount("很", "常選")
        assertTrue(store.rollbackRecentLearn("常選", prevWord = "很", zhuyin = "ㄔㄤˊㄒㄩㄢˇ"))
        assertEquals(1, store.getUnigramCount("常選", "ㄔㄤˊㄒㄩㄢˇ"))
        assertEquals(1, store.getBigramCount("很", "常選"))
    }

    @Test
    fun weightedDecrementAndTrigramRollbackRemoveZeroedEntriesCleanly() {
        val file = File(tempFolder.newFolder("lexicon_wrollback"), UserDictionaryStore.FILE_NAME)
        val store = UserDictionaryStore(file)

        store.incrementUnigramCount("今天", "ㄐㄧㄣㄊㄧㄢ", weight = 2)
        store.incrementUnigramCount("天氣", "ㄊㄧㄢㄑㄧˋ", weight = 2)
        store.incrementBigramCount("我", "今天", weight = 2)
        store.incrementBigramCount("今天", "天氣", weight = 2)
        store.incrementTrigramCount("我", "今天", "天氣", weight = 2)

        // Roll back the exact weight-2 chain
        store.decrementTrigramCount("我", "今天", "天氣", weight = 2)
        store.decrementBigramCount("今天", "天氣", weight = 2)
        store.decrementBigramCount("我", "今天", weight = 2)
        store.decrementUnigramCount("天氣", "ㄊㄧㄢㄑㄧˋ", weight = 2)
        store.decrementUnigramCount("今天", "ㄐㄧㄣㄊㄧㄢ", weight = 2)

        assertEquals(0, store.getUnigramCount("今天", "ㄐㄧㄣㄊㄧㄢ"))
        assertEquals(0, store.getUnigramCount("天氣", "ㄊㄧㄢㄑㄧˋ"))
        assertEquals(0, store.getBigramCount("我", "今天"))
        assertEquals(0, store.getBigramCount("今天", "天氣"))
        assertEquals(0, store.getTrigramCount("我", "今天", "天氣"))
        assertEquals(0, store.totalLearnedWordCount())
        assertEquals(0, store.totalBigramCount())
        assertEquals(0, store.totalTrigramCount())

        // Partial decrement: weight 3 -> rollback weight 2 -> leaves 1
        store.incrementUnigramCount("高雄", "ㄍㄠㄒㄩㄥˊ", weight = 3)
        store.incrementBigramCount("去", "高雄", weight = 3)
        store.incrementTrigramCount("明天", "去", "高雄", weight = 3)

        assertTrue(store.decrementUnigramCount("高雄", "ㄍㄠㄒㄩㄥˊ", weight = 2))
        assertTrue(store.decrementBigramCount("去", "高雄", weight = 2))
        assertTrue(store.decrementTrigramCount("明天", "去", "高雄", weight = 2))

        assertEquals(1, store.getUnigramCount("高雄", "ㄍㄠㄒㄩㄥˊ"))
        assertEquals(1, store.getBigramCount("去", "高雄"))
        assertEquals(1, store.getTrigramCount("明天", "去", "高雄"))
    }
}
