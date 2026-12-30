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
     * Resolves which key should receive a tap at `(x, y)`:
     * 1. Finds the direct geometric hit key (if any).
     * 2. If [enabled] and [predictedNextKeyIds] is non-empty and the direct hit is NOT
     *    already a predicted key, checks whether `(x, y)` is within [biasMarginPx] (4dp)
     *    of any predicted key's edge; if so, picks the closest predicted key.
     *    Row 1 tone keys (`ˊ`, `ˇ`, `ˋ`, `˙`, `ˉ`) are NEVER expanded by adaptive hitbox
     *    so Row 2 consonants directly beneath them are never hijacked upward.
     * 3. Falls back to the direct hit (or nearest key within [biasMarginPx] if tapping a gap).
     */
    fun findKeyIdAt(
        keys: List<KeyBounds>,
        x: Float,
        y: Float,
        predictedNextKeyIds: Set<String>,
        biasMarginPx: Float,
        enabled: Boolean = true,
        keyOffsetsPx: Map<String, Pair<Float, Float>> = emptyMap()
    ): String? {
        if (keys.isEmpty()) return null
        val effectiveKeys = if (keyOffsetsPx.isEmpty()) {
            keys
        } else {
            keys.map { k ->
                val off = keyOffsetsPx[k.keyId]
                if (off == null || (off.first == 0f && off.second == 0f)) {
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
            }
        }
        val direct = effectiveKeys.firstOrNull { it.contains(x, y) }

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

        // Gap fallback: pick nearest key if within margin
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
