package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NeuralModelTest {

    @Test
    fun scoreIsDotProductAndZeroForOov() {
        val model = NeuralModel.createForTest(
            vocab = listOf("今天", "去", "學校"),
            contextEmb = byteArrayOf(10, 0, 0, 10, 5, 5),
            candidateEmb = byteArrayOf(0, 10, 10, 0, 5, 5),
            dim = 2,
            scale = 0.01f
        )
        // 今天 context (10,0) x 去 candidate (10,0) = 100 * 0.01 = 1.0
        assertEquals(1.0, model.score("今天", "去"), 1e-6)
        // 今天 x 學校 (5,5) = 50 * 0.01 = 0.5, ranked below 去
        assertTrue(model.score("今天", "去") > model.score("今天", "學校"))
        assertEquals(0.0, model.score("不存在", "去"), 1e-6)
        assertEquals(0.0, model.score("今天", "不存在"), 1e-6)
    }

    @Test
    fun scoreIsFastEnoughForPerKeystrokeUse() {
        val vocab = (0 until 16000).map { "詞$it" }
        val dim = 48
        val emb = ByteArray(vocab.size * dim) { (it % 17 - 8).toByte() }
        val model = NeuralModel.createForTest(vocab, emb, emb, dim, 0.001f)
        val start = System.nanoTime()
        var acc = 0.0
        repeat(20000) { acc += model.score("詞100", "詞${it % 16000}") }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000.0
        assertTrue(acc.isFinite())
        // 20k candidate scores (a keystroke scores at most a few hundred)
        // must stay well under the ~10-20 ms per-keystroke budget.
        assertTrue("20k scores took ${elapsedMs}ms", elapsedMs < 200.0)
    }
}
