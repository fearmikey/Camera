package com.fearmikey.camera.ui.camera

import com.fearmikey.camera.domain.model.CapturePhase
import com.fearmikey.camera.domain.model.CaptureStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NightCountdownTest {

    /** Runs the countdown at 60 fps against an estimate that is [estimateAt] ms from 0 at time t. */
    private fun run(start: Float, estimateAt: (Float) -> Float, durationMs: Float): List<Float> {
        val shown = mutableListOf(start)
        var t = 0f
        while (t < durationMs) {
            t += 16f
            shown += countdownStep(shown.last(), estimateAt(t).coerceAtLeast(0f), 16f)
        }
        return shown
    }

    @Test
    fun followsAnEstimateThatMatches() {
        val shown = run(3000f, { 3000f - it }, 3000f)
        assertEquals(0f, shown.last(), 1f)
        assertEquals(1500f, shown[1500 / 16], 30f)
    }

    @Test
    fun neverGoesUpWhenTheEstimateGrows() {
        // Planned 2 s, but the measured pace says 3.5 s from 1 s in (the recording: 1s -> 2s).
        val shown = run(2000f, { t -> if (t < 1000f) 2000f - t else 4500f - t }, 4500f)
        assertTrue(shown.zipWithNext().all { (a, b) -> b <= a + 1e-3f })
        // It slows down and still ends with the burst.
        assertEquals(0f, shown.last(), 20f)
        assertTrue(shown[2000 / 16] > 300f)
    }

    @Test
    fun catchesUpWithAShorterEstimateAtLeastInRealTime() {
        val shown = run(3000f, { 1500f - it }, 1800f)
        // Within a tenth of a second of the estimate by its end, at zero soon after.
        assertTrue(shown[1500 / 16] < 100f)
        assertEquals(0f, shown.last(), 1f)
        assertTrue(shown.zipWithNext().all { (a, b) -> a - b >= 16f - 1e-3f || b == 0f })
    }

    @Test
    fun countsDownFromMeteringButNotWithoutAnEstimate() {
        assertTrue(CaptureStage(CapturePhase.METERING, 3000).countsDown())
        assertFalse(CaptureStage(CapturePhase.METERING).countsDown())
        assertTrue(CaptureStage(CapturePhase.EXPOSING, 100).countsDown())
        assertFalse(CaptureStage(CapturePhase.PROCESSING).countsDown())
        assertFalse(null.countsDown())
    }
}
