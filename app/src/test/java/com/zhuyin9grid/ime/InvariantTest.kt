package com.zhuyin9grid.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Cross-cutting invariants, enumerated exhaustively where the state space
 * is small and property-tested with a fixed seed where it is not.
 * Each test names the bug class it guards against.
 */
class InvariantTest {

    /**
     * Bug class: decoder layout diverging from the dictionary encoding
     * column (the 21-key ㄖㄨ no-candidates bug). With only 9-grid + 41-key
     * left, the effective decoder layout must always be the saved 9-grid
     * preset, for every mode x preset combination, and every preset must
     * map to a distinct dictionary meta id so columns never alias.
     */
    @Test
    fun effectiveDecoderLayoutAndMetaIdsAreConsistentForAllModes() {
        val metaIds = HashSet<String>()
        for (preset in ZhuyinLayoutPreset.entries) {
            for (mode in InputKeyboardMode.entries) {
                assertEquals(
                    preset,
                    ZhuyinEngineHolder.effectiveDecoderLayout(mode, preset)
                )
            }
            assertTrue(
                "meta id collision for ${preset.name}",
                metaIds.add(ZhuyinEngineHolder.layoutMetaId(preset))
            )
        }
        assertEquals(ZhuyinLayoutPreset.entries.size, metaIds.size)
    }

    /** Legacy mode/preset values from removed modes must fall back, never crash. */
    @Test
    fun legacyPreferenceValuesFallBackSafely() {
        assertEquals(InputKeyboardMode.NINE_GRID, InputKeyboardMode.fromPrefValue("big_20"))
        assertEquals(InputKeyboardMode.NINE_GRID, InputKeyboardMode.fromPrefValue(null))
        assertEquals(InputKeyboardMode.NINE_GRID, InputKeyboardMode.fromPrefValue(""))
        assertEquals(
            ZhuyinLayoutPreset.DEFAULT,
            ZhuyinLayoutPreset.fromPrefValue("big_20_intuitive")
        )
        assertEquals(ZhuyinLayoutPreset.DEFAULT, ZhuyinLayoutPreset.fromPrefValue(null))
    }

    /**
     * One-shot next-word prediction: exhaustive over commit source x
     * enabled. A prediction commit must never chain another prediction
     * round (it would keep covering the toolbar).
     */
    @Test
    fun nextWordPredictionIsStrictlyOneShot() {
        for (enabled in listOf(true, false)) {
            assertEquals(
                enabled,
                NextWordPredictionPolicy.shouldShowPredictionsAfter(
                    NextWordPredictionPolicy.CommitSource.TYPED, enabled
                )
            )
            assertFalse(
                NextWordPredictionPolicy.shouldShowPredictionsAfter(
                    NextWordPredictionPolicy.CommitSource.PREDICTION, enabled
                )
            )
        }
    }

    /**
     * Composing preview must be non-empty for any non-empty token list
     * (long composing input stays visible, backspace tail included) and
     * empty only for empty input. Property test over random token mixes.
     */
    @Test
    fun composingPreviewIsNonEmptyIffTokensNonEmpty() {
        val random = Random(20261229)
        val symbols = ZhuyinLayout.ALL_37_SYMBOLS.toList()
        for (preset in ZhuyinLayoutPreset.entries) {
            assertEquals("", ZhuyinEngine.formatSafeZhuyinPreview(emptyList(), preset))
            repeat(200) {
                val tokens = List(random.nextInt(1, 40)) {
                    when (random.nextInt(3)) {
                        0 -> InputToken.ExactSymbol(symbols.random(random))
                        1 -> InputToken.ToneAnchor(ZhuyinTone.entries.filter { it != ZhuyinTone.ANY }.random(random))
                        else -> InputToken.Digit("0123456789A".random(random))
                    }
                }
                val preview = ZhuyinEngine.formatSafeZhuyinPreview(tokens, preset)
                assertTrue(
                    "preview empty for ${tokens.size} tokens in ${preset.name}",
                    preview.isNotEmpty()
                )
                assertTrue(
                    "preview leaked a digit key code: $preview",
                    preview.none { it in '0'..'9' }
                )
            }
        }
    }

    /**
     * Candidate tier ordering invariant: order-tolerant (transposed)
     * candidates always sort below every correctly-ordered tier, so a
     * transposition can never steal the exact top spot by tier alone.
     */
    @Test
    fun orderTolerantTierSortsBelowAllCorrectTiers() {
        val priorities = MatchTier.entries.map { it.priority }
        assertEquals(priorities.sorted(), priorities)
        assertEquals(
            MatchTier.ORDER_TOLERANT.priority,
            priorities.max()
        )
    }
}
