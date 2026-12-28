package com.zhuyin9grid.ime

/**
 * Compact in-memory corpus-bigram index.
 *
 * Why: the Viterbi decoder scores every beam transition with a corpus
 * bigram lookup. That used to be one SQLite point query per distinct
 * (prev, next) pair -- hundreds of cursor round-trips on a long burst
 * decode, each paying Android Cursor overhead. Desktop SQLite does a
 * point query in ~4us, but on-device cursor setup dominates, so the
 * decode stage spiked exactly when the user typed a long burst.
 *
 * Layout: words are interned to ids once; rows are stored as parallel
 * primitive arrays sorted by (prevId, nextId), so a lookup is two hash
 * probes + a binary search inside the prev word's (short, avg ~34)
 * range. 300k rows cost ~1.8 MB of arrays plus the word-id map,
 * versus tens of MB for a HashMap<String, Double> keyed by pair.
 * Scores are stored as the same integer (PMI x 100) the DB holds, so
 * results are bit-identical to the SQL path -- ranking cannot change.
 */
class CorpusBigramIndex private constructor(
    private val wordIds: Map<String, Int>,
    private val idWords: Array<String>,
    /** Start offset of each prev id's range in [nextIds]; size = vocab + 1. */
    private val prevStarts: IntArray,
    private val nextIds: IntArray,
    private val scoresX100: ShortArray
) {
    val rowCount: Int get() = nextIds.size
    val vocabSize: Int get() = idWords.size

    /** Corpus bigram score (capped PMI), 0.0 when the pair is unknown. */
    fun score(prevWord: String, nextWord: String): Double {
        val prevId = wordIds[prevWord] ?: return 0.0
        val nextId = wordIds[nextWord] ?: return 0.0
        var lo = prevStarts[prevId]
        var hi = prevStarts[prevId + 1] - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val midNext = nextIds[mid]
            when {
                midNext < nextId -> lo = mid + 1
                midNext > nextId -> hi = mid - 1
                else -> return scoresX100[mid] / 100.0
            }
        }
        return 0.0
    }

    /** Next words for [prevWord], best score first (same order as SQL). */
    fun topNext(prevWord: String, limit: Int): List<Pair<String, Double>> {
        if (limit <= 0) return emptyList()
        val prevId = wordIds[prevWord] ?: return emptyList()
        val start = prevStarts[prevId]
        val end = prevStarts[prevId + 1]
        if (start >= end) return emptyList()
        val out = ArrayList<Pair<String, Double>>(minOf(limit, end - start))
        // Range is short (max ~62 in the bundled corpus); a simple
        // selection pass beats allocating a sorted copy of the range.
        val picked = BooleanArray(end - start)
        repeat(minOf(limit, end - start)) {
            var best = -1
            var bestScore = Short.MIN_VALUE
            for (i in start until end) {
                if (!picked[i - start] && scoresX100[i] > bestScore) {
                    bestScore = scoresX100[i]
                    best = i
                }
            }
            if (best < 0) return out
            picked[best - start] = true
            out.add(idWords[nextIds[best]] to scoresX100[best] / 100.0)
        }
        return out
    }

    class Builder {
        private val wordIds = HashMap<String, Int>(16384)
        private val idWords = ArrayList<String>(16384)
        private var prevIds = IntArray(1 shl 16)
        private var nextIds = IntArray(1 shl 16)
        private var scores = ShortArray(1 shl 16)
        private var size = 0

        private fun idOf(word: String): Int = wordIds.getOrPut(word) {
            idWords.add(word)
            idWords.lastIndex
        }

        fun add(prevWord: String, nextWord: String, scoreX100: Int) {
            if (prevWord.isEmpty() || nextWord.isEmpty()) return
            if (size == prevIds.size) {
                val cap = prevIds.size * 2
                prevIds = prevIds.copyOf(cap)
                nextIds = nextIds.copyOf(cap)
                scores = scores.copyOf(cap)
            }
            prevIds[size] = idOf(prevWord)
            nextIds[size] = idOf(nextWord)
            scores[size] = scoreX100.coerceIn(
                Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()
            ).toShort()
            size++
        }

        fun build(): CorpusBigramIndex {
            // Sort row indices by (prevId, nextId); duplicate pairs keep
            // the last row, matching INSERT OR REPLACE in the DB build.
            // Packed primitive sort: the boxed Array<Int> + comparator
            // path allocated 300k Integers on the cold-start thread.
            val order: IntArray = if (size < (1 shl 21) && idWords.size < (1 shl 21)) {
                val packed = LongArray(size) { row ->
                    (prevIds[row].toLong() shl 42) or
                        (nextIds[row].toLong() shl 21) or row.toLong()
                }
                packed.sort()
                IntArray(size) { (packed[it] and 0x1FFFFF).toInt() }
            } else {
                Array(size) { it }
                    .sortedWith(compareBy({ prevIds[it] }, { nextIds[it] }, { it }))
                    .toIntArray()
            }
            val vocab = idWords.size
            val prevStarts = IntArray(vocab + 1)
            val sortedNext = IntArray(size)
            val sortedScores = ShortArray(size)
            var written = 0
            var i = 0
            while (i < size) {
                val row = order[i]
                // Skip duplicates of the same pair, keeping the last.
                if (i + 1 < size &&
                    prevIds[order[i + 1]] == prevIds[row] &&
                    nextIds[order[i + 1]] == nextIds[row]
                ) {
                    i++
                    continue
                }
                prevStarts[prevIds[row] + 1]++
                sortedNext[written] = nextIds[row]
                sortedScores[written] = scores[row]
                written++
                i++
            }
            for (v in 0 until vocab) prevStarts[v + 1] += prevStarts[v]
            return CorpusBigramIndex(
                wordIds = wordIds,
                idWords = idWords.toTypedArray(),
                prevStarts = prevStarts,
                nextIds = sortedNext.copyOf(written),
                scoresX100 = sortedScores.copyOf(written)
            )
        }
    }
}
