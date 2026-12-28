package com.zhuyin9grid.ime

import android.content.Context
import java.util.concurrent.Executors

/**
 * On-device neural reranking model: a small embedding language model
 * (context embedding x candidate embedding dot product, dim 48,
 * vocab 32,658, int8-quantized, ~4.3 MB of assets) trained offline on
 * legally distributable data (Tatoeba Chinese sentences CC BY 2.0 FR +
 * libchewing-data chewing_v4 corpus bigram statistics CC BY 4.0; see
 * NOTICE.md and scripts/train_neural_model.py). Vocab was doubled from
 * the previous 16,013; dim 96 was measured worse than dim 48 at this
 * data scale (see eval/README.md), so dim stayed 48.
 *
 * This is deliberately NOT a Transformer: a full Transformer LM that beats
 * the corpus bigram would need far more training data/compute than is
 * available here, and per-keystroke latency must stay under ~10 ms. The
 * embedding model adds context sensitivity the PMI bigram table cannot
 * express (similar contexts share strength) at microsecond cost per
 * candidate: one 48-dim dot product, no network, no cloud, personal data
 * never leaves the phone.
 *
 * Eval (scripts/eval_decoder.py, neural weight 0.2): held-out
 * eval/sentences_v2.txt (3,000 Tatoeba sentences excluded from training)
 * bigram only 22.6% top-1 -> + neural 30.8%; regression
 * eval/sentences.txt (481) bigram only 57.6% -> + neural 63.0%.
 * The two sets are not comparable to each other; see eval/README.md.
 */
class NeuralModel private constructor(
    private val vocabIndex: Map<String, Int>,
    private val vocabWords: List<String> = emptyList(),
    private val contextEmb: ByteArray,
    private val candidateEmb: ByteArray,
    private val dim: Int,
    private val scale: Float
) {
    private val topNextCache = object : LinkedHashMap<String, List<Pair<String, Double>>>(
        64, 0.75f, true
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, List<Pair<String, Double>>>?
        ): Boolean = size > 64
    }

    /**
     * Highest-scoring next words for [prevWord] over the whole vocabulary
     * (next-word association prediction). One pass over the candidate
     * embeddings (vocab x dim int8 multiplies, ~1.6M at vocab 32,658 /
     * dim 48); results are cached per previous word, and callers run this
     * off the main thread after a commit, never per keystroke.
     */
    fun topNext(
        prevWord: String,
        limit: Int,
        shouldContinue: () -> Boolean = { true }
    ): List<Pair<String, Double>> {
        if (limit <= 0) return emptyList()
        synchronized(topNextCache) { topNextCache[prevWord]?.let { return it.take(limit) } }
        val pi = vocabIndex[prevWord] ?: return emptyList()
        val pOff = pi * dim
        // Bounded primitive min-heap (parallel arrays, no per-word Pair
        // allocation over the whole vocabulary); vocab large, limit small.
        val heapScores = IntArray(limit)
        val heapIdx = IntArray(limit)
        var heapSize = 0
        fun heapPush(score: Int, idx: Int) {
            var pos = heapSize++
            heapScores[pos] = score
            heapIdx[pos] = idx
            while (pos > 0) {
                val parent = (pos - 1) / 2
                if (heapScores[parent] <= heapScores[pos]) break
                val ts = heapScores[parent]; heapScores[parent] = heapScores[pos]; heapScores[pos] = ts
                val ti = heapIdx[parent]; heapIdx[parent] = heapIdx[pos]; heapIdx[pos] = ti
                pos = parent
            }
        }
        fun heapReplaceTop(score: Int, idx: Int) {
            heapScores[0] = score
            heapIdx[0] = idx
            var pos = 0
            while (true) {
                val left = pos * 2 + 1
                val right = left + 1
                var smallest = pos
                if (left < heapSize && heapScores[left] < heapScores[smallest]) smallest = left
                if (right < heapSize && heapScores[right] < heapScores[smallest]) smallest = right
                if (smallest == pos) break
                val ts = heapScores[smallest]; heapScores[smallest] = heapScores[pos]; heapScores[pos] = ts
                val ti = heapIdx[smallest]; heapIdx[smallest] = heapIdx[pos]; heapIdx[pos] = ti
                pos = smallest
            }
        }
        val vocabSize = vocabIndex.size
        for (ni in 0 until vocabSize) {
            if (ni == pi) continue
            // Abortable: if the user already typed the next key, this
            // association scan must not keep competing for CPU.
            if ((ni and 0xFFF) == 0 && !shouldContinue()) return emptyList()
            val nOff = ni * dim
            var sum = 0
            for (i in 0 until dim) {
                sum += contextEmb[pOff + i].toInt() * candidateEmb[nOff + i].toInt()
            }
            if (heapSize < limit) {
                heapPush(sum, ni)
            } else if (sum > heapScores[0]) {
                heapReplaceTop(sum, ni)
            }
        }
        val out = (0 until heapSize)
            .sortedByDescending { heapScores[it] }
            .mapNotNull { pos ->
                vocabWords.getOrNull(heapIdx[pos])
                    ?.let { it to heapScores[pos] * scale.toDouble() }
            }
        synchronized(topNextCache) { topNextCache[prevWord] = out }
        return out
    }

    /** Raw dot-product score; 0 when either word is out of vocabulary. */
    fun score(prevWord: String, nextWord: String): Double {
        val pi = vocabIndex[prevWord] ?: return 0.0
        val ni = vocabIndex[nextWord] ?: return 0.0
        var sum = 0
        val pOff = pi * dim
        val nOff = ni * dim
        for (i in 0 until dim) {
            sum += contextEmb[pOff + i].toInt() * candidateEmb[nOff + i].toInt()
        }
        return sum * scale.toDouble()
    }

    companion object {
        private const val VOCAB_ASSET = "model_vocab.tsv"
        private val EMB_ASSETS = listOf("model_emb_1.b64", "model_emb_2.b64", "model_emb_3.b64", "model_emb_4.b64", "model_emb_5.b64")
        // Keep in sync with scripts/train_neural_model.py output meta.
        private const val DIM = 48
        private const val CONTEXT_SCALE = 0.023972438076349693f
        private const val CANDIDATE_SCALE = 0.024446365401500792f

        /** Test-only constructor with in-memory quantized embeddings. */
        internal fun createForTest(
            vocab: List<String>,
            contextEmb: ByteArray,
            candidateEmb: ByteArray,
            dim: Int,
            scale: Float
        ): NeuralModel = NeuralModel(
            vocabIndex = vocab.withIndex().associate { (i, w) -> w to i },
            vocabWords = vocab,
            contextEmb = contextEmb,
            candidateEmb = candidateEmb,
            dim = dim,
            scale = scale
        )

        @Volatile
        private var instance: NeuralModel? = null

        @Volatile
        private var loadStarted = false

        /** Non-blocking: returns the model once loaded, null before that. */
        fun get(context: Context): NeuralModel? {
            instance?.let { return it }
            synchronized(this) {
                if (!loadStarted) {
                    loadStarted = true
                    val appContext = context.applicationContext
                    Executors.newSingleThreadExecutor { r ->
                        Thread(r, "neural-model-load").apply { isDaemon = true }
                    }.execute {
                        runCatching { instance = load(appContext) }
                            .onFailure {
                                android.util.Log.e(
                                    "NeuralModel", "load failed: ${it.message}", it
                                )
                            }
                    }
                }
            }
            return instance
        }

        private fun load(context: Context): NeuralModel {
            val vocab = context.assets.open(VOCAB_ASSET).bufferedReader()
                .useLines { it.filter { line -> line.isNotEmpty() }.toList() }
            val index = HashMap<String, Int>(vocab.size * 2)
            vocab.forEachIndexed { i, word -> index[word] = i }
            // Stream-decode the five base64 parts straight into the
            // preallocated embedding buffer: the old path materialized
            // ~4MB of base64 text plus a second full copy as a String,
            // a GC spike on the cold-start path.
            val half = vocab.size * DIM
            val raw = ByteArray(half * 2)
            val streams = EMB_ASSETS.map { context.assets.open(it) }
            try {
                val joined = java.io.SequenceInputStream(
                    java.util.Collections.enumeration(streams)
                )
                java.util.Base64.getMimeDecoder().wrap(joined).use { decoded ->
                    var offset = 0
                    while (offset < raw.size) {
                        val read = decoded.read(raw, offset, raw.size - offset)
                        if (read < 0) break
                        offset += read
                    }
                    require(offset >= raw.size) {
                        "model asset truncated: $offset"
                    }
                }
            } finally {
                streams.forEach { runCatching { it.close() } }
            }
            return NeuralModel(
                vocabIndex = index,
                vocabWords = vocab,
                contextEmb = raw.copyOfRange(0, half),
                candidateEmb = raw.copyOfRange(half, half * 2),
                dim = DIM,
                scale = CONTEXT_SCALE * CANDIDATE_SCALE
            )
        }
    }
}
