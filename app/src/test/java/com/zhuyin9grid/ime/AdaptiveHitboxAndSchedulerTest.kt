package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveHitboxAndSchedulerTest {

    private val twoAdjacentKeys = listOf(
        KeyBounds(keyId = "0", left = 0f, top = 0f, right = 100f, bottom = 60f),
        KeyBounds(keyId = "1", left = 100f, top = 0f, right = 200f, bottom = 60f)
    )

    @Test
    fun boundaryTapWithin4dpBiasesTowardPredictedKey() {
        // Density = 3f -> 4dp = 12px. Tap at x=94f is inside key "0" (6px = 2dp from key "1").
        val hit = AdaptiveHitbox.findKeyIdAt(
            keys = twoAdjacentKeys,
            x = 94f,
            y = 30f,
            predictedNextKeyIds = setOf("1"),
            biasMarginPx = 12f,
            enabled = true
        )
        assertEquals("Should bias to predicted key '1'", "1", hit)
    }

    @Test
    fun tapFarFromBoundaryOrWhenDisabledReturnsDirectKey() {
        val farTap = AdaptiveHitbox.findKeyIdAt(
            keys = twoAdjacentKeys,
            x = 60f,
            y = 30f,
            predictedNextKeyIds = setOf("1"),
            biasMarginPx = 12f,
            enabled = true
        )
        assertEquals("Far tap should stay on direct key '0'", "0", farTap)

        val disabledTap = AdaptiveHitbox.findKeyIdAt(
            keys = twoAdjacentKeys,
            x = 94f,
            y = 30f,
            predictedNextKeyIds = setOf("1"),
            biasMarginPx = 12f,
            enabled = false
        )
        assertEquals("Disabled adaptive hitbox should return direct key '0'", "0", disabledTap)

        val outsideGap = AdaptiveHitbox.findKeyIdAt(
            keys = twoAdjacentKeys,
            x = 250f,
            y = 30f,
            predictedNextKeyIds = setOf("1"),
            biasMarginPx = 12f,
            enabled = true
        )
        assertNull("Far outside tap should return null", outsideGap)
    }

    @Test
    fun conflatedSchedulerStartsImmediatelyAndConflatesInFlightRequests() {
        val executed = mutableListOf<Int>()
        val pendingCallbacks = mutableListOf<() -> Unit>()

        val scheduler = ConflatedQueryScheduler<Int> { req, onComplete ->
            executed.add(req)
            pendingCallbacks.add(onComplete)
        }

        // First request starts immediately (0ms, no queue)
        scheduler.submit(1)
        assertEquals(listOf(1), executed)
        assertTrue(scheduler.isRunning)

        // While request 1 is in flight, rapid inputs 2, 3, 4 conflate to only 4
        scheduler.submit(2)
        scheduler.submit(3)
        scheduler.submit(4)
        assertEquals(listOf(1), executed)
        assertTrue(scheduler.hasPending)

        // Completing 1 immediately dispatches latest pending (4), skipping 2 and 3
        pendingCallbacks.removeAt(0).invoke()
        assertEquals(listOf(1, 4), executed)
        assertFalse(scheduler.hasPending)

        // Completing 4 returns scheduler to idle
        pendingCallbacks.removeAt(0).invoke()
        assertFalse(scheduler.isRunning)

        // Next keystroke after idle again runs immediately at 0ms
        scheduler.submit(5)
        assertEquals(listOf(1, 4, 5), executed)
    }
}
