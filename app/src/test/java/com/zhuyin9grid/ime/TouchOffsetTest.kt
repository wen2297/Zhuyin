package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchOffsetTest {

    private val all37Zhuyin: Set<Char> =
        "ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙㄧㄨㄩㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄦ".toSet()

    /** Legacy 20/21-key saved values must fall back to nine-grid, not crash. */
    @Test
    fun legacyBig20PreferenceValuesFallBackToNineGrid() {
        assertEquals(InputKeyboardMode.NINE_GRID, InputKeyboardMode.fromPrefValue("big_20"))
        assertEquals(InputKeyboardMode.NINE_GRID, InputKeyboardMode.fromPrefValue(null))
        assertEquals(InputKeyboardMode.NINE_GRID, InputKeyboardMode.fromPrefValue("garbage"))
        assertEquals(
            ZhuyinLayoutPreset.DEFAULT,
            ZhuyinLayoutPreset.fromPrefValue("big_20_intuitive")
        )
        // Toolbar toggle is a direct 2-way switch now.
        assertEquals(InputKeyboardMode.FULL_41, InputKeyboardMode.NINE_GRID.next())
        assertEquals(InputKeyboardMode.NINE_GRID, InputKeyboardMode.FULL_41.next())
        assertEquals(2, InputKeyboardMode.entries.size)
    }

    /** Every nine-grid preset covers all 37 symbols exactly once. */
    @Test
    fun nineGridPresetsCoverAll37SymbolsWithoutDuplicatesOrOmissions() {
        assertEquals(6, ZhuyinLayoutPreset.NINE_GRID_PRESETS.size)
        for (preset in ZhuyinLayoutPreset.NINE_GRID_PRESETS) {
            val seen = preset.gridSlots.filterNotNull().flatMap { it.symbols.toList() }
            assertEquals("$preset duplicates: $seen", seen.size, seen.toSet().size)
            assertEquals("$preset coverage", all37Zhuyin, seen.toSet())
            for (slot in preset.gridSlots.filterNotNull()) {
                assertTrue(
                    "$preset keyCode ${slot.keyCode} must be valid",
                    ZhuyinLayoutPreset.isValidKeyCode(slot.keyCode)
                )
            }
        }
        // Removed 21st key code must be rejected again.
        assertFalse(ZhuyinLayoutPreset.isValidKeyCode('K'))
        assertFalse(ZhuyinLayoutPreset.isValidKeyCode('B'))
    }

    /** Adjacent-key map (fuzzy correction) is symmetric for every preset. */
    @Test
    fun nineGridAdjacentKeysAreSymmetricAndValid() {
        for (preset in ZhuyinLayoutPreset.NINE_GRID_PRESETS) {
            val adjacent = FullZhuyinLayout.adjacentKeysFor9Grid(preset)
            for ((key, neighbors) in adjacent) {
                assertTrue(ZhuyinLayoutPreset.isValidKeyCode(key))
                for (n in neighbors) {
                    assertTrue(
                        "$preset adjacency $key->$n must be symmetric",
                        adjacent[n]?.contains(key) == true
                    )
                }
            }
        }
    }

    @Test
    fun touchOffsetModelConvergesClampsAndResets() {
        val model = TouchOffsetModel()
        val mode = InputKeyboardMode.FULL_41.badgeLabel
        val keyId = "0"

        // Initially zero
        assertEquals(0f to 0f, model.getOffsetDp(mode, keyId))

        // Extreme delta (> 16dp) must be ignored
        assertFalse(model.recordSample(mode, keyId, 20f, 0f))
        assertFalse(model.recordSample(mode, keyId, 0f, -18f))
        assertEquals(0f to 0f, model.getOffsetDp(mode, keyId))

        // Repeated +5dp right taps converge positively toward +5dp
        repeat(25) {
            assertTrue(model.recordSample(mode, keyId, 5f, -2f))
        }
        val (ox, oy) = model.getOffsetDp(mode, keyId)
        assertTrue("offsetX should converge close to +5dp, got $ox", ox in 4.0f..5.1f)
        assertTrue("offsetY should converge close to -2dp, got $oy", oy in -2.1f..-1.5f)

        // Clamping strictly within [-7f, +7f] dp even with repeated +15dp taps
        repeat(50) {
            assertTrue(model.recordSample(mode, keyId, 15f, -15f))
        }
        val (clampedX, clampedY) = model.getOffsetDp(mode, keyId)
        assertEquals(7f, clampedX, 0.0001f)
        assertEquals(-7f, clampedY, 0.0001f)

        // Reset clears back to zero
        model.reset()
        assertEquals(0f to 0f, model.getOffsetDp(mode, keyId))
    }

    @Test
    fun adaptiveHitboxHonorsPersonalTouchOffsets() {
        val keys = listOf(
            KeyBounds("A", 0f, 0f, 100f, 100f),
            KeyBounds("B", 100f, 0f, 200f, 100f)
        )
        // Without offset, x=104 hits B
        assertEquals("B", AdaptiveHitbox.findKeyIdAt(keys, 104f, 50f, emptySet(), 0f, true))
        // With A shifted +8px right, A's effective hitbox is [8, 108], B stays [100, 200]
        // First matching shifted key A captures x=104
        val offsets = mapOf("A" to (8f to 0f))
        assertEquals("A", AdaptiveHitbox.findKeyIdAt(keys, 104f, 50f, emptySet(), 0f, true, offsets))
    }
}
