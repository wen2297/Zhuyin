package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CorpusBigramIndexTest {

    private fun sampleIndex(): CorpusBigramIndex {
        val b = CorpusBigramIndex.Builder()
        b.add("我", "今天", 320)
        b.add("我", "想", 400)
        b.add("我", "去", 150)
        b.add("今天", "去", 280)
        b.add("今天", "天氣", 390)
        b.add("去", "市場", 410)
        // Duplicate pair: last row wins (INSERT OR REPLACE semantics).
        b.add("我", "去", 175)
        return b.build()
    }

    @Test
    fun scoreMatchesStoredValuesAndZeroForUnknown() {
        val idx = sampleIndex()
        assertEquals(3.20, idx.score("我", "今天"), 1e-9)
        assertEquals(4.00, idx.score("我", "想"), 1e-9)
        assertEquals(1.75, idx.score("我", "去"), 1e-9)
        assertEquals(2.80, idx.score("今天", "去"), 1e-9)
        assertEquals(0.0, idx.score("我", "市場"), 1e-9)
        assertEquals(0.0, idx.score("不存在", "去"), 1e-9)
        assertEquals(0.0, idx.score("我", "不存在"), 1e-9)
        // Word seen only as a next word has an empty prev range.
        assertEquals(0.0, idx.score("市場", "我"), 1e-9)
        assertEquals(6, idx.rowCount)
    }

    @Test
    fun topNextIsScoreOrderedAndLimited() {
        val idx = sampleIndex()
        assertEquals(
            listOf("想" to 4.00, "今天" to 3.20, "去" to 1.75),
            idx.topNext("我", 10)
        )
        assertEquals(listOf("想" to 4.00), idx.topNext("我", 1))
        assertTrue(idx.topNext("不存在", 10).isEmpty())
        assertTrue(idx.topNext("市場", 10).isEmpty())
    }

    @Test
    fun lookupIsFastEnoughForDecodeTransitions() {
        // Corpus-scale shape: ~9k prev words, ~34 next each (300k rows).
        val b = CorpusBigramIndex.Builder()
        for (p in 0 until 9000) {
            for (n in 0 until 34) {
                b.add("詞$p", "詞${(p * 7 + n * 131) % 16000}", 100 + (n * 37) % 300)
            }
        }
        val idx = b.build()
        val start = System.nanoTime()
        var acc = 0.0
        // A long burst decode scores at most a few hundred transitions;
        // 100k lookups is two orders of magnitude beyond that.
        repeat(100_000) { acc += idx.score("詞${it % 9000}", "詞${(it * 13) % 16000}") }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000.0
        assertTrue(acc.isFinite())
        assertTrue("100k lookups took ${elapsedMs}ms", elapsedMs < 200.0)
    }
}
