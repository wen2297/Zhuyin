package com.zhuyin9grid.ime

/**
 * Canonical table of all 416 valid toneless Mandarin Zhuyin syllables used in Taiwan.
 * Used to filter illegal Zhuyin combinations during dictionary loading and decoding.
 */
object ValidSyllables {

    val ALL: Set<String> = setOf(
        // ㄅ
        "ㄅㄚ", "ㄅㄛ", "ㄅㄞ", "ㄅㄟ", "ㄅㄠ", "ㄅㄢ", "ㄅㄣ", "ㄅㄤ", "ㄅㄥ",
        "ㄅㄧ", "ㄅㄧㄝ", "ㄅㄧㄠ", "ㄅㄧㄢ", "ㄅㄧㄣ", "ㄅㄧㄥ", "ㄅㄨ",
        // ㄆ
        "ㄆㄚ", "ㄆㄛ", "ㄆㄞ", "ㄆㄟ", "ㄆㄠ", "ㄆㄡ", "ㄆㄢ", "ㄆㄣ", "ㄆㄤ", "ㄆㄥ",
        "ㄆㄧ", "ㄆㄧㄝ", "ㄆㄧㄠ", "ㄆㄧㄢ", "ㄆㄧㄣ", "ㄆㄧㄥ", "ㄆㄨ",
        // ㄇ
        "ㄇㄚ", "ㄇㄛ", "ㄇㄜ", "ㄇㄞ", "ㄇㄟ", "ㄇㄠ", "ㄇㄡ", "ㄇㄢ", "ㄇㄣ", "ㄇㄤ", "ㄇㄥ",
        "ㄇㄧ", "ㄇㄧㄝ", "ㄇㄧㄠ", "ㄇㄧㄡ", "ㄇㄧㄢ", "ㄇㄧㄣ", "ㄇㄧㄥ", "ㄇㄨ",
        // ㄈ
        "ㄈㄚ", "ㄈㄛ", "ㄈㄟ", "ㄈㄡ", "ㄈㄢ", "ㄈㄣ", "ㄈㄤ", "ㄈㄥ", "ㄈㄧㄠ", "ㄈㄨ", "ㄈㄨㄥ",
        // ㄉ
        "ㄉㄚ", "ㄉㄜ", "ㄉㄞ", "ㄉㄟ", "ㄉㄠ", "ㄉㄡ", "ㄉㄢ", "ㄉㄣ", "ㄉㄤ", "ㄉㄥ",
        "ㄉㄧ", "ㄉㄧㄝ", "ㄉㄧㄠ", "ㄉㄧㄡ", "ㄉㄧㄢ", "ㄉㄧㄥ",
        "ㄉㄨ", "ㄉㄨㄛ", "ㄉㄨㄟ", "ㄉㄨㄢ", "ㄉㄨㄣ", "ㄉㄨㄥ",
        // ㄊ
        "ㄊㄚ", "ㄊㄜ", "ㄊㄞ", "ㄊㄠ", "ㄊㄡ", "ㄊㄢ", "ㄊㄤ", "ㄊㄥ",
        "ㄊㄧ", "ㄊㄧㄝ", "ㄊㄧㄠ", "ㄊㄧㄢ", "ㄊㄧㄥ",
        "ㄊㄨ", "ㄊㄨㄛ", "ㄊㄨㄟ", "ㄊㄨㄢ", "ㄊㄨㄣ", "ㄊㄨㄥ",
        // ㄋ
        "ㄋㄚ", "ㄋㄜ", "ㄋㄞ", "ㄋㄟ", "ㄋㄠ", "ㄋㄡ", "ㄋㄢ", "ㄋㄣ", "ㄋㄤ", "ㄋㄥ",
        "ㄋㄧ", "ㄋㄧㄚ", "ㄋㄧㄝ", "ㄋㄧㄠ", "ㄋㄧㄡ", "ㄋㄧㄢ", "ㄋㄧㄣ", "ㄋㄧㄤ", "ㄋㄧㄥ",
        "ㄋㄨ", "ㄋㄨㄛ", "ㄋㄨㄢ", "ㄋㄨㄣ", "ㄋㄨㄥ", "ㄋㄩ", "ㄋㄩㄝ",
        // ㄌ
        "ㄌㄚ", "ㄌㄛ", "ㄌㄜ", "ㄌㄞ", "ㄌㄟ", "ㄌㄠ", "ㄌㄡ", "ㄌㄢ", "ㄌㄤ", "ㄌㄥ",
        "ㄌㄧ", "ㄌㄧㄚ", "ㄌㄧㄝ", "ㄌㄧㄠ", "ㄌㄧㄡ", "ㄌㄧㄢ", "ㄌㄧㄣ", "ㄌㄧㄤ", "ㄌㄧㄥ",
        "ㄌㄨ", "ㄌㄨㄛ", "ㄌㄨㄢ", "ㄌㄨㄣ", "ㄌㄨㄥ", "ㄌㄩ", "ㄌㄩㄝ", "ㄌㄩㄢ",
        // ㄍ
        "ㄍㄚ", "ㄍㄜ", "ㄍㄞ", "ㄍㄟ", "ㄍㄠ", "ㄍㄡ", "ㄍㄢ", "ㄍㄣ", "ㄍㄤ", "ㄍㄥ",
        "ㄍㄨ", "ㄍㄨㄚ", "ㄍㄨㄛ", "ㄍㄨㄞ", "ㄍㄨㄟ", "ㄍㄨㄢ", "ㄍㄨㄣ", "ㄍㄨㄤ", "ㄍㄨㄥ",
        // ㄎ
        "ㄎㄚ", "ㄎㄜ", "ㄎㄞ", "ㄎㄠ", "ㄎㄡ", "ㄎㄢ", "ㄎㄣ", "ㄎㄤ", "ㄎㄥ",
        "ㄎㄨ", "ㄎㄨㄚ", "ㄎㄨㄛ", "ㄎㄨㄞ", "ㄎㄨㄟ", "ㄎㄨㄢ", "ㄎㄨㄣ", "ㄎㄨㄤ", "ㄎㄨㄥ",
        // ㄏ
        "ㄏㄚ", "ㄏㄜ", "ㄏㄞ", "ㄏㄟ", "ㄏㄠ", "ㄏㄡ", "ㄏㄢ", "ㄏㄣ", "ㄏㄤ", "ㄏㄥ",
        "ㄏㄨ", "ㄏㄨㄚ", "ㄏㄨㄛ", "ㄏㄨㄞ", "ㄏㄨㄟ", "ㄏㄨㄢ", "ㄏㄨㄣ", "ㄏㄨㄤ", "ㄏㄨㄥ",
        // ㄐ
        "ㄐㄧ", "ㄐㄧㄚ", "ㄐㄧㄝ", "ㄐㄧㄠ", "ㄐㄧㄡ", "ㄐㄧㄢ", "ㄐㄧㄣ", "ㄐㄧㄤ", "ㄐㄧㄥ",
        "ㄐㄩ", "ㄐㄩㄝ", "ㄐㄩㄢ", "ㄐㄩㄣ", "ㄐㄩㄥ",
        // ㄑ
        "ㄑ", "ㄑㄧ", "ㄑㄧㄚ", "ㄑㄧㄝ", "ㄑㄧㄠ", "ㄑㄧㄡ", "ㄑㄧㄢ", "ㄑㄧㄣ", "ㄑㄧㄤ", "ㄑㄧㄥ",
        "ㄑㄩ", "ㄑㄩㄝ", "ㄑㄩㄢ", "ㄑㄩㄣ", "ㄑㄩㄥ",
        // ㄒ
        "ㄒㄧ", "ㄒㄧㄚ", "ㄒㄧㄝ", "ㄒㄧㄠ", "ㄒㄧㄡ", "ㄒㄧㄢ", "ㄒㄧㄣ", "ㄒㄧㄤ", "ㄒㄧㄥ",
        "ㄒㄩ", "ㄒㄩㄝ", "ㄒㄩㄢ", "ㄒㄩㄣ", "ㄒㄩㄥ",
        // ㄓ
        "ㄓ", "ㄓㄚ", "ㄓㄜ", "ㄓㄞ", "ㄓㄟ", "ㄓㄠ", "ㄓㄡ", "ㄓㄢ", "ㄓㄣ", "ㄓㄤ", "ㄓㄥ",
        "ㄓㄨ", "ㄓㄨㄚ", "ㄓㄨㄛ", "ㄓㄨㄞ", "ㄓㄨㄟ", "ㄓㄨㄢ", "ㄓㄨㄣ", "ㄓㄨㄤ", "ㄓㄨㄥ",
        // ㄔ
        "ㄔ", "ㄔㄚ", "ㄔㄜ", "ㄔㄞ", "ㄔㄠ", "ㄔㄡ", "ㄔㄢ", "ㄔㄣ", "ㄔㄤ", "ㄔㄥ",
        "ㄔㄨ", "ㄔㄨㄚ", "ㄔㄨㄛ", "ㄔㄨㄞ", "ㄔㄨㄟ", "ㄔㄨㄢ", "ㄔㄨㄣ", "ㄔㄨㄤ", "ㄔㄨㄥ",
        // ㄕ
        "ㄕ", "ㄕㄚ", "ㄕㄜ", "ㄕㄞ", "ㄕㄟ", "ㄕㄠ", "ㄕㄡ", "ㄕㄢ", "ㄕㄣ", "ㄕㄤ", "ㄕㄥ",
        "ㄕㄨ", "ㄕㄨㄚ", "ㄕㄨㄛ", "ㄕㄨㄞ", "ㄕㄨㄟ", "ㄕㄨㄢ", "ㄕㄨㄣ", "ㄕㄨㄤ",
        // ㄖ
        "ㄖ", "ㄖㄜ", "ㄖㄠ", "ㄖㄡ", "ㄖㄢ", "ㄖㄣ", "ㄖㄤ", "ㄖㄥ",
        "ㄖㄨ", "ㄖㄨㄛ", "ㄖㄨㄟ", "ㄖㄨㄢ", "ㄖㄨㄣ", "ㄖㄨㄥ",
        // ㄗ
        "ㄗ", "ㄗㄚ", "ㄗㄜ", "ㄗㄞ", "ㄗㄟ", "ㄗㄠ", "ㄗㄡ", "ㄗㄢ", "ㄗㄣ", "ㄗㄤ", "ㄗㄥ",
        "ㄗㄨ", "ㄗㄨㄛ", "ㄗㄨㄟ", "ㄗㄨㄢ", "ㄗㄨㄣ", "ㄗㄨㄥ",
        // ㄘ
        "ㄘ", "ㄘㄚ", "ㄘㄜ", "ㄘㄞ", "ㄘㄠ", "ㄘㄡ", "ㄘㄢ", "ㄘㄣ", "ㄘㄤ", "ㄘㄥ",
        "ㄘㄨ", "ㄘㄨㄛ", "ㄘㄨㄟ", "ㄘㄨㄢ", "ㄘㄨㄣ", "ㄘㄨㄥ",
        // ㄙ
        "ㄙ", "ㄙㄚ", "ㄙㄜ", "ㄙㄞ", "ㄙㄟ", "ㄙㄠ", "ㄙㄡ", "ㄙㄢ", "ㄙㄣ", "ㄙㄤ", "ㄙㄥ",
        "ㄙㄨ", "ㄙㄨㄛ", "ㄙㄨㄟ", "ㄙㄨㄢ", "ㄙㄨㄣ", "ㄙㄨㄥ",
        // Zero-initial vowels & medials
        "ㄚ", "ㄛ", "ㄜ", "ㄝ", "ㄞ", "ㄟ", "ㄠ", "ㄡ", "ㄢ", "ㄣ", "ㄤ", "ㄥ", "ㄦ",
        "ㄧ", "ㄧㄚ", "ㄧㄛ", "ㄧㄝ", "ㄧㄞ", "ㄧㄠ", "ㄧㄡ", "ㄧㄢ", "ㄧㄣ", "ㄧㄤ", "ㄧㄥ",
        "ㄨ", "ㄨㄚ", "ㄨㄛ", "ㄨㄞ", "ㄨㄟ", "ㄨㄢ", "ㄨㄣ", "ㄨㄤ", "ㄨㄥ",
        "ㄩ", "ㄩㄝ", "ㄩㄢ", "ㄩㄣ", "ㄩㄥ"
    )

    val VALID_PREFIXES: Set<String> = buildSet(ALL.size * 2) {
        for (syl in ALL) {
            for (len in 1..syl.length) {
                add(syl.substring(0, len))
            }
        }
    }

    fun isValidSyllable(syllable: String): Boolean {
        if (syllable.isEmpty()) return false
        val last = syllable.last()
        val toneless = if (last in ZhuyinLayout.TONE_MARKS) {
            syllable.substring(0, syllable.length - 1)
        } else {
            syllable
        }
        return toneless in ALL
    }

    fun isValidPrefix(phoneticPrefix: String): Boolean = phoneticPrefix in VALID_PREFIXES

    const val INITIALS = "ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙ"
    const val MEDIALS = "ㄧㄨㄩ"
    const val FINALS = "ㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄦ"

    /**
     * Canonicalizes 2 or 3 out-of-order non-tone Bopomofo symbols into standard
     * `initial? + medial? + final?` order when:
     * - Every symbol belongs to a distinct phoneme slot (at most 1 initial, 1 medial, 1 final),
     * - The input is NOT already in canonical order, and
     * - The resulting canonical syllable exists in [ALL].
     *
     * Examples: `"ㄛㄨ"` -> `"ㄨㄛ"`, `"ㄠㄏ"` -> `"ㄏㄠ"`, `"ㄊㄢㄧ"` -> `"ㄊㄧㄢ"`,
     * `"ㄧㄋ"` -> `"ㄋㄧ"`, `"ㄋㄏ"` -> `null` (two initials, preserves abbreviation).
     */
    fun canonicalizeOutOfOrder(rawSymbols: String): String? {
        val len = rawSymbols.length
        if (len !in 2..3) return null
        var initial: Char? = null
        var medial: Char? = null
        var final: Char? = null
        for (i in 0 until len) {
            val ch = rawSymbols[i]
            when (ch) {
                in INITIALS -> {
                    if (initial != null) return null
                    initial = ch
                }
                in MEDIALS -> {
                    if (medial != null) return null
                    medial = ch
                }
                in FINALS -> {
                    if (final != null) return null
                    final = ch
                }
                else -> return null
            }
        }
        val sb = StringBuilder(len)
        if (initial != null) sb.append(initial)
        if (medial != null) sb.append(medial)
        if (final != null) sb.append(final)
        val canonical = sb.toString()
        if (canonical == rawSymbols) return null
        return if (canonical in ALL) canonical else null
    }

    data class SyllableSpan(val start: Int, val end: Int, val reading: String)

    /**
     * Deterministic greedy longest-valid-syllable segmentation for 41-key input
     * (Gboard / libchewing / McBopomofo style).
     *
     * Scans left-to-right; at each offset `i`, picks the longest prefix (`len = 3, 2, 1`)
     * in [ALL] that does not cross an explicit tone/manual hard break.
     * Returns `null` if any offset cannot form a valid in-order syllable (e.g., broken
     * out-of-order `ㄠㄏˇ` or 41-key abbreviation `ㄋㄏ` / `ㄅㄓㄉ`).
     */
    fun segmentGreedyLongest(
        phoneticString: String,
        crossesHardBreak: (Int, Int) -> Boolean = { _, _ -> false }
    ): List<SyllableSpan>? {
        val n = phoneticString.length
        if (n == 0) return emptyList()
        val out = ArrayList<SyllableSpan>((n + 1) / 2)
        var i = 0
        while (i < n) {
            var matchedLen = 0
            val maxLen = minOf(3, n - i)
            for (len in maxLen downTo 1) {
                if (crossesHardBreak(i, i + len)) continue
                if (phoneticString.substring(i, i + len) in ALL) {
                    matchedLen = len
                    break
                }
            }
            if (matchedLen == 0) return null
            out.add(SyllableSpan(i, i + matchedLen, phoneticString.substring(i, i + matchedLen)))
            i += matchedLen
        }
        return out
    }

    /**
     * True when a deterministic greedy segmentation contains an adjacent pair of spans
     * (at least one being a 1-symbol span) whose concatenation forms a valid out-of-order
     * syllable (e.g. `ㄛ`+`ㄨ` -> `ㄨㄛ`, or `ㄊㄢ`+`ㄧ` -> `ㄊㄧㄢ`), without ever
     * splitting any valid 2- or 3-symbol in-order syllable.
     */
    fun hasMergeableOutOfOrderSpan(
        spans: List<SyllableSpan>,
        crossesHardBreak: (Int, Int) -> Boolean = { _, _ -> false }
    ): Boolean {
        for (i in 0 until spans.size - 1) {
            val a = spans[i]
            val b = spans[i + 1]
            val combinedLen = b.end - a.start
            if (combinedLen !in 2..3) continue
            if (a.reading.length > 1 && b.reading.length > 1) continue
            if (crossesHardBreak(a.start, b.end)) continue
            if (canonicalizeOutOfOrder(a.reading + b.reading) != null) return true
        }
        return false
    }
}
