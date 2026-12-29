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
        if (preset.isBig20Layout) {
            return Big20ZhuyinLayout.ADJACENT_KEYS
        }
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
