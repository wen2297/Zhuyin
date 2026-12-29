package com.zhuyin9grid.ime

/**
 * In-memory latency diagnostics: durations only, never input content.
 *
 * The API accepts just (stage, microseconds) so typed text, candidates or
 * host-app identity cannot be recorded even by accident. Samples live in
 * fixed ring buffers (no allocation on the typing path beyond the call),
 * are never written to disk or backed up, and vanish with the process.
 * Aggregation (sorting for percentiles) happens only when the user opens
 * the settings page or copies the report.
 */
object LatencyRecorder {

    enum class Stage(val label: String) {
        QUERY_TOTAL("query_total"),
        EXACT("exact"),
        VITERBI("viterbi"),
        PARTIAL("partial"),
        PREFIX("prefix"),
        INITIALS_ORDER("initials_order"),
        FINALIZE("finalize"),
        FUZZY("fuzzy"),
        RENDER("render"),
        SWITCH_MODE("switch_mode"),
        STARTUP("startup"),
        DICTIONARY_READY("dictionary_ready")
    }

    private const val CAPACITY = 256

    @Volatile
    var enabled: Boolean = true

    private val buffers = Array(Stage.entries.size) { LongArray(CAPACITY) }
    private val heads = IntArray(Stage.entries.size)
    private val counts = IntArray(Stage.entries.size)

    /** Record one duration. Cheap: one array write under a short lock. */
    fun record(stage: Stage, durationUs: Long) {
        if (!enabled || durationUs < 0) return
        synchronized(buffers) {
            val i = stage.ordinal
            buffers[i][heads[i]] = durationUs
            heads[i] = (heads[i] + 1) % CAPACITY
            if (counts[i] < CAPACITY) counts[i]++
        }
    }

    fun recordNs(stage: Stage, startedNs: Long) {
        record(stage, (System.nanoTime() - startedNs) / 1_000)
    }

    /** Engine stage-timing callback adapter (stage name -> enum). */
    fun recordEngineStage(name: String, durationUs: Long) {
        val stage = when (name) {
            "exact" -> Stage.EXACT
            "viterbi" -> Stage.VITERBI
            "partial" -> Stage.PARTIAL
            "prefix" -> Stage.PREFIX
            "initials+order" -> Stage.INITIALS_ORDER
            "finalize" -> Stage.FINALIZE
            "fuzzy" -> Stage.FUZZY
            else -> return
        }
        record(stage, durationUs)
    }

    data class Summary(val n: Int, val p50Us: Long, val p95Us: Long, val maxUs: Long)

    fun summary(stage: Stage): Summary {
        val samples = synchronized(buffers) {
            val i = stage.ordinal
            buffers[i].copyOf(counts[i])
        }
        if (samples.isEmpty()) return Summary(0, 0, 0, 0)
        samples.sort()
        return Summary(
            n = samples.size,
            p50Us = percentile(samples, 50),
            p95Us = percentile(samples, 95),
            maxUs = samples[samples.size - 1]
        )
    }

    /** Nearest-rank percentile over an ascending-sorted array. */
    internal fun percentile(sorted: LongArray, pct: Int): Long {
        require(sorted.isNotEmpty())
        val rank = ((pct / 100.0) * sorted.size).let {
            val ceil = kotlin.math.ceil(it).toInt()
            ceil.coerceIn(1, sorted.size)
        }
        return sorted[rank - 1]
    }

    fun clear() {
        synchronized(buffers) {
            heads.fill(0)
            counts.fill(0)
        }
    }

    /**
     * Plain-text report of numbers only. Stage rows with no samples are
     * shown as n=0 so missing stages are visible instead of silent.
     */
    fun buildReport(): String {
        val sb = StringBuilder()
        sb.append("Zhuyin latency report (ms, durations only, no input content)\n")
        for (stage in Stage.entries) {
            val s = summary(stage)
            sb.append(stage.label)
                .append(" n=").append(s.n)
                .append(" p50=").append(formatMs(s.p50Us))
                .append(" p95=").append(formatMs(s.p95Us))
                .append(" max=").append(formatMs(s.maxUs))
                .append('\n')
        }
        return sb.toString().trimEnd()
    }

    private fun formatMs(us: Long): String =
        String.format(java.util.Locale.US, "%.2f", us / 1000.0)
}
