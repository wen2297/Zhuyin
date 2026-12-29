package com.zhuyin9grid.ime

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.random.Random

class LatencyRecorderTest {

    @Before
    fun setUp() {
        LatencyRecorder.enabled = true
        LatencyRecorder.clear()
    }

    @After
    fun tearDown() {
        LatencyRecorder.clear()
        LatencyRecorder.enabled = true
    }

    @Test
    fun emptySummaryAndReportShowZeroSamples() {
        val s = LatencyRecorder.summary(LatencyRecorder.Stage.QUERY_TOTAL)
        assertEquals(0, s.n)
        assertTrue(LatencyRecorder.buildReport().contains("query_total n=0"))
    }

    @Test
    fun percentilesAreOrderedForRandomSamples() {
        val random = Random(42)
        repeat(500) {
            LatencyRecorder.record(
                LatencyRecorder.Stage.RENDER,
                random.nextLong(0, 50_000)
            )
        }
        val s = LatencyRecorder.summary(LatencyRecorder.Stage.RENDER)
        assertEquals(256, s.n) // ring capacity caps retained samples
        assertTrue(s.p50Us <= s.p95Us)
        assertTrue(s.p95Us <= s.maxUs)
    }

    @Test
    fun ringBufferKeepsOnlyMostRecentSamples() {
        repeat(300) { LatencyRecorder.record(LatencyRecorder.Stage.EXACT, it.toLong()) }
        val s = LatencyRecorder.summary(LatencyRecorder.Stage.EXACT)
        assertEquals(256, s.n)
        assertEquals(299L, s.maxUs)
        // Oldest retained is 44 (300-256), so p50 must be >= 44.
        assertTrue(s.p50Us >= 44L)
    }

    @Test
    fun disabledRecorderRecordsNothingAndClearEmpties() {
        LatencyRecorder.record(LatencyRecorder.Stage.FUZZY, 1_000)
        assertEquals(1, LatencyRecorder.summary(LatencyRecorder.Stage.FUZZY).n)
        LatencyRecorder.clear()
        assertEquals(0, LatencyRecorder.summary(LatencyRecorder.Stage.FUZZY).n)
        LatencyRecorder.enabled = false
        LatencyRecorder.record(LatencyRecorder.Stage.FUZZY, 1_000)
        assertEquals(0, LatencyRecorder.summary(LatencyRecorder.Stage.FUZZY).n)
    }

    @Test
    fun engineStageNamesMapAndUnknownStagesAreIgnored() {
        LatencyRecorder.recordEngineStage("exact", 100)
        LatencyRecorder.recordEngineStage("initials+order", 200)
        LatencyRecorder.recordEngineStage("no-such-stage", 300)
        assertEquals(1, LatencyRecorder.summary(LatencyRecorder.Stage.EXACT).n)
        assertEquals(1, LatencyRecorder.summary(LatencyRecorder.Stage.INITIALS_ORDER).n)
        val report = LatencyRecorder.buildReport()
        assertTrue(report.contains("exact n=1"))
        assertTrue(report.contains("no input content"))
    }

    @Test
    fun negativeDurationsAreRejected() {
        LatencyRecorder.record(LatencyRecorder.Stage.VITERBI, -5)
        assertEquals(0, LatencyRecorder.summary(LatencyRecorder.Stage.VITERBI).n)
    }
}
