package com.zhuyin9grid.ime

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Android on-device ONNX Runtime (CPU, >= 1.20.1 MatMulNBits) Stage 2 candidate reranker
 * running `Funmula/0c-sequence-d512` (`q4/`) 100% offline.
 */
class OnnxReranker {

    enum class LoadState {
        NOT_STARTED,
        LOADING,
        READY,
        NOT_BUNDLED,
        FAILED
    }

    private val initStarted = AtomicBoolean(false)
    private val stateRef = AtomicReference(LoadState.NOT_STARTED)
    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var ortEnv: OrtEnvironment? = null

    @Volatile
    private var ortSession: OrtSession? = null

    @Volatile
    private var spec: RerankerSpec? = null

    @Volatile
    private var failureDetail: String? = null

    private val sessionLock = Any()

    fun isReady(): Boolean = stateRef.get() == LoadState.READY && ortSession != null && spec != null

    fun statusSummary(): String = when (stateRef.get()) {
        LoadState.READY -> "已就緒 · 離線 D512-Q4"
        LoadState.LOADING, LoadState.NOT_STARTED -> "載入中…"
        LoadState.NOT_BUNDLED -> "未打包模型（僅統計引擎）"
        LoadState.FAILED -> "模型載入失敗（已自動退回統計引擎）"
    }

    fun initAsync(context: Context) {
        if (!initStarted.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        stateRef.set(LoadState.LOADING)
        initScope.launch {
            try {
                val assetFiles = appCtx.assets.list(ASSET_DIR)?.toSet() ?: emptySet()
                if (!REQUIRED_FILES.all { it in assetFiles }) {
                    stateRef.set(LoadState.NOT_BUNDLED)
                    return@launch
                }

                val targetDir = File(appCtx.filesDir, ASSET_DIR)
                if (!targetDir.exists()) targetDir.mkdirs()

                val assetManifestBytes = appCtx.assets.open("$ASSET_DIR/manifest.json").use { it.readBytes() }
                val localManifest = File(targetDir, "manifest.json")
                val needsCopy = !localManifest.exists() ||
                    !localManifest.readBytes().contentEquals(assetManifestBytes) ||
                    REQUIRED_FILES.any { fname ->
                        val f = File(targetDir, fname)
                        !f.exists() || f.length() == 0L
                    }

                if (needsCopy) {
                    for (fname in REQUIRED_FILES) {
                        val dest = File(targetDir, fname)
                        val tmp = File(targetDir, "$fname.tmp")
                        appCtx.assets.open("$ASSET_DIR/$fname").use { input ->
                            tmp.outputStream().use { output ->
                                input.copyTo(output, bufferSize = 64 * 1024)
                            }
                        }
                        if (dest.exists()) dest.delete()
                        tmp.renameTo(dest)
                    }
                }

                val vocabJson = File(targetDir, "vocab.json").readText(Charsets.UTF_8)
                val manifestJson = File(targetDir, "manifest.json").readText(Charsets.UTF_8)
                val loadedSpec = RerankerSpec.parseJson(vocabJson, manifestJson)

                val env = OrtEnvironment.getEnvironment()
                val cores = Runtime.getRuntime().availableProcessors()
                val threads = (cores / 2).coerceIn(2, 4)
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(threads)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                }
                val session = env.createSession(File(targetDir, "model.onnx").absolutePath, opts)
                synchronized(sessionLock) {
                    ortEnv = env
                    ortSession = session
                    spec = loadedSpec
                }
                stateRef.set(LoadState.READY)
                Log.i(TAG, "0c D512-Q4 ONNX reranker ready (threads=$threads, vocab=${loadedSpec.charToId.size})")
            } catch (t: Throwable) {
                failureDetail = t.message
                stateRef.set(LoadState.FAILED)
                Log.w(TAG, "0c D512-Q4 ONNX reranker unavailable; falling back to Stage 1", t)
            }
        }
    }

    /**
     * Re-scores up to 8 Stage 1 full-length candidates and returns the winning index
     * (`0` means retain Stage 1 default). Always returns `0` on any OOV, cancellation,
     * timeout, or runtime exception.
     */
    fun rerank(
        context: String,
        readings: List<String>,
        candidates: List<Pair<String, Double>>,
        demotedWords: Set<String> = emptySet(),
        passwordOrNoLearning: Boolean = false,
        hasNodeOverrides: Boolean = false,
        shouldContinue: () -> Boolean = { true }
    ): Int {
        if (passwordOrNoLearning || hasNodeOverrides) return 0
        val currentSpec = spec ?: return 0
        val session = ortSession ?: return 0
        val env = ortEnv ?: return 0
        if (!isReady()) return 0

        val capped = if (candidates.size > currentSpec.maxCandidates) {
            candidates.subList(0, currentSpec.maxCandidates)
        } else {
            candidates
        }
        if (capped.size < 2) return 0
        if (readings.size !in currentSpec.minSyllables..currentSpec.maxSyllables) return 0

        val words = ArrayList<String>(capped.size)
        val engineScores = ArrayList<Double>(capped.size)
        val modelScores = ArrayList<Double>(capped.size)
        val neutralVariant = RerankerCore.neutralTolerantVariant(readings, currentSpec)

        for ((word, engScore) in capped) {
            if (!shouldContinue()) return 0
            val inputs = RerankerCore.buildTensorInputs(context, readings, word, currentSpec)
                ?: return 0 // Any OOV candidate -> retain Stage 1 default for the entire case
            var score = runSingleScore(env, session, inputs) ?: return 0
            if (neutralVariant != null) {
                if (!shouldContinue()) return 0
                val altInputs = RerankerCore.buildTensorInputs(context, neutralVariant, word, currentSpec)
                if (altInputs != null) {
                    val altScore = runSingleScore(env, session, altInputs)
                    if (altScore != null && altScore > score) score = altScore
                }
            }
            words.add(word)
            engineScores.add(engScore)
            modelScores.add(score)
        }

        return RerankerCore.chooseBestIndex(
            candidates = words,
            engineScores = engineScores,
            modelScores = modelScores,
            w = currentSpec.weight,
            tau = currentSpec.margin,
            demotedWords = demotedWords,
            passwordOrNoLearning = passwordOrNoLearning,
            hasNodeOverrides = hasNodeOverrides
        )
    }

    /**
     * Cross-reading Stage 2 reranking for 9-grid collisions and 41-key soft-key alternatives:
     * groups up to 6 candidates by their own decoded per-syllable readings (at most 4 groups,
     * fast path of 1 group when all candidates share the same reading), scores each group
     * against its own reading, and fuses `engineScore + w * modelScore` across all groups.
     */
    fun rerankMultiReading(
        context: String,
        candidates: List<RerankCandidate>,
        demotedWords: Set<String> = emptySet(),
        passwordOrNoLearning: Boolean = false,
        hasNodeOverrides: Boolean = false,
        shouldContinue: () -> Boolean = { true }
    ): RerankResult? {
        if (passwordOrNoLearning || hasNodeOverrides) return null
        val currentSpec = spec ?: return null
        val session = ortSession ?: return null
        val env = ortEnv ?: return null
        if (!isReady()) return null

        return RerankerCore.rerankMultiReadingWithScorer(
            context = context,
            candidates = candidates,
            w = currentSpec.weight,
            tau = currentSpec.margin,
            spec = currentSpec,
            maxCandidates = RerankerCore.MAX_MULTI_READING_CANDIDATES,
            maxGroups = RerankerCore.MAX_READING_GROUPS,
            demotedWords = demotedWords,
            passwordOrNoLearning = passwordOrNoLearning,
            hasNodeOverrides = hasNodeOverrides,
            shouldContinue = shouldContinue
        ) { ctx, groupReadings, groupTexts ->
            scoreGroup(env, session, currentSpec, ctx, groupReadings, groupTexts, shouldContinue)
        }
    }

    private fun scoreGroup(
        env: OrtEnvironment,
        session: OrtSession,
        currentSpec: RerankerSpec,
        context: String,
        groupReadings: List<String>,
        groupTexts: List<String>,
        shouldContinue: () -> Boolean
    ): List<Double>? {
        val neutralVariant = RerankerCore.neutralTolerantVariant(groupReadings, currentSpec)
        val out = ArrayList<Double>(groupTexts.size)
        for (word in groupTexts) {
            if (!shouldContinue()) return null
            val inputs = RerankerCore.buildTensorInputs(context, groupReadings, word, currentSpec)
                ?: return null
            var score = runSingleScore(env, session, inputs) ?: return null
            if (neutralVariant != null) {
                if (!shouldContinue()) return null
                val altInputs = RerankerCore.buildTensorInputs(context, neutralVariant, word, currentSpec)
                if (altInputs != null) {
                    val altScore = runSingleScore(env, session, altInputs)
                    if (altScore != null && altScore > score) score = altScore
                }
            }
            out.add(score)
        }
        return out
    }

    private fun runSingleScore(
        env: OrtEnvironment,
        session: OrtSession,
        inp: RerankerTensorInputs
    ): Double? {
        val l = inp.seqLen
        val n = inp.numSyllables
        val mask4d = Array(1) {
            Array(1) {
                Array(l) { r ->
                    BooleanArray(l) { c -> c <= r }
                }
            }
        }
        val tensors = LinkedHashMap<String, OnnxTensor>(9)
        return try {
            tensors["ids"] = OnnxTensor.createTensor(env, LongBuffer.wrap(inp.ids), longArrayOf(1L, l.toLong()))
            tensors["bases"] = OnnxTensor.createTensor(env, LongBuffer.wrap(inp.bases), longArrayOf(1L, l.toLong()))
            tensors["tones"] = OnnxTensor.createTensor(env, LongBuffer.wrap(inp.tones), longArrayOf(1L, l.toLong()))
            tensors["types"] = OnnxTensor.createTensor(env, LongBuffer.wrap(inp.types), longArrayOf(1L, l.toLong()))
            tensors["positions"] = OnnxTensor.createTensor(env, LongBuffer.wrap(inp.positions), longArrayOf(1L, l.toLong()))
            tensors["mask"] = OnnxTensor.createTensor(env, mask4d)
            tensors["proj_pos"] = OnnxTensor.createTensor(env, LongBuffer.wrap(inp.projPos), longArrayOf(n.toLong()))
            tensors["target_node"] = OnnxTensor.createTensor(env, LongBuffer.wrap(inp.targetNode), longArrayOf(1L, n.toLong()))
            tensors["target_ids"] = OnnxTensor.createTensor(env, LongBuffer.wrap(inp.targetIds), longArrayOf(1L, n.toLong()))

            session.run(tensors, setOf("scores")).use { result ->
                val raw = result[0].value
                when (raw) {
                    is FloatArray -> raw.firstOrNull()?.toDouble()
                    is Array<*> -> (raw.firstOrNull() as? FloatArray)?.firstOrNull()?.toDouble()
                    else -> null
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ONNX reranker inference error; retaining Stage 1", t)
            null
        } finally {
            for (tensor in tensors.values) {
                try {
                    tensor.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun close() {
        synchronized(sessionLock) {
            try {
                ortSession?.close()
            } catch (_: Throwable) {
            }
            ortSession = null
            spec = null
        }
        stateRef.set(LoadState.NOT_STARTED)
        initStarted.set(false)
    }

    companion object {
        private const val TAG = "OnnxReranker"
        private const val ASSET_DIR = "reranker"
        private val REQUIRED_FILES = listOf("manifest.json", "vocab.json", "model.onnx", "model.onnx.data")
    }
}

/**
 * Process-wide singleton holder so [MainActivity] and [Zhuyin9GridImeService] share
 * a single memory-mapped ONNX session (~45 MB RSS) without duplicate loading.
 */
object OnnxRerankerHolder {
    private val instance = OnnxReranker()

    fun get(context: Context): OnnxReranker {
        instance.initAsync(context)
        return instance
    }

    fun peek(): OnnxReranker = instance
}
