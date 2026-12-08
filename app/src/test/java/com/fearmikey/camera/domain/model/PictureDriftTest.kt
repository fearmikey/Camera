package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PictureDriftTest {
    private val fps = 30.0

    /** Feeds [seconds] of frames at a constant measured [speed]; returns the drift added. */
    private fun PictureDrift.run(speed: Double, seconds: Double): Double {
        val start = total
        repeat((seconds * fps).toInt()) { add(speed, 1 / fps) }
        return total - start
    }

    @Test
    fun stillHandJitterNeverAddsUp() {
        val drift = PictureDrift()
        // Held still: 0.01 to 0.03 frame long sides per second, for longer than a depth run rests.
        drift.run(0.01, 5.0)
        drift.run(PictureDrift.FLOOR, 5.0)
        assertEquals(0.0, drift.total, 1e-12)
        assertTrue(PictureDrift.fits(drift.total, 0.0))
    }

    @Test
    fun slowPanUnderTheMovementThresholdRetiresTheSubject() {
        // A pan at 0.1 /s never counts as moving (MOTION_START 0.15), so the old rule trusted
        // a depth subject for its whole life (up to 3 s = 0.3 frame widths off).
        val drift = PictureDrift()
        val atSubject = drift.total
        var frames = 0
        while (PictureDrift.fits(drift.total, atSubject)) {
            drift.add(0.1, 1 / fps)
            frames++
        }
        val seconds = frames / fps
        assertTrue("retired after $seconds s", seconds < 0.7)
        // The picture really moved about 0.1 * seconds by then: close to the soft edge, not 0.3.
        assertTrue(0.1 * seconds < 0.07)
    }

    @Test
    fun aNewSubjectStartsFromItsOwnFrame() {
        val drift = PictureDrift()
        drift.run(0.2, 1.0) // far past LIMIT
        val atNewSubject = drift.total
        assertFalse(PictureDrift.fits(drift.total, 0.0))
        assertTrue(PictureDrift.fits(drift.total, atNewSubject))
        drift.run(0.05, 0.5) // a little more pan: 0.02 * 0.5 = 0.01 < LIMIT
        assertTrue(PictureDrift.fits(drift.total, atNewSubject))
    }

    @Test
    fun ignoresBadSamples() {
        val drift = PictureDrift()
        drift.add(1.0, 0.0)
        drift.add(1.0, -1.0)
        drift.add(Double.NaN, 0.1)
        assertEquals(0.0, drift.total, 0.0)
    }
}
