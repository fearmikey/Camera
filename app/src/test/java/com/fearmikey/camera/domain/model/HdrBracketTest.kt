package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HdrBracketTest {

    @Test
    fun mergeUsesWhateverArrived() {
        assertEquals(HdrBracket.Merge.FUSE, HdrBracket.mergeFor(3))
        assertEquals(HdrBracket.Merge.FUSE, HdrBracket.mergeFor(2)) // one bracket lost
        assertEquals(HdrBracket.Merge.SINGLE, HdrBracket.mergeFor(1))
        assertEquals(HdrBracket.Merge.NONE, HdrBracket.mergeFor(0))
    }

    @Test
    fun lostFramesCountTowardCompletion() {
        assertFalse(HdrBracket.allAccountedFor(2, 3))
        assertTrue(HdrBracket.allAccountedFor(3, 3))
        // A late image after a frame was already reported lost must not break the check.
        assertTrue(HdrBracket.allAccountedFor(4, 3))
    }

    @Test
    fun watchdogWaitsForManualExposuresOnly() {
        assertEquals(5_000L, HdrBracket.watchdogMs(manual = false, maxExposureNs = 250_000_000L, frames = 3))
        assertEquals(5_750L, HdrBracket.watchdogMs(manual = true, maxExposureNs = 250_000_000L, frames = 3))
    }

    @Test
    fun watchdogEndsWellBeforeTheCaptureTimeout() {
        // Camera2Provider.CAPTURE_TIMEOUT_MS is 30 s; the watchdog must merge long before it.
        assertTrue(HdrBracket.watchdogMs(manual = true, maxExposureNs = 250_000_000L, frames = 3) < 30_000L)
    }

    @Test
    fun fallbackSizeKeepsAspectAndStaysUnderTheLimit() {
        val size = HdrBracket.fallbackSize(3840, 2160)
        assertNotNull(size)
        val (w, h) = size!!
        assertTrue(w.toLong() * h <= HdrBracket.FALLBACK_PIXELS)
        assertEquals(3840.0 / 2160.0, w.toDouble() / h, 0.01)
    }

    @Test
    fun noFallbackSizeForFramesAlreadySmall() {
        assertNull(HdrBracket.fallbackSize(2000, 1500))
        assertNull(HdrBracket.fallbackSize(0, 0))
    }

    @Test
    fun fallbackFrameIsTheMiddleExposure() {
        assertEquals(1, HdrBracket.fallbackFrameIndex(3)) // -2 / 0 / +2 EV -> 0 EV
        assertEquals(1, HdrBracket.fallbackFrameIndex(2))
        assertEquals(0, HdrBracket.fallbackFrameIndex(1))
    }
}
