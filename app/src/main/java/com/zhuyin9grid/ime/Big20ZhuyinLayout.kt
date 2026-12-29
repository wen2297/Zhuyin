package com.zhuyin9grid.ime

/**
 * Intuitive 20-key big-thumb Zhuyin layout (6×4 main grid: 20 phonetic keys + 4 tone keys).
 * Keycap width is ~1.67× wider than the 41-key Daqian keyboard while covering all 37 Zhuyin
 * symbols with zero duplicates and zero omissions.
 *
 * Grid layout:
 * - Row 1: ㄅㄚ | ㄉㄞ | ㄍㄐ | ㄓㄧ | ㄗㄢ | ⌫
 * - Row 2: ㄆㄛ | ㄊㄟ | ㄎㄑ | ㄔㄨ | ㄘㄣ | ˊ
 * - Row 3: ㄇㄜ | ㄋㄠ | ㄏㄒ | ㄕㄩ | ㄙㄤ | ˇ
 * - Row 4: ㄈㄝ | ㄌㄡ | ㄦ   | ㄖ   | ㄥ   | ˋ
 * - Row 5: ?123 | 。， | 中/英 | 一聲 / 空白 | ˙ | ↵
 */
object Big20ZhuyinLayout {

    data class KeyCell(
        val keyCode: Char,
        val symbols: String,
        val tone: ZhuyinTone? = null,
        val isBackspace: Boolean = false
    ) {
        val isToneKey: Boolean get() = tone != null
        val primarySymbol: Char get() = symbols[0]
        val secondarySymbol: Char? get() = if (symbols.length >= 2) symbols[1] else null
    }

    val ROW_1: List<KeyCell> = listOf(
        KeyCell('0', "ㄅㄚ"),
        KeyCell('1', "ㄉㄞ"),
        KeyCell('2', "ㄍㄐ"),
        KeyCell('3', "ㄓㄧ"),
        KeyCell('4', "ㄗㄢ"),
        KeyCell('⌫', "⌫", isBackspace = true)
    )

    val ROW_2: List<KeyCell> = listOf(
        KeyCell('5', "ㄆㄛ"),
        KeyCell('6', "ㄊㄟ"),
        KeyCell('7', "ㄎㄑ"),
        KeyCell('8', "ㄔㄨ"),
        KeyCell('9', "ㄘㄣ"),
        KeyCell('ˊ', "ˊ", ZhuyinTone.SECOND)
    )

    val ROW_3: List<KeyCell> = listOf(
        KeyCell('A', "ㄇㄜ"),
        KeyCell('B', "ㄋㄠ"),
        KeyCell('C', "ㄏㄒ"),
        KeyCell('D', "ㄕㄩ"),
        KeyCell('E', "ㄙㄤ"),
        KeyCell('ˇ', "ˇ", ZhuyinTone.THIRD)
    )

    val ROW_4: List<KeyCell> = listOf(
        KeyCell('F', "ㄈㄝ"),
        KeyCell('G', "ㄌㄡ"),
        KeyCell('H', "ㄦ"),
        KeyCell('I', "ㄖ"),
        KeyCell('J', "ㄥ"),
        KeyCell('ˋ', "ˋ", ZhuyinTone.FOURTH)
    )

    /** Neutral tone lives in Row 5 Col 5 (between Space and Enter), built by the service bottom row. */
    val NEUTRAL_TONE_CELL: KeyCell = KeyCell('˙', "˙", ZhuyinTone.NEUTRAL)

    val ROWS: List<List<KeyCell>> = listOf(ROW_1, ROW_2, ROW_3, ROW_4)

    val ALL_PHONETIC_SLOTS: List<KeySlotSpec> = buildList(20) {
        for (row in ROWS) {
            for (cell in row) {
                if (!cell.isToneKey && !cell.isBackspace) {
                    add(KeySlotSpec(cell.keyCode, cell.symbols))
                }
            }
        }
    }

    val KEY_TO_SYMBOLS: Map<Char, String> = linkedMapOf<Char, String>().apply {
        for (slot in ALL_PHONETIC_SLOTS) {
            put(slot.keyCode, slot.symbols)
        }
    }

    val SYMBOL_TO_KEY: Map<Char, Char> = buildMap(37) {
        for (slot in ALL_PHONETIC_SLOTS) {
            for (ch in slot.symbols) {
                put(ch, slot.keyCode)
            }
        }
    }

    /**
     * Orthogonal physical neighbors (up, down, left, right) on the 5×4 phonetic matrix
     * (excluding column 5 tone keys) for fat-finger typo correction.
     */
    val ADJACENT_KEYS: Map<Char, List<Char>> = buildMap(20) {
        val deltas = listOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1)
        for (r in ROWS.indices) {
            for (c in 0 until 5) {
                val cell = ROWS[r][c]
                val neighbors = ArrayList<Char>(4)
                for ((dr, dc) in deltas) {
                    val nr = r + dr
                    val nc = c + dc
                    if (nr in ROWS.indices && nc in 0 until 5) {
                        neighbors.add(ROWS[nr][nc].keyCode)
                    }
                }
                put(cell.keyCode, neighbors)
            }
        }
    }

    fun keyCodeForSymbol(symbol: Char): Char? = SYMBOL_TO_KEY[symbol]

    fun encodeZhuyin(zhuyin: String): String {
        val sb = StringBuilder(zhuyin.length)
        for (ch in zhuyin) {
            val code = SYMBOL_TO_KEY[ch]
            if (code != null) sb.append(code)
        }
        return sb.toString()
    }

    fun secondarySymbolForKey(keyCode: Char): Char? {
        val syms = KEY_TO_SYMBOLS[keyCode] ?: return null
        return if (syms.length >= 2) syms[1] else null
    }
}
