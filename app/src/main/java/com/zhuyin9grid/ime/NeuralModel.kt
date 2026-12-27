package com.zhuyin9grid.ime

import android.content.Context
import android.util.Base64
import java.util.concurrent.Executors

/**
 * On-device neural reranking model: a small embedding language model
 * (context embedding x candidate embedding dot product, dim 48,
 * int8-quantized, ~1.5 MB) trained offline on legally distributable data
 * (Tatoeba Chinese sentences CC BY 2.0 FR + libchewing-data chewing_v4
 * corpus bigram statistics CC BY 4.0; see NOTICE.md and
 * scripts/train_neural_model.py).
 *
 * This is deliberately NOT a Transformer: a full Transformer LM that beats
 * the corpus bigram would need far more training data/compute than is
 * available here, and per-keystroke latency must stay under ~10 ms. The
 * embedding model adds context sensitivity the PMI bigram table cannot
 * express (similar contexts share strength) at microsecond cost per
 * candidate: one 48-dim dot product, no network, no cloud, personal data
 * never leaves the phone.
 *
 * Eval (eval/sentences.txt, 481 sentences): corpus bigram only 57.8%
 * top-1, + neural score x0.2 -> 62.0% (int8 quantization unchanged).
 */
class NeuralModel private constructor(
    private val vocabIndex: Map<String, Int>,
    private val contextEmb: ByteArray,
    private val candidateEmb: ByteArray,
    private val dim: Int,
    private val scale: Float
) {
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
        private val EMB_ASSETS = listOf(
            "model_emb_1.b64", "model_emb_2.b64", "model_emb_3.b64"
        )
        // Keep in sync with scripts/train_neural_model.py output meta.
        private const val DIM = 48
        private const val CONTEXT_SCALE = 0.028414243788231076f
        private const val CANDIDATE_SCALE = 0.03826134599099948f

        /** Test-only constructor with in-memory quantized embeddings. */
        internal fun createForTest(
            vocab: List<String>,
            contextEmb: ByteArray,
            candidateEmb: ByteArray,
            dim: Int,
            scale: Float
        ): NeuralModel = NeuralModel(
            vocabIndex = vocab.withIndex().associate { (i, w) -> w to i },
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
            val b64 = StringBuilder()
            for (asset in EMB_ASSETS) {
                b64.append(
                    context.assets.open(asset).bufferedReader().use { it.readText() }
                )
            }
            val raw = Base64.decode(b64.toString(), Base64.DEFAULT)
            val half = vocab.size * DIM
            require(raw.size >= half * 2) { "model asset truncated: ${raw.size}" }
            return NeuralModel(
                vocabIndex = index,
                contextEmb = raw.copyOfRange(0, half),
                candidateEmb = raw.copyOfRange(half, half * 2),
                dim = DIM,
                scale = CONTEXT_SCALE * CANDIDATE_SCALE
            )
        }
    }
}
