package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewfinderExposureTest {

    private val max = ViewfinderExposure.MAX_SHUTTER_NS

    @Test
    fun fastShutter_isShownAsSet() {
        assertFalse(ViewfinderExposure.isSimulated(16_666_666L))
        assertFalse(ViewfinderExposure.isSimulated(max))
        val view = ViewfinderExposure.of(4_000_000L, 200, maxIso = 6400, maxBoost = 3199)
        assertEquals(4_000_000L, view.shutterNs)
        assertEquals(200, view.iso)
        assertEquals(null, view.boost)
    }

    @Test
    fun slowShutter_becomesGain() {
        assertTrue(ViewfinderExposure.isSimulated(500_000_000L))
        // 1/2 s at ISO 100 is 15x the viewfinder's 1/30 s.
        val view = ViewfinderExposure.of(500_000_000L, 100, maxIso = 6400, maxBoost = 3199)
        assertEquals(max, view.shutterNs)
        assertEquals(1500, view.iso)
        assertEquals(100, view.boost)
    }

    @Test
    fun pastTheIsoRange_theBoostTakesOver() {
        // 1 s at ISO 800: 30x = ISO 24000, of which the sensor does 6400.
        val view = ViewfinderExposure.of(1_000_000_000L, 800, maxIso = 6400, maxBoost = 3199)
        assertEquals(6400, view.iso)
        assertEquals(375, view.boost)
    }

    @Test
    fun withoutBoost_theViewfinderIsAsBrightAsTheSensorAllows() {
        val view = ViewfinderExposure.of(1_000_000_000L, 800, maxIso = 6400, maxBoost = null)
        assertEquals(6400, view.iso)
        assertEquals(null, view.boost)
        // A boost range of exactly "none" is no boost control either.
        assertEquals(null, ViewfinderExposure.of(1_000_000_000L, 800, maxIso = 6400, maxBoost = 100).boost)
    }

    @Test
    fun boost_staysInItsRange() {
        val view = ViewfinderExposure.of(1_000_000_000L, 6400, maxIso = 6400, maxBoost = 800)
        assertEquals(6400, view.iso)
        assertEquals(800, view.boost)
    }

    @Test
    fun isoNeverDropsBelowTheSetValue() {
        // A reported range below the set ISO must not darken the viewfinder.
        val view = ViewfinderExposure.of(66_666_666L, 3200, maxIso = 1600, maxBoost = null)
        assertEquals(3200, view.iso)
    }
}
