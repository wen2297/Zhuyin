package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rapid typing: a second finger often lands before the first lifts.
 * Every overlapping tap must register exactly once, in down order.
 */
class MultiTouchTapTrackerTest {

    @Test
    fun overlappingFingersEachFireOnce() {
        // Two keys, each with its own tracker, fingers overlap:
        // down A(0), down B(1), up A(0), up B(1)
        val keyA = MultiTouchTapTracker()
        val keyB = MultiTouchTapTracker()
        val fired = mutableListOf<String>()
        if (keyA.onDown(0)) fired.add("A")
        if (keyB.onDown(1)) fired.add("B")
        assertTrue(keyA.onUp(0))
        assertTrue(keyB.onUp(1))
        assertEquals(listOf("A", "B"), fired)
    }

    @Test
    fun rapidSequenceNoLostKeys() {
        // Simulate 20 rapid taps alternating two keys with overlap:
        // each down happens before the previous up.
        val keys = listOf(MultiTouchTapTracker(), MultiTouchTapTracker())
        var fired = 0
        var pointer = 0
        repeat(20) { i ->
            if (keys[i % 2].onDown(pointer)) fired++
            if (i > 0) keys[(i - 1) % 2].onUp(pointer - 1)
            pointer++
        }
        keys[1].onUp(pointer - 1)
        assertEquals(20, fired)
    }

    @Test
    fun duplicateDownSamePointerDoesNotRefire() {
        val tracker = MultiTouchTapTracker()
        assertTrue(tracker.onDown(0))
        assertFalse(tracker.onDown(0))
        assertTrue(tracker.onUp(0))
        // After release the same pointer id can fire again.
        assertTrue(tracker.onDown(0))
    }

    @Test
    fun resetClearsActivePointers() {
        val tracker = MultiTouchTapTracker()
        tracker.onDown(0)
        tracker.onDown(1)
        assertTrue(tracker.isActive)
        tracker.reset()
        assertFalse(tracker.isActive)
        assertTrue(tracker.onDown(0))
    }
}
