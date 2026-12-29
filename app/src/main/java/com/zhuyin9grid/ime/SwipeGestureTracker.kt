package com.zhuyin9grid.ime

/**
 * Glide/swipe typing path tracker （滑動輸入）, pure logic shared by the
 * 41-key canvas and the 9-grid button grid.
 *
 * The caller feeds the key id under the finger on every move event
 * (null when the finger is over a non-Zhuyin key / outside). Swipe
 * only activates once the finger has clearly entered a *different*
 * Zhuyin key and travelled well inside it, so:
 * - a plain tap never activates (no second key entered);
 * - a four-direction flick never activates (finger stays on / near
 *   the start key, or only grazes the neighbour's edge);
 * - a short accidental slide that barely crosses a border does not
 *   turn into a swipe sequence.
 *
 * Once active, the sequence is the distinct keys entered in order
 * (consecutive repeats collapse; revisiting a key after another key
 * appends again, e.g. ㄋㄧㄏㄠ-style paths with a repeated key later).
 * The sequence is decoded by the normal engine query, exactly like
 * tapping those keys in order, so ranking guardrails are unchanged.
 * Nothing is recorded: the path lives only for this gesture.
 */
class SwipeGestureTracker(
    /** Fraction of the neighbour key's width the finger must travel
     *  inside it (from its entry edge) before swipe activates. */
    private val activationDepthFraction: Float = 0.35f,
    private val maxSequenceLength: Int = 24
) {
    private val sequence = ArrayList<String>()
    private var candidateKey: String? = null
    private var candidateEntryX = 0f
    private var candidateEntryY = 0f

    var isActive: Boolean = false
        private set

    val keys: List<String>
        get() = sequence.toList()

    fun reset(startKey: String) {
        sequence.clear()
        sequence.add(startKey)
        candidateKey = null
        isActive = false
    }

    /**
     * Feed one move sample. [keyId] is the Zhuyin key under the finger
     * (null = none), [x]/[y] the finger position, [keyWidthPx] the
     * width of the key under the finger (for the depth threshold).
     * Returns true exactly once, on the move that activates swipe.
     */
    fun onMove(keyId: String?, x: Float, y: Float, keyWidthPx: Float): Boolean {
        if (keyId == null) {
            candidateKey = null
            return false
        }
        if (keyId == sequence.lastOrNull()) {
            candidateKey = null
            return false
        }
        if (isActive) {
            if (sequence.size < maxSequenceLength) sequence.add(keyId)
            candidateKey = null
            return false
        }
        // Not yet active: require travelling deep enough inside the
        // neighbouring key so flicks / border grazes do not activate.
        if (candidateKey != keyId) {
            candidateKey = keyId
            candidateEntryX = x
            candidateEntryY = y
            return false
        }
        val dx = x - candidateEntryX
        val dy = y - candidateEntryY
        val depth = kotlin.math.sqrt(dx * dx + dy * dy)
        if (depth >= keyWidthPx * activationDepthFraction) {
            isActive = true
            if (sequence.size < maxSequenceLength) sequence.add(keyId)
            candidateKey = null
            return true
        }
        return false
    }

    /** Final sequence on finger-up; empty when swipe never activated. */
    fun finish(): List<String> =
        if (isActive && sequence.size >= 2) sequence.toList() else emptyList()
}
