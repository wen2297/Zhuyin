package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Glide (swipe) typing invariants: a tap never activates, a flick
 * graze never activates, a real glide yields the key sequence in
 * order, and the sequence decodes through the normal engine query.
 */
class SwipeGestureTrackerTest {

    private val keyW = 100f

    @Test
    fun tapNeverActivatesSwipe() {
        val tracker = SwipeGestureTracker()
        tracker.reset("ㄋ")
        // Small jitter inside the start key (tap / long-press).
        assertFalse(tracker.onMove("ㄋ", 50f, 50f, keyW))
        assertFalse(tracker.onMove("ㄋ", 58f, 44f, keyW))
        assertFalse(tracker.isActive)
        assertEquals(emptyList<String>(), tracker.finish())
    }

    @Test
    fun flickGrazeDoesNotActivateSwipe() {
        val tracker = SwipeGestureTracker()
        tracker.reset("ㄋ")
        // Flick toward the neighbour: crosses the border shallowly
        // (10px into a 100px key) then returns -- must stay a flick.
        assertFalse(tracker.onMove("ㄧ", 105f, 50f, keyW))
        assertFalse(tracker.onMove("ㄧ", 112f, 50f, keyW))
        assertFalse(tracker.onMove("ㄋ", 80f, 50f, keyW))
        assertFalse(tracker.isActive)
        assertEquals(emptyList<String>(), tracker.finish())
    }

    @Test
    fun glideYieldsKeySequenceInOrder() {
        val tracker = SwipeGestureTracker()
        tracker.reset("ㄋ")
        // Enter ㄧ deeply (entry at x=100, travel to x=150 >= 35% depth).
        assertFalse(tracker.onMove("ㄧ", 100f, 50f, keyW))
        assertTrue(tracker.onMove("ㄧ", 150f, 50f, keyW))
        assertTrue(tracker.isActive)
        // Continue through ㄏ and ㄠ; consecutive repeats collapse.
        tracker.onMove("ㄏ", 210f, 50f, keyW)
        tracker.onMove("ㄏ", 240f, 50f, keyW)
        tracker.onMove("ㄠ", 310f, 50f, keyW)
        tracker.onMove(null, 400f, 50f, keyW)
        assertEquals(listOf("ㄋ", "ㄧ", "ㄏ", "ㄠ"), tracker.finish())
    }

    @Test
    fun glideRevisitAfterOtherKeyAppendsAgain() {
        val tracker = SwipeGestureTracker()
        tracker.reset("ㄅ")
        tracker.onMove("ㄚ", 100f, 50f, keyW)
        assertTrue(tracker.onMove("ㄚ", 150f, 50f, keyW))
        tracker.onMove("ㄅ", 210f, 50f, keyW)
        tracker.onMove("ㄚ", 310f, 50f, keyW)
        assertEquals(listOf("ㄅ", "ㄚ", "ㄅ", "ㄚ"), tracker.finish())
    }

    @Test
    fun glideSequenceDecodesThroughEngine() {
        // Swipe ㄋ->ㄧ->ㄏ->ㄠ must offer 你好 via the normal query path,
        // with the same ranking guardrails as tapping.
        val hits = listOf(
            DictHit("你好", "ㄋㄧˇㄏㄠˇ", 350_000),
            DictHit("你", "ㄋㄧˇ", 300_000),
            DictHit("好", "ㄏㄠˇ", 300_000)
        )
        val lookup = object : DictLookup {
            override fun queryByGridCode(code: String, limit: Int): List<DictHit> = emptyList()
            override fun queryByBaseReading(baseReading: String, limit: Int): List<DictHit> =
                hits.filter { it.reading.filter { c -> c !in "ˊˇˋ˙ˉ" } == baseReading }
                    .take(limit)
            override fun queryAssociations(firstChar: String, limit: Int): List<String> =
                emptyList()
            override fun totalCount(): Int = hits.size
        }
        val engine = ZhuyinEngine(dictLookup = lookup)
        val tracker = SwipeGestureTracker()
        tracker.reset("ㄋ")
        tracker.onMove("ㄧ", 100f, 50f, keyW)
        tracker.onMove("ㄧ", 150f, 50f, keyW)
        tracker.onMove("ㄏ", 210f, 50f, keyW)
        tracker.onMove("ㄠ", 310f, 50f, keyW)
        val tokens = tracker.finish().map { InputToken.ExactSymbol(it[0]) }
        val result = engine.query(tokens, useFullKeyboard = true)
        assertEquals("你好", result.candidates.firstOrNull()?.entry?.word)
    }
}
