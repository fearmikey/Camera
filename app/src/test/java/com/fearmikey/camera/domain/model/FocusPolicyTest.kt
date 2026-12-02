package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class FocusPolicyTest {

    /** Viewing direction turned [degrees] away from straight ahead. */
    private fun turned(degrees: Float): FloatArray {
        val rad = Math.toRadians(degrees.toDouble())
        return floatArrayOf(sin(rad).toFloat(), 0f, cos(rad).toFloat())
    }

    private val ahead = turned(0f)

    @Test
    fun releaseAngle_narrowsWithZoom() {
        assertEquals(10f, FocusPolicy.releaseAngleDeg(1f), 1e-4f)
        assertEquals(5f, FocusPolicy.releaseAngleDeg(2f), 1e-4f)
    }

    @Test
    fun releaseAngle_isClampedAtBothEnds() {
        // 10x would be 1 degree: hand shake alone must not drop the hold.
        assertEquals(FocusPolicy.MIN_RELEASE_DEG, FocusPolicy.releaseAngleDeg(10f), 1e-4f)
        // Ultra-wide: 10 / 0.5 = 20 degrees is capped.
        assertEquals(FocusPolicy.MAX_RELEASE_DEG, FocusPolicy.releaseAngleDeg(0.5f), 1e-4f)
        // A bogus zoom never divides by zero.
        assertEquals(FocusPolicy.MAX_RELEASE_DEG, FocusPolicy.releaseAngleDeg(0f), 1e-4f)
    }

    @Test
    fun hold_survivesSmallTurns() {
        assertFalse(FocusPolicy.hasTurnedAway(ahead, ahead, zoom = 1f))
        assertFalse(FocusPolicy.hasTurnedAway(ahead, turned(8f), zoom = 1f))
        assertFalse(FocusPolicy.hasTurnedAway(ahead, turned(-8f), zoom = 1f))
    }

    @Test
    fun hold_dropsPastTheReleaseAngle() {
        assertTrue(FocusPolicy.hasTurnedAway(ahead, turned(12f), zoom = 1f))
        assertTrue(FocusPolicy.hasTurnedAway(ahead, turned(-12f), zoom = 1f))
    }

    @Test
    fun hold_dropsSoonerWhenZoomedIn() {
        // 4 degrees: kept at 1x (10 degree limit), dropped at 5x (2.5 degree limit).
        assertFalse(FocusPolicy.hasTurnedAway(ahead, turned(4f), zoom = 1f))
        assertTrue(FocusPolicy.hasTurnedAway(ahead, turned(4f), zoom = 5f))
        // Trembling at 5x keeps it.
        assertFalse(FocusPolicy.hasTurnedAway(ahead, turned(1f), zoom = 5f))
    }

    @Test
    fun ring_isHitNearItsCenterOnly() {
        assertTrue(FocusPolicy.isOnRing(0.5f, 0.5f, 0.5f, 0.5f))
        assertTrue(FocusPolicy.isOnRing(0.58f, 0.45f, 0.5f, 0.5f))
        assertFalse(FocusPolicy.isOnRing(0.7f, 0.5f, 0.5f, 0.5f))
        assertFalse(FocusPolicy.isOnRing(0.5f, 0.62f, 0.5f, 0.5f))
    }
}
