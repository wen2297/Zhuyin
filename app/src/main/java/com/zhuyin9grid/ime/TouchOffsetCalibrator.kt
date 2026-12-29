package com.zhuyin9grid.ime

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import kotlin.math.abs

/**
 * Pure-JVM per-key thumb touch-offset estimator using exponential moving average (EMA).
 * Tracks `(offsetX, offsetY)` in dp keyed by `"$modeKey:$keyId"` (e.g. `"41鍵:0"`).
 */
class TouchOffsetModel(
    private val alpha: Float = ALPHA,
    private val maxAcceptableDeltaDp: Float = MAX_ACCEPTABLE_DELTA_DP,
    private val maxOffsetDp: Float = MAX_OFFSET_DP
) {
    private val lock = Any()
    private val offsets = HashMap<String, FloatArray>()

    fun recordSample(modeKey: String, keyId: String, dxDp: Float, dyDp: Float): Boolean {
        if (!dxDp.isFinite() || !dyDp.isFinite()) return false
        if (abs(dxDp) > maxAcceptableDeltaDp || abs(dyDp) > maxAcceptableDeltaDp) return false
        val composite = compositeKey(modeKey, keyId)
        synchronized(lock) {
            val pair = offsets.getOrPut(composite) { FloatArray(2) }
            val keep = 1f - alpha
            pair[0] = (pair[0] * keep + dxDp * alpha).coerceIn(-maxOffsetDp, maxOffsetDp)
            pair[1] = (pair[1] * keep + dyDp * alpha).coerceIn(-maxOffsetDp, maxOffsetDp)
        }
        return true
    }

    fun getOffsetDp(modeKey: String, keyId: String): Pair<Float, Float> {
        val composite = compositeKey(modeKey, keyId)
        synchronized(lock) {
            val pair = offsets[composite] ?: return ZERO_OFFSET
            return pair[0] to pair[1]
        }
    }

    fun getAllOffsetsPxForMode(modeKey: String, density: Float): Map<String, Pair<Float, Float>> {
        val prefix = "$modeKey:"
        synchronized(lock) {
            if (offsets.isEmpty()) return emptyMap()
            val out = HashMap<String, Pair<Float, Float>>()
            for ((k, v) in offsets) {
                if (!k.startsWith(prefix)) continue
                val keyId = k.substring(prefix.length)
                out[keyId] = (v[0] * density) to (v[1] * density)
            }
            return out
        }
    }

    fun exportSnapshot(): Map<String, Pair<Float, Float>> = synchronized(lock) {
        val out = HashMap<String, Pair<Float, Float>>(offsets.size)
        for ((k, v) in offsets) {
            out[k] = v[0] to v[1]
        }
        out
    }

    fun loadSnapshot(entries: Map<String, Pair<Float, Float>>) {
        synchronized(lock) {
            offsets.clear()
            for ((k, v) in entries) {
                offsets[k] = floatArrayOf(
                    v.first.coerceIn(-maxOffsetDp, maxOffsetDp),
                    v.second.coerceIn(-maxOffsetDp, maxOffsetDp)
                )
            }
        }
    }

    fun reset() {
        synchronized(lock) {
            offsets.clear()
        }
    }

    companion object {
        const val ALPHA: Float = 0.12f
        const val MAX_ACCEPTABLE_DELTA_DP: Float = 16f
        const val MAX_OFFSET_DP: Float = 7f
        private val ZERO_OFFSET = 0f to 0f

        fun compositeKey(modeKey: String, keyId: String): String = "$modeKey:$keyId"
    }
}

/**
 * Device-local personal thumb touch-offset calibrator backed by a dedicated private
 * SharedPreferences file (`zhuyin9grid_touch_offset`) excluded from cloud backup.
 *
 * Writes are debounced by [SAVE_DEBOUNCE_MS] (2s) on a background handler/executor so
 * per-keystroke input never hits disk on the main thread.
 */
class TouchOffsetCalibrator(context: Context) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val model = TouchOffsetModel()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val savePending = java.util.concurrent.atomic.AtomicBoolean(false)
    private val saveRunnable = Runnable {
        savePending.set(false)
        Thread({ flushToDiskSync() }, "TouchOffsetSave").apply {
            isDaemon = true
            start()
        }
    }

    init {
        loadFromDisk()
    }

    fun recordSample(modeKey: String, keyId: String, dxDp: Float, dyDp: Float) {
        if (model.recordSample(modeKey, keyId, dxDp, dyDp)) {
            scheduleSave()
        }
    }

    fun getOffsetDp(modeKey: String, keyId: String): Pair<Float, Float> =
        model.getOffsetDp(modeKey, keyId)

    fun getAllOffsetsPxForMode(modeKey: String, density: Float): Map<String, Pair<Float, Float>> =
        model.getAllOffsetsPxForMode(modeKey, density)

    fun reset() {
        mainHandler.removeCallbacks(saveRunnable)
        savePending.set(false)
        model.reset()
        prefs.edit().clear().apply()
    }

    fun flushPendingSave() {
        mainHandler.removeCallbacks(saveRunnable)
        if (savePending.getAndSet(false)) {
            flushToDiskSync()
        }
    }

    private fun scheduleSave() {
        if (savePending.compareAndSet(false, true)) {
            mainHandler.postDelayed(saveRunnable, SAVE_DEBOUNCE_MS)
        }
    }

    private fun loadFromDisk() {
        val loaded = HashMap<String, Pair<Float, Float>>()
        for ((k, raw) in prefs.all) {
            val s = raw as? String ?: continue
            val sep = s.indexOf(',')
            if (sep <= 0 || sep >= s.lastIndex) continue
            val ox = s.substring(0, sep).toFloatOrNull() ?: continue
            val oy = s.substring(sep + 1).toFloatOrNull() ?: continue
            loaded[k] = ox to oy
        }
        model.loadSnapshot(loaded)
    }

    private fun flushToDiskSync() {
        val snap = model.exportSnapshot()
        val editor = prefs.edit().clear()
        for ((k, v) in snap) {
            editor.putString(k, "${v.first},${v.second}")
        }
        editor.apply()
    }

    companion object {
        const val PREFS_NAME = "zhuyin9grid_touch_offset"
        private const val SAVE_DEBOUNCE_MS = 2000L
    }
}
