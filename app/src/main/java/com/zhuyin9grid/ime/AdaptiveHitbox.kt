package com.zhuyin9grid.ime

/**
 * Pure-JVM rectangle and adaptive hitbox resolver shared by [KeyboardCanvasView] and unit tests.
 * Keeps visual keycaps unchanged while expanding invisible hit margins by [marginPx] (4dp)
 * toward keys in [predictedNextKeyIds] when the user taps near a boundary.
 */
data class KeyBounds(
    val keyId: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    fun contains(x: Float, y: Float): Boolean =
        x >= left && x <= right && y >= top && y <= bottom

    fun insetBy(insetFraction: Float): KeyBounds {
        val f = insetFraction.coerceIn(0f, 0.25f)
        if (f <= 0f) return this
        val dx = (right - left) * f
        val dy = (bottom - top) * f
        return KeyBounds(
            keyId = keyId,
            left = left + dx,
            top = top + dy,
            right = right - dx,
            bottom = bottom - dy
        )
    }

    fun containsInset(x: Float, y: Float, insetFraction: Float): Boolean =
        insetBy(insetFraction).contains(x, y)

    fun distanceToEdge(x: Float, y: Float): Float {
        val dx = when {
            x < left -> left - x
            x > right -> x - right
            else -> 0f
        }
        val dy = when {
            y < top -> top - y
            y > bottom -> y - bottom
            else -> 0f
        }
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }
}

object AdaptiveHitbox {

    private val TONE_KEY_IDS = setOf("ˊ", "ˇ", "ˋ", "˙", "ˉ")

    /**
     * Checks whether a local view touch `(x, y)` lies inside the invisible
     * inner hitbox obtained by shrinking all 4 edges by [insetFraction] (0..0.20).
     * Used by 9-grid XML key views so keycaps stay 100% full visual size while
     * outer border grazes do not mis-trigger adjacent keys.
     */
    fun isInsideViewInset(
        x: Float,
        y: Float,
        width: Int,
        height: Int,
        insetFraction: Float
    ): Boolean {
        val f = insetFraction.coerceIn(0f, 0.20f)
        if (f <= 0f || width <= 0 || height <= 0) return true
        val dx = width * f
        val dy = height * f
        return x >= dx && x <= width - dx && y >= dy && y <= height - dy
    }

    /**
     * Resolves which key should receive a tap at `(x, y)`:
     * 1. Shifts each key by its calibrated personal [keyOffsetsPx] (`TouchOffsetCalibrator`).
     * 2. Shrinks each effective hitbox inward on all 4 sides by [insetFraction] (default 0f,
     *    typically 0.05f for 5% thick-thumb dead-band protection) WITHOUT shrinking visual keycaps.
     *    When [insetFraction] > 0f, edge grazes landing inside the invisible outer dead-band
     *    return `null` so neighboring keys are not accidentally fired.
     * 3. If [enabled] and [predictedNextKeyIds] is non-empty and the direct hit is NOT
     *    already a predicted key, checks whether `(x, y)` is within [biasMarginPx] (4dp)
     *    of any predicted key's effective edge; if so, picks the closest predicted key.
     *    Row 1 tone keys (`ˊ`, `ˇ`, `ˋ`, `˙`, `ˉ`) are NEVER expanded by adaptive hitbox
     *    so Row 2 consonants directly beneath them are never hijacked upward.
     * 4. Falls back to the direct hit (or nearest key within [biasMarginPx] only when
     *    [insetFraction] == 0f).
     */
    fun findKeyIdAt(
        keys: List<KeyBounds>,
        x: Float,
        y: Float,
        predictedNextKeyIds: Set<String>,
        biasMarginPx: Float,
        enabled: Boolean = true,
        keyOffsetsPx: Map<String, Pair<Float, Float>> = emptyMap(),
        insetFraction: Float = 0f
    ): String? {
        if (keys.isEmpty()) return null
        val clampedInset = insetFraction.coerceIn(0f, 0.20f)
        val effectiveKeys = if (keyOffsetsPx.isEmpty() && clampedInset <= 0f) {
            keys
        } else {
            keys.map { k ->
                val off = keyOffsetsPx[k.keyId]
                val shifted = if (off == null || (off.first == 0f && off.second == 0f)) {
                    k
                } else {
                    KeyBounds(
                        k.keyId,
                        k.left + off.first,
                        k.top + off.second,
                        k.right + off.first,
                        k.bottom + off.second
                    )
                }
                if (clampedInset > 0f) shifted.insetBy(clampedInset) else shifted
            }
        }
        val direct = effectiveKeys.firstOrNull { it.contains(x, y) }

        // Invisible inset dead zone: when inset > 0 and tap lands strictly outside
        // every key's inner core (edge graze / inter-key border), do not misfire a neighbor.
        if (clampedInset > 0f && direct == null) {
            return null
        }

        if (enabled && predictedNextKeyIds.isNotEmpty() && biasMarginPx > 0f) {
            if (direct == null || direct.keyId !in predictedNextKeyIds) {
                var bestPredictedId: String? = null
                var bestDist = biasMarginPx + 0.001f
                for (key in effectiveKeys) {
                    if (key.keyId in TONE_KEY_IDS) continue
                    if (key.keyId !in predictedNextKeyIds) continue
                    val dist = key.distanceToEdge(x, y)
                    if (dist <= bestDist) {
                        bestDist = dist
                        bestPredictedId = key.keyId
                    }
                }
                if (bestPredictedId != null) {
                    return bestPredictedId
                }
            }
        }

        if (direct != null) return direct.keyId

        // Gap fallback (active only when inset == 0): pick nearest key if within margin
        var nearestId: String? = null
        var nearestDist = Float.MAX_VALUE
        for (key in effectiveKeys) {
            val dist = key.distanceToEdge(x, y)
            if (dist < nearestDist) {
                nearestDist = dist
                nearestId = key.keyId
            }
        }
        return if (nearestDist <= biasMarginPx) nearestId else null
    }
}
