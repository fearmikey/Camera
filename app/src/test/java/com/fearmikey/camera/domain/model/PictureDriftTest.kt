package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class PictureDriftTest {
    private val fps = 30.0

    /** Feeds [seconds] of frames panning at [speedX], [speedY] long sides per second. */
    private fun PictureDrift.pan(speedX: Double, speedY: Double, seconds: Double) {
        repeat((seconds * fps).toInt()) {
            add(speedX / fps, speedY / fps, kotlin.math.hypot(speedX, speedY) / fps)
        }
    }

    @Test
    fun aShakingHandDoesNotAddUp() {
        // Held at 2x: the picture shakes back and forth by up to 0.02 long sides, 4 times a
        // second, for longer than a depth run and its rest. Its speed reaches 0.5 /s, which the
        // old running total of speed added up past LIMIT within a tenth of a second.
        val drift = PictureDrift()
        val atSubject = drift.mark
        var position = 0.0
        var farthest = 0.0
        for (i in 1..(5 * fps).toInt()) {
            val next = 0.02 * sin(2 * PI * 4.0 * i / fps)
            drift.add(next - position, 0.5 * (next - position), kotlin.math.abs(next - position))
            position = next
            farthest = maxOf(farthest, PictureDrift.distance(drift.mark, atSubject))
        }
        assertTrue("never farther than the shake: $farthest", farthest < PictureDrift.LIMIT)
        assertTrue(PictureDrift.fits(drift.mark, atSubject))
        assertTrue(PictureDrift.sameScene(drift.mark, atSubject))
    }

    @Test
    fun slowPanUnderTheMovementThresholdRetiresTheSubject() {
        // A pan at 0.1 /s never counts as moving (MOTION_START 0.15), so the rule before
        // PictureDrift trusted a depth subject for its whole life (up to 3 s = 0.3 frame widths off).
        val drift = PictureDrift()
        val atSubject = drift.mark
        var frames = 0
        while (PictureDrift.fits(drift.mark, atSubject)) {
            drift.add(0.1 / fps, 0.0, 0.1 / fps)
            frames++
        }
        val seconds = frames / fps
        assertTrue("retired after $seconds s", seconds < 0.5)
        // The picture really moved LIMIT by then: close to the overlay's soft edge, not 0.3.
        assertEquals(PictureDrift.LIMIT, 0.1 * seconds, 0.01)
    }

    @Test
    fun aDiagonalPanCountsItsLength() {
        val drift = PictureDrift()
        val atSubject = drift.mark
        drift.pan(0.03, 0.04, 1.0) // 0.05 long sides along the diagonal
        assertEquals(0.05, PictureDrift.distance(drift.mark, atSubject), 1e-9)
        assertFalse(PictureDrift.fits(drift.mark, atSubject))
    }

    @Test
    fun aSubjectFitsAgainWhenThePictureComesBack() {
        // Nudged off and back (a jolt the hand corrects): the overlay is in place again.
        val drift = PictureDrift()
        val atSubject = drift.mark
        drift.pan(0.3, 0.0, 0.2)
        assertFalse(PictureDrift.fits(drift.mark, atSubject))
        drift.pan(-0.3, 0.0, 0.2)
        assertTrue(PictureDrift.fits(drift.mark, atSubject))
    }

    @Test
    fun aNewSubjectStartsFromItsOwnFrame() {
        val drift = PictureDrift()
        val atFirst = drift.mark
        drift.pan(0.2, 0.0, 1.0) // far past LIMIT
        val atNewSubject = drift.mark
        assertFalse(PictureDrift.fits(drift.mark, atFirst))
        assertTrue(PictureDrift.fits(drift.mark, atNewSubject))
        drift.pan(0.05, 0.0, 0.5) // a little more pan: 0.025 < LIMIT
        assertTrue(PictureDrift.fits(drift.mark, atNewSubject))
    }

    @Test
    fun turningToAnotherSubjectIsAnotherScene() {
        val drift = PictureDrift()
        val atSubject = drift.mark
        drift.pan(0.3, 0.0, 0.2) // 0.06: the subject no longer fits, still the same scene
        assertFalse(PictureDrift.fits(drift.mark, atSubject))
        assertTrue(PictureDrift.sameScene(drift.mark, atSubject))
        drift.pan(0.3, 0.0, 0.5) // 0.21 in all: aimed at something else
        assertFalse(PictureDrift.sameScene(drift.mark, atSubject))
    }

    @Test
    fun movementThatCouldNotBeFollowedCountsInFull() {
        // A jump too fast to measure has no direction: its size counts, and never cancels.
        val drift = PictureDrift()
        val atSubject = drift.mark
        drift.add(Double.NaN, Double.NaN, 0.03)
        drift.add(Double.NaN, Double.NaN, 0.03)
        assertEquals(0.06, PictureDrift.distance(drift.mark, atSubject), 1e-12)
        assertFalse(PictureDrift.fits(drift.mark, atSubject))
        // Coming back slowly does not undo it.
        drift.pan(-0.1, 0.0, 0.5)
        assertFalse(PictureDrift.fits(drift.mark, atSubject))
    }

    @Test
    fun ignoresBadSamples() {
        val drift = PictureDrift()
        drift.add(Double.NaN, 0.0, Double.NaN)
        drift.add(0.0, Double.POSITIVE_INFINITY, -1.0)
        assertEquals(PictureDrift.Mark(), drift.mark)
    }
}
