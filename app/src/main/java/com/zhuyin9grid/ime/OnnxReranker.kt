package com.zhuyin9grid.ime

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.io.File
import java.nio.LongBuffer
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Android on-device ONNX Runtime (CPU, >= 1.20.1 MatMulNBits) Stage 2 candidate reranker
 * running `Funmula/0c-sequence-d512` (`q4/`) 100% offline.
 *
 * Crash-safety design:
 * 1. ALL `OrtEnvironment` / `OrtSession` / `OnnxTensor` operations (init, run, close) are
 *    strictly serialized on a single dedicated daemon thread (`ortExecutor`). Coroutine
 *    timeouts or cancellations NEVER close native handles while `run()` is active.
 * 2. External weights (`model.onnx` + `model.onnx.data`) are atomically extracted into
 *    `File(context.filesDir, "reranker")` and loaded strictly via `createSession(file.absolutePath, opts)`.
 * 3. `session.inputInfo` is validated against the 9 expected tensor names before marking READY.
 * 4. Every native/JVM boundary catches `Throwable` (including `UnsatisfiedLinkError`,
 *    `NoSuchMethodError`, `OutOfMemoryError`) and trips a session-wide circuit breaker so
 *    the IME gracefully falls back to Stage 1 (`DagGridDecoder`) without ever crashing.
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

    private val ortExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ZhuyinOnnxReranker").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    // Accessed exclusively on ortExecutor thread (except read-only volatile snapshots).
    @Volatile
    private var ortEnv: OrtEnvironment? = null

    @Volatile
    private var ortSession: OrtSession? = null

    @Volatile
    private var spec: RerankerSpec? = null

    @Volatile
    private var failureDetail: String? = null

    fun isReady(): Boolean = stateRef.get() == LoadState.READY && ortSession != null && spec != null

    fun lastError(): String? = failureDetail

    fun statusSummary(): String = when (stateRef.get()) {
        LoadState.READY -> "已就緒 · 離線 D512-Q4"
        LoadState.LOADING, LoadState.NOT_STARTED -> "載入中…"
        LoadState.NOT_BUNDLED -> "未打包模型（僅統計引擎）"
        LoadState.FAILED -> {
            val detail = failureDetail?.takeIf { it.isNotBlank() }
            if (detail != null) "已停用（$detail）" else "模型載入失敗（已自動退回統計引擎）"
        }
    }

    private fun tripCircuitBreaker(reason: String, error: Throwable? = null) {
        val shortReason = buildString {
            append(reason)
            val msg = error?.message?.lineSequence()?.firstOrNull()?.trim()
            if (!msg.isNullOrEmpty()) {
                append(": ").append(msg)
            }
        }.take(120)
        failureDetail = shortReason
        stateRef.set(LoadState.FAILED)
        if (error != null) {
            Log.w(TAG, "0c D512-Q4 circuit breaker tripped: $shortReason", error)
        } else {
            Log.w(TAG, "0c D512-Q4 circuit breaker tripped: $shortReason")
        }
        try {
            ortSession?.close()
        } catch (_: Throwable) {
        }
        ortSession = null
        spec = null
    }

    fun initAsync(context: Context) {
        if (!initStarted.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        stateRef.set(LoadState.LOADING)
        try {
            ortExecutor.execute {
                initOnExecutor(appCtx)
            }
        } catch (t: Throwable) {
            tripCircuitBreaker("executor init failed", t)
        }
    }

    private fun initOnExecutor(appCtx: Context) {
        try {
            val assetFiles = appCtx.assets.list(ASSET_DIR)?.toSet() ?: emptySet()
            if (!REQUIRED_FILES.all { it in assetFiles }) {
                stateRef.set(LoadState.NOT_BUNDLED)
                return
            }

            val targetDir = File(appCtx.filesDir, ASSET_DIR)
            if (!targetDir.exists() && !targetDir.mkdirs()) {
                tripCircuitBreaker("cannot create reranker dir")
                return
            }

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
                    if (tmp.exists()) tmp.delete()
                    appCtx.assets.open("$ASSET_DIR/$fname").use { input ->
                        tmp.outputStream().use { output ->
                            input.copyTo(output, bufferSize = 64 * 1024)
                        }
                    }
                    if (!tmp.exists() || tmp.length() == 0L) {
                        tripCircuitBreaker("empty extracted file $fname")
                        return
                    }
                    if (dest.exists() && !dest.delete()) {
                        tripCircuitBreaker("cannot replace $fname")
                        return
                    }
                    if (!tmp.renameTo(dest)) {
                        tmp.copyTo(dest, overwrite = true)
                        tmp.delete()
                    }
                    if (!dest.exists() || dest.length() == 0L) {
                        tripCircuitBreaker("missing after extract $fname")
                        return
                    }
                }
            }

            val modelFile = File(targetDir, "model.onnx")
            val dataFile = File(targetDir, "model.onnx.data")
            if (!modelFile.exists() || modelFile.length() == 0L ||
                !dataFile.exists() || dataFile.length() == 0L
            ) {
                tripCircuitBreaker("model.onnx or model.onnx.data missing/empty")
                return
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
            val session = env.createSession(modelFile.absolutePath, opts)

            // Validate exact input signature before marking READY.
            val actualInputs = session.inputNames
            val missingInputs = EXPECTED_INPUT_NAMES.filter { it !in actualInputs }
            if (missingInputs.isNotEmpty()) {
                try {
                    session.close()
                } catch (_: Throwable) {
                }
                tripCircuitBreaker("model input mismatch: missing $missingInputs")
                return
            }

            ortEnv = env
            ortSession = session
            spec = loadedSpec
            failureDetail = null
            stateRef.set(LoadState.READY)
            Log.i(
                TAG,
                "0c D512-Q4 ONNX reranker ready (threads=$threads, vocab=${loadedSpec.charToId.size}, inputs=$actualInputs)"
            )
        } catch (t: Throwable) {
            tripCircuitBreaker(t.javaClass.simpleName, t)
        }
    }

    /**
     * Re-scores up to 8 Stage 1 full-length candidates sharing a single reading.
     * Serialized on [ortExecutor] with strict timeout & circuit breaker.
     */
    fun rerank(
        context: String,
        readings: List<String>,
        candidates: List<Pair<String, Double>>,
        demotedWords: Set<String> = emptySet(),
        passwordOrNoLearning: Boolean = false,
        hasNodeOverrides: Boolean = false,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        shouldContinue: () -> Boolean = { true }
    ): Int {
        if (passwordOrNoLearning || hasNodeOverrides || !isReady()) return 0
        val mapped = candidates.map { (text, score) ->
            RerankCandidate(text = text, readings = readings, engineScore = score)
        }
        return rerankMultiReading(
            context = context,
            candidates = mapped,
            demotedWords = demotedWords,
            passwordOrNoLearning = passwordOrNoLearning,
            hasNodeOverrides = hasNodeOverrides,
            timeoutMs = timeoutMs,
            shouldContinue = shouldContinue
        )?.winningIndex ?: 0
    }

    /**
     * Cross-reading Stage 2 reranking for 9-grid collisions and 41-key soft-key alternatives.
     * All native ORT calls execute serially on [ortExecutor]. On timeout, the task's
     * cooperative cancel flag is flipped so the executor exits promptly at the next boundary,
     * while native tensors and sessions are NEVER closed concurrently from another thread.
     */
    fun rerankMultiReading(
        context: String,
        candidates: List<RerankCandidate>,
        demotedWords: Set<String> = emptySet(),
        passwordOrNoLearning: Boolean = false,
        hasNodeOverrides: Boolean = false,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        shouldContinue: () -> Boolean = { true }
    ): RerankResult? {
        if (passwordOrNoLearning || hasNodeOverrides || !isReady()) return null
        if (candidates.size < 2) return null

        val localCancel = AtomicBoolean(false)
        val combinedContinue = { !localCancel.get() && shouldContinue() }

        val future: Future<RerankResult?> = try {
            ortExecutor.submit<RerankResult?> {
                if (!combinedContinue() || !isReady()) return@submit null
                val currentSpec = spec ?: return@submit null
                val session = ortSession ?: return@submit null
                val env = ortEnv ?: return@submit null
                try {
                    RerankerCore.rerankMultiReadingWithScorer(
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
                        shouldContinue = combinedContinue
                    ) { ctx, groupReadings, groupTexts ->
                        scoreGroupOnExecutor(
                            env = env,
                            session = session,
                            currentSpec = currentSpec,
                            context = ctx,
                            groupReadings = groupReadings,
                            groupTexts = groupTexts,
                            shouldContinue = combinedContinue
                        )
                    }
                } catch (t: Throwable) {
                    tripCircuitBreaker("rerank ${t.javaClass.simpleName}", t)
                    null
                }
            }
        } catch (t: Throwable) {
            tripCircuitBreaker("submit ${t.javaClass.simpleName}", t)
            return null
        }

        return try {
            future.get(timeoutMs.coerceAtLeast(10L), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            localCancel.set(true)
            null
        } catch (_: InterruptedException) {
            localCancel.set(true)
            Thread.currentThread().interrupt()
            null
        } catch (t: Throwable) {
            localCancel.set(true)
            Log.w(TAG, "ONNX rerank future failed; retaining Stage 1", t)
            null
        }
    }

    private fun scoreGroupOnExecutor(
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
            var score = runSingleScoreOnExecutor(env, session, inputs) ?: return null
            if (neutralVariant != null) {
                if (!shouldContinue()) return null
                val altInputs = RerankerCore.buildTensorInputs(context, neutralVariant, word, currentSpec)
                if (altInputs != null) {
                    val altScore = runSingleScoreOnExecutor(env, session, altInputs)
                    if (altScore != null && altScore > score) score = altScore
                }
            }
            out.add(score)
        }
        return out
    }

    private fun runSingleScoreOnExecutor(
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
            tripCircuitBreaker("run ${t.javaClass.simpleName}", t)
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
        try {
            ortExecutor.execute {
                try {
                    ortSession?.close()
                } catch (_: Throwable) {
                }
                ortSession = null
                spec = null
                if (stateRef.get() != LoadState.FAILED) {
                    stateRef.set(LoadState.NOT_STARTED)
                    initStarted.set(false)
                }
            }
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "OnnxReranker"
        private const val ASSET_DIR = "reranker"
        const val DEFAULT_TIMEOUT_MS = 80L
        private val REQUIRED_FILES = listOf("manifest.json", "vocab.json", "model.onnx", "model.onnx.data")
        internal val EXPECTED_INPUT_NAMES = listOf(
            "ids", "bases", "tones", "types", "positions",
            "mask", "proj_pos", "target_node", "target_ids"
        )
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
