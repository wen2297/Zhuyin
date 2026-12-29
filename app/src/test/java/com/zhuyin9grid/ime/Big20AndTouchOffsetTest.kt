package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Big20AndTouchOffsetTest {

    private val all37Zhuyin: Set<Char> =
        "ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙㄧㄨㄩㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄦ".toSet()

    @Test
    fun big20LayoutCoversAll37SymbolsWithoutDuplicatesOrOmissions() {
        val seen = mutableListOf<Char>()
        for (slot in Big20ZhuyinLayout.ALL_PHONETIC_SLOTS) {
            for (ch in slot.symbols) {
                seen.add(ch)
            }
        }
        assertEquals("Should have exactly 21 phonetic keys", 21, Big20ZhuyinLayout.ALL_PHONETIC_SLOTS.size)
        assertEquals("Should contain exactly 37 Zhuyin symbols total", 37, seen.size)
        assertEquals("Should have zero duplicate symbols", 37, seen.toSet().size)
        assertEquals("Should cover all 37 standard Zhuyin symbols", all37Zhuyin, seen.toSet())
        assertEquals(
            "BIG_20_INTUITIVE preset should match Big20ZhuyinLayout",
            Big20ZhuyinLayout.ALL_PHONETIC_SLOTS,
            ZhuyinLayoutPreset.BIG_20_INTUITIVE.gridSlots
        )
        // Verify all 21 keyCodes pass isValidKeyCode (incl. the 21st code K)
        for (slot in Big20ZhuyinLayout.ALL_PHONETIC_SLOTS) {
            assertTrue(
                "Key code ${slot.keyCode} must be valid",
                ZhuyinLayoutPreset.isValidKeyCode(slot.keyCode)
            )
        }
        // All four tones live in the main grid: ˊ/ˇ/ˋ down col 7, ˙ at row 4 col 6
        val tones = Big20ZhuyinLayout.ROWS.flatMap { row -> row.mapNotNull { it.tone } }.toSet()
        assertEquals(
            setOf(ZhuyinTone.SECOND, ZhuyinTone.THIRD, ZhuyinTone.FOURTH, ZhuyinTone.NEUTRAL),
            tones
        )
        // Verify NINE_GRID_PRESETS excludes BIG_20_INTUITIVE
        assertFalse(ZhuyinLayoutPreset.NINE_GRID_PRESETS.contains(ZhuyinLayoutPreset.BIG_20_INTUITIVE))
    }

    @Test
    fun big20LayoutInvariantsBackspaceTopRightAndTonePositions() {
        val rows = Big20ZhuyinLayout.ROWS
        // 4 rows x 7 keys; row 5 is the service-built 4-key bottom bar
        assertEquals(4, rows.size)
        for (row in rows) assertEquals(7, row.size)
        // Backspace exactly once, at row 1 col 7 (0,6)
        val backspaces = rows.flatMapIndexed { r, row ->
            row.mapIndexedNotNull { c, cell -> if (cell.isBackspace) r to c else null }
        }
        assertEquals(listOf(0 to 6), backspaces)
        // Each tone exactly once at its specified position
        val tonePositions = rows.flatMapIndexed { r, row ->
            row.mapIndexedNotNull { c, cell -> cell.tone?.let { it to (r to c) } }
        }.toMap()
        assertEquals(
            mapOf(
                ZhuyinTone.SECOND to (1 to 6),
                ZhuyinTone.THIRD to (2 to 6),
                ZhuyinTone.FOURTH to (3 to 6),
                ZhuyinTone.NEUTRAL to (3 to 5)
            ),
            tonePositions
        )
        // Direct punctuation ，/。 exactly once each at row 4 cols 3-4
        val punctPositions = rows.flatMapIndexed { r, row ->
            row.mapIndexedNotNull { c, cell -> cell.punctuation?.let { it to (r to c) } }
        }.toMap()
        assertEquals(mapOf("，" to (3 to 2), "。" to (3 to 3)), punctPositions)
        // Consonant-top / vowel-bottom pairings, enumerated exhaustively
        assertEquals(
            listOf(
                "ㄅㄚ", "ㄉㄞ", "ㄍㄢ", "ㄐㄧ", "ㄓㄦ", "ㄗ",
                "ㄆㄛ", "ㄊㄟ", "ㄎㄣ", "ㄑㄨ", "ㄔ", "ㄘ",
                "ㄇㄜ", "ㄋㄠ", "ㄏㄤ", "ㄒㄩ", "ㄕ", "ㄙ",
                "ㄈㄝ", "ㄌㄡ", "ㄖㄥ"
            ),
            Big20ZhuyinLayout.ALL_PHONETIC_SLOTS.map { it.symbols }
        )
        // Every initial is a primary (top) symbol; every final/medial is secondary (bottom)
        val initials = "ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙ".toSet()
        val finals = "ㄧㄨㄩㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄦ".toSet()
        assertEquals(21, initials.size)
        assertEquals(16, finals.size)
        for (slot in Big20ZhuyinLayout.ALL_PHONETIC_SLOTS) {
            assertTrue("Primary ${slot.symbols[0]} must be an initial", slot.symbols[0] in initials)
            if (slot.symbols.length >= 2) {
                assertTrue("Secondary ${slot.symbols[1]} must be a final/medial", slot.symbols[1] in finals)
            }
        }
        assertEquals(initials, Big20ZhuyinLayout.ALL_PHONETIC_SLOTS.map { it.symbols[0] }.toSet())
        // Same-key double press encodes cleanly (no dedup): ㄐㄧ, ㄒㄩ, ㄐㄧㄚ
        assertEquals("33", Big20ZhuyinLayout.encodeZhuyin("ㄐㄧ"))
        assertEquals("FF", Big20ZhuyinLayout.encodeZhuyin("ㄒㄩ"))
        assertEquals("330", Big20ZhuyinLayout.encodeZhuyin("ㄐㄧㄚ"))
        assertEquals(
            Big20ZhuyinLayout.encodeZhuyin("ㄐㄧㄚ"),
            ZhuyinLayoutPreset.BIG_20_INTUITIVE.encodeZhuyin("ㄐㄧㄚ")
        )
        // No duplicate keyCodes among phonetic keys; backspace/tone codes disjoint from them
        val phoneticCodes = Big20ZhuyinLayout.ALL_PHONETIC_SLOTS.map { it.keyCode }
        assertEquals(phoneticCodes.size, phoneticCodes.toSet().size)
        assertFalse('⌫' in phoneticCodes)
        for (tone in listOf('ˊ', 'ˇ', 'ˋ', '˙', '，', '。')) assertFalse(tone in phoneticCodes)
    }

    @Test
    fun big20LayoutMeetsZeroCollisionAndMaxBucketTargets() {
        val syllables = ValidSyllables.ALL
        assertTrue("Expected >= 400 valid Mandarin syllables, got ${syllables.size}", syllables.size >= 400)

        val buckets = HashMap<String, MutableList<String>>()
        for (syl in syllables) {
            val code = Big20ZhuyinLayout.encodeZhuyin(syl)
            assertEquals("Every symbol in $syl should encode to a keyCode", syl.length, code.length)
            buckets.getOrPut(code) { mutableListOf() }.add(syl)
        }

        val zeroCollisionCount = buckets.values.count { it.size == 1 }
        val maxCollision = buckets.values.maxOf { it.size }
        val zeroCollisionRatio = zeroCollisionCount.toDouble() / syllables.size.toDouble()
        println("Big20 collision stats: total=${syllables.size}, zeroCollision=$zeroCollisionCount (${"%.2f".format(zeroCollisionRatio * 100)}%), maxBucket=$maxCollision")

        assertTrue(
            "Zero-collision ratio should be >= 98%, actual=${"%.2f".format(zeroCollisionRatio * 100)}% ($zeroCollisionCount/${syllables.size})",
            zeroCollisionRatio >= 0.98
        )
        assertTrue(
            "Max collision bucket should be <= 2, actual=$maxCollision",
            maxCollision <= 2
        )
    }

    @Test
    fun big20AdjacentKeysAreSymmetricAndValid() {
        val validCodes = Big20ZhuyinLayout.ALL_PHONETIC_SLOTS.map { it.keyCode }.toSet()
        assertEquals(21, Big20ZhuyinLayout.ADJACENT_KEYS.size)
        for ((k, neighbors) in Big20ZhuyinLayout.ADJACENT_KEYS) {
            assertTrue("Key $k must be valid", k in validCodes)
            assertTrue("Key $k must have at least 1 orthogonal neighbor", neighbors.size >= 1)
            for (n in neighbors) {
                assertTrue("Neighbor $n of $k must be valid", n in validCodes)
                assertTrue("Adjacency must be symmetric ($k <-> $n)", k in Big20ZhuyinLayout.ADJACENT_KEYS[n].orEmpty())
            }
        }
    }

    @Test
    fun touchOffsetModelConvergesClampsAndResets() {
        val model = TouchOffsetModel()
        val mode = InputKeyboardMode.BIG_20.badgeLabel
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
