package com.zhuyin9grid.ime

/**
 * One-shot next-word prediction （上字後推薦下一個字）: predictions show
 * once after a normal typed commit; tapping a predicted word commits it
 * and returns straight to the icon toolbar — never a second chained
 * round blocking emoji/translate/voice.
 */
object NextWordPredictionPolicy {
    enum class CommitSource { TYPED, PREDICTION }

    fun shouldShowPredictionsAfter(source: CommitSource, enabled: Boolean): Boolean =
        enabled && source == CommitSource.TYPED
}
