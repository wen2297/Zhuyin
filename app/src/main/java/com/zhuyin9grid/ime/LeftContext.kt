package com.zhuyin9grid.ime

/**
 * Safe left-context extraction for context-aware decoding.
 *
 * Privacy contract: callers pass [learningAllowed] = false for password
 * fields and IME_FLAG_NO_PERSONALIZED_LEARNING editors, in which case no
 * context is ever returned (and the service must not even read the text).
 * The returned context is used only in-memory for the current query; it
 * is never persisted or uploaded.
 */
object LeftContext {

    /** Punctuation that resets context (sentence boundary). */
    private val RESET_PUNCTUATION = setOf(
        '，', '。', '！', '？', '、', '；', '：', ',', '.', '!', '?', ';', ':'
    )

    private fun isCjk(ch: Char): Boolean =
        ch in '\u3400'..'\u4DBF' || ch in '\u4E00'..'\u9FFF' || ch in '\uF900'..'\uFAFF'

    /**
     * Trailing consecutive CJK characters (at most [maxChars]) immediately
     * before the cursor, or "" when learning is disallowed, the text is
     * empty, or the immediately preceding character is punctuation,
     * whitespace/newline, or any non-CJK character.
     *
     * [textBeforeCursor] must be committed text only — never the current
     * composing Bopomofo span.
     */
    fun extract(textBeforeCursor: CharSequence?, learningAllowed: Boolean, maxChars: Int = 3): String {
        if (!learningAllowed || textBeforeCursor.isNullOrEmpty()) return ""
        val last = textBeforeCursor[textBeforeCursor.length - 1]
        if (last in RESET_PUNCTUATION || last.isWhitespace() || !isCjk(last)) return ""
        var start = textBeforeCursor.length
        while (start > 0 && textBeforeCursor.length - start < maxChars &&
            isCjk(textBeforeCursor[start - 1])
        ) {
            start--
        }
        return textBeforeCursor.subSequence(start, textBeforeCursor.length).toString()
    }

    /**
     * Anchor tokens for transition scoring, longest first: the last
     * 2-char word (when available) and the last 1-char token. Falls back
     * to [previousCommittedWord] when there is no left context.
     */
    fun anchors(prevContext: String, previousCommittedWord: String?): List<String> {
        if (prevContext.isEmpty()) {
            return if (previousCommittedWord.isNullOrEmpty()) emptyList()
            else listOf(previousCommittedWord)
        }
        val out = ArrayList<String>(2)
        if (prevContext.length >= 2) out.add(prevContext.takeLast(2))
        out.add(prevContext.takeLast(1))
        return out.distinct()
    }
}
