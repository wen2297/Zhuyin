package com.zhuyin9grid.ime

/**
 * Standard 41-key Daqian (Gboard-style) full Zhuyin layout and spatial adjacent-key tables
 * for fat-finger typo correction on both 9-grid and 41-key keyboards.
 */
object FullZhuyinLayout {

    val ROW_1: List<String> = listOf("ㄅ", "ㄉ", "ˇ", "ˋ", "ㄓ", "ˊ", "˙", "ㄚ", "ㄞ", "ㄢ")
    val ROW_2: List<String> = listOf("ㄆ", "ㄊ", "ㄍ", "ㄐ", "ㄔ", "ㄗ", "ㄧ", "ㄛ", "ㄟ", "ㄣ")
    val ROW_3: List<String> = listOf("ㄇ", "ㄋ", "ㄎ", "ㄑ", "ㄕ", "ㄘ", "ㄨ", "ㄜ", "ㄠ", "ㄤ")
    val ROW_4: List<String> = listOf("ㄈ", "ㄌ", "ㄏ", "ㄒ", "ㄖ", "ㄙ", "ㄩ", "ㄝ", "ㄡ", "ㄥ")
    const val BOTTOM_ER: String = "ㄦ"

    val ALL_41_KEYS: List<Char> = buildList(41) {
        for (s in ROW_1) add(s[0])
        for (s in ROW_2) add(s[0])
        for (s in ROW_3) add(s[0])
        for (s in ROW_4) add(s[0])
        add(BOTTOM_ER[0])
    }

    val TONE_CHAR_TO_ENUM: Map<Char, ZhuyinTone> = mapOf(
        'ˊ' to ZhuyinTone.SECOND,
        'ˇ' to ZhuyinTone.THIRD,
        'ˋ' to ZhuyinTone.FOURTH,
        '˙' to ZhuyinTone.NEUTRAL
    )

    private val ROWS: List<List<String>> = listOf(ROW_1, ROW_2, ROW_3, ROW_4)

    /**
     * Orthogonal physical neighbors (up, down, left, right) on the 41-key Daqian keyboard.
     * Tone keys are excluded from phonetic neighbor replacement to keep substitution space clean.
     */
    val ADJACENT_SYMBOLS_41: Map<Char, List<Char>> = buildMap {
        for (r in ROWS.indices) {
            val row = ROWS[r]
            for (c in row.indices) {
                val ch = row[c][0]
                if (!ZhuyinLayout.isZhuyinSymbol(ch)) continue
                val neighbors = ArrayList<Char>(4)
                if (c > 0 && ZhuyinLayout.isZhuyinSymbol(row[c - 1][0])) neighbors.add(row[c - 1][0])
                if (c < row.lastIndex && ZhuyinLayout.isZhuyinSymbol(row[c + 1][0])) neighbors.add(row[c + 1][0])
                if (r > 0 && ZhuyinLayout.isZhuyinSymbol(ROWS[r - 1][c][0])) neighbors.add(ROWS[r - 1][c][0])
                if (r < ROWS.lastIndex && ZhuyinLayout.isZhuyinSymbol(ROWS[r + 1][c][0])) neighbors.add(ROWS[r + 1][c][0])
                // 'ㄥ' sits right above bottom 'ㄦ'
                if (ch == 'ㄥ') neighbors.add('ㄦ')
                put(ch, neighbors)
            }
        }
        put('ㄦ', listOf('ㄥ', 'ㄡ'))
    }

    /**
     * Returns orthogonal physical neighbors (up, down, left, right) on the 3×4 center grid
     * for any [ZhuyinLayoutPreset].
     */
    fun adjacentKeysFor9Grid(preset: ZhuyinLayoutPreset): Map<Char, List<Char>> {
        // Map each grid slot index (0..10) to its (row, col) coordinate on the 3x4 keypad
        val slotCoords = mapOf(
            0 to (0 to 0), 1 to (0 to 1), 2 to (0 to 2),
            3 to (1 to 0), 4 to (1 to 1), 5 to (1 to 2),
            6 to (2 to 0), 7 to (2 to 1), 8 to (2 to 2),
            9 to (3 to 0), 10 to (3 to 2)
        )
        val coordToKey = HashMap<Pair<Int, Int>, Char>()
        for ((idx, coord) in slotCoords) {
            val slot = preset.gridSlots.getOrNull(idx) ?: continue
            coordToKey[coord] = slot.keyCode
        }
        // For 10-group layouts where slot 9 is centered at row 3, col 1 (ㄧㄨㄩㄦ)
        val isEleven = preset.isElevenKeyLayout
        if (!isEleven) {
            coordToKey.remove(3 to 0)
            preset.gridSlots.getOrNull(9)?.let { coordToKey[3 to 1] = it.keyCode }
        }

        val deltas = listOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1)
        val result = LinkedHashMap<Char, List<Char>>()
        for ((coord, keyCode) in coordToKey) {
            val neighbors = ArrayList<Char>(4)
            for ((dr, dc) in deltas) {
                val nKey = coordToKey[(coord.first + dr) to (coord.second + dc)]
                if (nKey != null) neighbors.add(nKey)
            }
            // Also connect bottom-center slot 9 horizontally to bottom-left/right corners
            if (!isEleven && coord == (3 to 1)) {
                coordToKey[2 to 0]?.let { if (it !in neighbors) neighbors.add(it) }
                coordToKey[2 to 2]?.let { if (it !in neighbors) neighbors.add(it) }
            }
            if (!isEleven && (coord == (2 to 0) || coord == (2 to 2))) {
                coordToKey[3 to 1]?.let { if (it !in neighbors) neighbors.add(it) }
            }
            result[keyCode] = neighbors
        }
        return result
    }
}

/**
 * A candidate Bopomofo symbol with its spatial log-score penalty (0.0 for primary,
 * negative for a close border neighbor).
 */
data class WeightedSymbol(
    val symbol: Char,
    val spatialPenalty: Double
)

/**
 * A single 41-key Bopomofo keystroke carrying the primary tapped symbol and at most
 * one close border neighbor alternative when the tap lands outside the key's 55% core.
 */
data class SoftKeystroke(
    val primary: Char,
    val alternatives: List<WeightedSymbol> = listOf(WeightedSymbol(primary, 0.0))
) {
    init {
        require(alternatives.isNotEmpty() && alternatives[0].symbol == primary) {
            "SoftKeystroke alternatives must start with primary symbol $primary"
        }
    }

    val hasNeighborAlternative: Boolean
        get() = alternatives.size > 1
}

/**
 * Pure-JVM spatial soft-key resolver for 41-key full Zhuyin mode.
 *
 * Rules:
 * - Dead-center stability: if the calibrated tap (tx, ty) lands inside the inner 55%
 *   of the tapped key's width and height (|tx - cx| <= 0.275*w && |ty - cy| <= 0.275*h),
 *   or if [fuzzyCorrectionEnabled] is false, emit ONLY the primary symbol.
 * - Border tap: find the single closest same-row or adjacent-row Bopomofo symbol key
 *   (excluding tones and non-Bopomofo action keys) whose center is within
 *   hypot(w, h) * 0.95 of (tx, ty), and assign penalty = -(1.8 + 3.5 * ratio).
 */
object SpatialSoftKeyResolver {
    private const val CORE_HALF_FRACTION = 0.325f
    private const val MAX_NEIGHBOR_DIST_FACTOR = 0.95
    private const val ADJACENT_ROW_Y_FACTOR = 1.35f
    private const val PENALTY_BASE = 1.8
    private const val PENALTY_SLOPE = 3.2

    fun resolve(
        keys: List<KeyBounds>,
        tappedKey: KeyBounds,
        calibratedX: Float,
        calibratedY: Float,
        fuzzyCorrectionEnabled: Boolean
    ): SoftKeystroke {
        val primary = tappedKey.keyId.firstOrNull()
            ?: return SoftKeystroke('ㄅ')
        val primaryOnly = SoftKeystroke(primary, listOf(WeightedSymbol(primary, 0.0)))
        if (!fuzzyCorrectionEnabled || !ZhuyinLayout.isZhuyinSymbol(primary)) {
            return primaryOnly
        }

        val w = tappedKey.right - tappedKey.left
        val h = tappedKey.bottom - tappedKey.top
        if (w <= 0f || h <= 0f) return primaryOnly
        val cx = (tappedKey.left + tappedKey.right) * 0.5f
        val cy = (tappedKey.top + tappedKey.bottom) * 0.5f

        // Dead-center stability rule: inner 65% core emits primary only.
        if (kotlin.math.abs(calibratedX - cx) <= w * CORE_HALF_FRACTION &&
            kotlin.math.abs(calibratedY - cy) <= h * CORE_HALF_FRACTION
        ) {
            return primaryOnly
        }

        val maxNeighborDist = kotlin.math.hypot(w.toDouble(), h.toDouble()) * MAX_NEIGHBOR_DIST_FACTOR
        val maxRowDeltaY = h * ADJACENT_ROW_Y_FACTOR

        var bestSymbol: Char? = null
        var bestDist = Double.MAX_VALUE
        for (candidate in keys) {
            if (candidate.keyId == tappedKey.keyId) continue
            if (candidate.keyId.length != 1) continue
            val sym = candidate.keyId[0]
            if (!ZhuyinLayout.isZhuyinSymbol(sym)) continue

            val ncx = (candidate.left + candidate.right) * 0.5f
            val ncy = (candidate.top + candidate.bottom) * 0.5f
            if (kotlin.math.abs(ncy - cy) > maxRowDeltaY) continue

            val dist = kotlin.math.hypot((calibratedX - ncx).toDouble(), (calibratedY - ncy).toDouble())
            if (dist <= maxNeighborDist && dist < bestDist) {
                bestDist = dist
                bestSymbol = sym
            }
        }

        if (bestSymbol == null) return primaryOnly

        val distPrimary = kotlin.math.hypot((calibratedX - cx).toDouble(), (calibratedY - cy).toDouble())
        val ratio = ((bestDist - distPrimary) / maxOf(w.toDouble(), 1.0)).coerceIn(0.0, 1.0)
        val penalty = -(PENALTY_BASE + PENALTY_SLOPE * ratio)
        return SoftKeystroke(
            primary = primary,
            alternatives = listOf(
                WeightedSymbol(primary, 0.0),
                WeightedSymbol(bestSymbol, penalty)
            )
        )
    }
}
