package com.zhuyin9grid.ime

/**
 * 21-key big-thumb Zhuyin layout (7×4 main grid: 21 phonetic keys, consonant on top /
 * vowel below, + backspace, 4 tone keys and direct ，/。 punctuation keys).
 * All 21 initials are primary (upper) symbols and all 16 finals/medials are secondary
 * (lower) symbols; all 37 Zhuyin symbols appear exactly once. Internal name stays
 * Big20ZhuyinLayout so saved preferences do not break.
 *
 * Grid layout:
 * - Row 1: ㄅㄚ | ㄉㄞ | ㄍㄢ | ㄐㄧ | ㄓㄦ | ㄗ   | ⌫
 * - Row 2: ㄆㄛ | ㄊㄟ | ㄎㄣ | ㄑㄨ | ㄔ   | ㄘ   | ˊ
 * - Row 3: ㄇㄜ | ㄋㄠ | ㄏㄤ | ㄒㄩ | ㄕ   | ㄙ   | ˇ
 * - Row 4: ㄈㄝ | ㄌㄡ | ，   | 。   | ㄖㄥ | ˙   | ˋ
 * - Row 5: ?123 | 中/英 | 一聲 / 空白 (extra wide) | ↵
 */
object Big20ZhuyinLayout {

    data class KeyCell(
        val keyCode: Char,
        val symbols: String,
        val tone: ZhuyinTone? = null,
        val isBackspace: Boolean = false,
        val punctuation: String? = null
    ) {
        val isToneKey: Boolean get() = tone != null
        val isPunctuationKey: Boolean get() = punctuation != null
        val primarySymbol: Char get() = symbols[0]
        val secondarySymbol: Char? get() = if (symbols.length >= 2) symbols[1] else null
    }

    val ROW_1: List<KeyCell> = listOf(
        KeyCell('0', "ㄅㄚ"),
        KeyCell('1', "ㄉㄞ"),
        KeyCell('2', "ㄍㄢ"),
        KeyCell('3', "ㄐㄧ"),
        KeyCell('4', "ㄓㄦ"),
        KeyCell('5', "ㄗ"),
        KeyCell('⌫', "⌫", isBackspace = true)
    )

    val ROW_2: List<KeyCell> = listOf(
        KeyCell('6', "ㄆㄛ"),
        KeyCell('7', "ㄊㄟ"),
        KeyCell('8', "ㄎㄣ"),
        KeyCell('9', "ㄑㄨ"),
        KeyCell('A', "ㄔ"),
        KeyCell('B', "ㄘ"),
        KeyCell('ˊ', "ˊ", ZhuyinTone.SECOND)
    )

    val ROW_3: List<KeyCell> = listOf(
        KeyCell('C', "ㄇㄜ"),
        KeyCell('D', "ㄋㄠ"),
        KeyCell('E', "ㄏㄤ"),
        KeyCell('F', "ㄒㄩ"),
        KeyCell('G', "ㄕ"),
        KeyCell('H', "ㄙ"),
        KeyCell('ˇ', "ˇ", ZhuyinTone.THIRD)
    )

    val ROW_4: List<KeyCell> = listOf(
        KeyCell('I', "ㄈㄝ"),
        KeyCell('J', "ㄌㄡ"),
        KeyCell('，', "，", punctuation = "，"),
        KeyCell('。', "。", punctuation = "。"),
        KeyCell('K', "ㄖㄥ"),
        KeyCell('˙', "˙", ZhuyinTone.NEUTRAL),
        KeyCell('ˋ', "ˋ", ZhuyinTone.FOURTH)
    )

    val ROWS: List<List<KeyCell>> = listOf(ROW_1, ROW_2, ROW_3, ROW_4)

    val ALL_PHONETIC_SLOTS: List<KeySlotSpec> = buildList(21) {
        for (row in ROWS) {
            for (cell in row) {
                if (!cell.isToneKey && !cell.isBackspace && !cell.isPunctuationKey) {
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
     * Orthogonal physical neighbors on the 7×4 grid (phonetic keys only; backspace,
     * tone and punctuation cells are skipped) for fat-finger typo correction.
     */
    val ADJACENT_KEYS: Map<Char, List<Char>> = buildMap(21) {
        val deltas = listOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1)
        fun phoneticAt(r: Int, c: Int): KeyCell? =
            ROWS.getOrNull(r)?.getOrNull(c)?.takeIf {
                !it.isToneKey && !it.isBackspace && !it.isPunctuationKey
            }
        for (r in ROWS.indices) {
            for (c in ROWS[r].indices) {
                val cell = phoneticAt(r, c) ?: continue
                val neighbors = ArrayList<Char>(4)
                for ((dr, dc) in deltas) {
                    phoneticAt(r + dr, c + dc)?.let { neighbors.add(it.keyCode) }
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
