package com.zhuyin9grid.ime

/**
 * Defines all 5 supported 9-grid Zhuyin keypad groupings (4 low-collision mixed
 * initial/final layouts inspired by SwiftKey / HTC / TouchPal / Samsung / 0c,
 * plus the traditional 10-group layout).
 *
 * Every preset covers all 37 standard Taiwan Zhuyin symbols with zero duplicates
 * and zero omissions.
 */
data class KeySlotSpec(
    val keyCode: Char,
    val symbols: String
)

enum class ZhuyinLayoutPreset(
    val prefValue: String,
    val displayName: String,
    val subtitle: String,
    /**
     * Ordered 11-slot grid for the center 3×4 matrix (excluding row-4 center Space key):
     * - Indices 0..2: Row 1 (left, mid, right)
     * - Indices 3..5: Row 2 (left, mid, right)
     * - Indices 6..8: Row 3 (left, mid, right)
     * - Index 9:      Row 4 left
     * - Index 10:     Row 4 right (null for 10-group layouts where slot 10 is an emoji/more key)
     */
    val gridSlots: List<KeySlotSpec?>
) {
    ULTRA_LOW_COLLISION_11(
        prefValue = "ultra_low_collision_11",
        displayName = "極致低撞音 11 組",
        subtitle = "數學最佳化聲韻混編 · 單音節最大同碼撞音 ≤ 3",
        gridSlots = listOf(
            KeySlotSpec('0', "ㄅㄘㄡ"),
            KeySlotSpec('1', "ㄍㄊㄢ"),
            KeySlotSpec('2', "ㄓㄐㄛㄜ"),
            KeySlotSpec('3', "ㄆㄗㄠ"),
            KeySlotSpec('4', "ㄎㄨㄝ"),
            KeySlotSpec('5', "ㄔㄌㄞㄦ"),
            KeySlotSpec('6', "ㄇㄙㄤ"),
            KeySlotSpec('7', "ㄏㄑㄧㄟ"),
            KeySlotSpec('8', "ㄕㄒㄩㄚ"),
            KeySlotSpec('9', "ㄈㄉㄣ"),
            KeySlotSpec('A', "ㄖㄋㄥ")
        )
    ),
    SAMSUNG_10(
        prefValue = "samsung_10",
        displayName = "三星式改良（10 組）",
        subtitle = "聲韻混編 10 鍵 · 右下為表情功能鍵",
        gridSlots = listOf(
            KeySlotSpec('0', "ㄅㄉㄚ"),
            KeySlotSpec('1', "ㄍㄐㄞㄛ"),
            KeySlotSpec('2', "ㄓㄗㄢㄦ"),
            KeySlotSpec('3', "ㄆㄊㄧ"),
            KeySlotSpec('4', "ㄎㄑㄟㄨ"),
            KeySlotSpec('5', "ㄔㄘㄣ"),
            KeySlotSpec('6', "ㄇㄋㄜㄝ"),
            KeySlotSpec('7', "ㄏㄒㄠㄩ"),
            KeySlotSpec('8', "ㄕㄙㄤㄥ"),
            KeySlotSpec('9', "ㄈㄌㄡㄖ"),
            null
        )
    ),
    HTC_TOUCHPAL_11(
        prefValue = "htc_touchpal_11",
        displayName = "HTC / 觸寶 11 組（預設）",
        subtitle = "經典 11 鍵低撞音聲韻混編 · 預設排列",
        gridSlots = listOf(
            KeySlotSpec('0', "ㄅㄉㄚ"),
            KeySlotSpec('1', "ㄍㄐㄞ"),
            KeySlotSpec('2', "ㄓㄗㄢㄦ"),
            KeySlotSpec('3', "ㄆㄊㄛ"),
            KeySlotSpec('4', "ㄎㄑㄟ"),
            KeySlotSpec('5', "ㄔㄘㄣㄧ"),
            KeySlotSpec('6', "ㄇㄋㄜ"),
            KeySlotSpec('7', "ㄏㄒㄠㄡ"),
            KeySlotSpec('8', "ㄕㄙㄤㄨ"),
            KeySlotSpec('9', "ㄈㄌㄝ"),
            KeySlotSpec('A', "ㄖㄥㄩ")
        )
    ),
    IMPROVED_11_LIGHT(
        prefValue = "improved_11_light",
        displayName = "11 組改良・輕度",
        subtitle = "對調 ㄟ/ㄠ 降低常見韻母重碼率",
        gridSlots = listOf(
            KeySlotSpec('0', "ㄅㄉㄚ"),
            KeySlotSpec('1', "ㄍㄐㄞ"),
            KeySlotSpec('2', "ㄓㄗㄢㄦ"),
            KeySlotSpec('3', "ㄆㄊㄛ"),
            KeySlotSpec('4', "ㄎㄑㄠ"),
            KeySlotSpec('5', "ㄔㄘㄣㄧ"),
            KeySlotSpec('6', "ㄇㄋㄜ"),
            KeySlotSpec('7', "ㄏㄒㄟㄡ"),
            KeySlotSpec('8', "ㄕㄙㄤㄨ"),
            KeySlotSpec('9', "ㄈㄌㄝ"),
            KeySlotSpec('A', "ㄖㄥㄩ")
        )
    ),
    IMPROVED_11_MEDIUM(
        prefValue = "improved_11_medium",
        displayName = "11 組改良・中度",
        subtitle = "進一步分散 ㄆ/ㄨ 兼顧聲母與介音均衡",
        gridSlots = listOf(
            KeySlotSpec('0', "ㄅㄉㄚ"),
            KeySlotSpec('1', "ㄍㄐㄞ"),
            KeySlotSpec('2', "ㄓㄗㄢㄦ"),
            KeySlotSpec('3', "ㄨㄊㄛ"),
            KeySlotSpec('4', "ㄎㄑㄠ"),
            KeySlotSpec('5', "ㄔㄘㄣㄧ"),
            KeySlotSpec('6', "ㄇㄋㄜ"),
            KeySlotSpec('7', "ㄏㄒㄟㄡ"),
            KeySlotSpec('8', "ㄕㄙㄤㄆ"),
            KeySlotSpec('9', "ㄈㄌㄝ"),
            KeySlotSpec('A', "ㄖㄥㄩ")
        )
    ),
    TRADITIONAL_10(
        prefValue = "traditional_10",
        displayName = "標準九宮格（傳統 10 組）",
        subtitle = "ㄅㄆㄇㄈ 順序九宮格 · 底部居中 ㄧㄨㄩㄦ",
        gridSlots = listOf(
            KeySlotSpec('1', "ㄅㄆㄇㄈ"),
            KeySlotSpec('2', "ㄉㄊㄋㄌ"),
            KeySlotSpec('3', "ㄍㄎㄏ"),
            KeySlotSpec('4', "ㄐㄑㄒ"),
            KeySlotSpec('5', "ㄓㄔㄕㄖ"),
            KeySlotSpec('6', "ㄗㄘㄙ"),
            KeySlotSpec('7', "ㄚㄛㄜㄝ"),
            KeySlotSpec('8', "ㄞㄟㄠㄡ"),
            KeySlotSpec('9', "ㄢㄣㄤㄥ"),
            KeySlotSpec('0', "ㄧㄨㄩㄦ"),
            null
        )
    ),
    BIG_20_INTUITIVE(
        prefValue = "big_20_intuitive",
        displayName = "21 鍵直覺大鍵盤（粗拇指推薦）",
        subtitle = "7×4 聲母上・韻母下 · 零撞音率 98.6% · 上滑精準出第二符",
        gridSlots = Big20ZhuyinLayout.ALL_PHONETIC_SLOTS
    );

    val isElevenKeyLayout: Boolean
        get() = gridSlots.size == 11 && gridSlots.getOrNull(10) != null

    val isBig20Layout: Boolean
        get() = this == BIG_20_INTUITIVE

    val keyToSymbols: Map<Char, String> = linkedMapOf<Char, String>().apply {
        for (slot in gridSlots) {
            if (slot != null) put(slot.keyCode, slot.symbols)
        }
    }

    val symbolToKey: Map<Char, Char> = buildMap {
        for ((keyCode, symbols) in keyToSymbols) {
            for (symbol in symbols) {
                put(symbol, keyCode)
            }
        }
    }

    fun encodeZhuyin(zhuyin: String): String {
        val sb = StringBuilder(zhuyin.length)
        for (ch in zhuyin) {
            val code = symbolToKey[ch]
            if (code != null) {
                sb.append(code)
            }
        }
        return sb.toString()
    }

    fun symbolForFlick(keyCode: Char, direction: ZhuyinLayout.FlickDirection): Char? {
        val symbols = keyToSymbols[keyCode] ?: return null
        if (symbols.isEmpty()) return null
        val index = direction.symbolIndex.coerceAtMost(symbols.lastIndex)
        return symbols[index]
    }

    companion object {
        val DEFAULT: ZhuyinLayoutPreset = HTC_TOUCHPAL_11

        val NINE_GRID_PRESETS: List<ZhuyinLayoutPreset> = listOf(
            ULTRA_LOW_COLLISION_11,
            SAMSUNG_10,
            HTC_TOUCHPAL_11,
            IMPROVED_11_LIGHT,
            IMPROVED_11_MEDIUM,
            TRADITIONAL_10
        )

        fun formatKeyCapLabel(symbols: String, style: KeyCapStyle, forceSingleLine: Boolean = false): String {
            if (forceSingleLine || style == KeyCapStyle.SINGLE_LINE || symbols.length <= 2) {
                return symbols.toCharArray().joinToString(" ")
            }
            return when (symbols.length) {
                3 -> "${symbols[0]} ${symbols[1]}\n${symbols[2]}"
                else -> "${symbols[0]} ${symbols[1]}\n${symbols[2]} ${symbols[3]}"
            }
        }

        fun fromPrefValue(value: String?): ZhuyinLayoutPreset =
            entries.firstOrNull { it.prefValue == value } ?: DEFAULT

        fun keyCodeToBranchIndex(code: Char): Int = when (code) {
            in '0'..'9' -> code - '0'
            in 'A'..'K' -> 10 + (code - 'A')
            in 'a'..'k' -> 10 + (code - 'a')
            else -> -1
        }

        fun isValidKeyCode(code: Char): Boolean = keyCodeToBranchIndex(code) in 0 until 21
    }
}
