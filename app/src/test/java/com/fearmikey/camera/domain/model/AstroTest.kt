package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AstroTest {

    private val caps = AstroCapabilities(
        isoRange = 50..6400,
        exposureRangeNs = 10_000L..32_000_000_000L,
        manualSensor = true,
        raw = true,
        exactWhiteBalance = true,
        maxFocusDiopters = 10f,
        focusCalibrated = true,
    )

    @Test
    fun shutterDialKeepsTheSensorMaximum() {
        val stops = AstroStops.shutterStops(caps.exposureRangeNs)
        assertEquals(32_000_000_000L, stops.last())
        assertTrue(30_000_000_000L in stops)
        assertTrue(stops.zipWithNext().all { (a, b) -> a < b })
    }

    @Test
    fun shortExposureSensorsStillGetADial() {
        val stops = AstroStops.shutterStops(10_000L..666_000_000L)
        assertEquals(listOf(250_000_000L, 500_000_000L, 666_000_000L), stops)
    }

    @Test
    fun isoDialHonorsOddLimits() {
        val stops = AstroStops.isoStops(55..3550)
        assertEquals(55, stops.first())
        assertEquals(3550, stops.last())
        assertTrue(3200 in stops)
    }

    @Test
    fun configIsClampedToTheCamera() {
        val c = AstroConfig(iso = 51200, shutterNs = 60_000_000_000L, focusDiopters = 20f, kelvin = 12000)
            .clampedTo(caps.copy(raw = false))
        assertEquals(6400, c.iso)
        assertEquals(32_000_000_000L, c.shutterNs)
        assertEquals(10f, c.focusDiopters)
        assertEquals(AstroStops.KELVIN_MAX, c.kelvin)
        assertFalse(c.saveRaw)
    }

    @Test
    fun plannedDuration() {
        assertNull(AstroConfig(frames = 0).plannedDurationMs)
        assertEquals(100 * 21_000L, AstroConfig(frames = 100, shutterNs = 20_000_000_000L, gapMs = 1_000L).plannedDurationMs)
    }

    @Test
    fun formatting() {
        assertEquals("20s", AstroStops.formatShutter(20_000_000_000L))
        assertEquals("1.5s", AstroStops.formatShutter(1_500_000_000L))
        assertEquals("1/4s", AstroStops.formatShutter(250_000_000L))
        assertEquals("2m", AstroStops.formatShutter(120_000_000_000L))
        assertEquals("1h 05m", AstroStops.formatDuration(65 * 60_000L))
        assertEquals("∞", AstroStops.formatFocus(0f))
    }

    @Test
    fun nearestStopIsRatioBased() {
        val stops = listOf(100, 200, 400, 800)
        assertEquals(2, AstroStops.nearestIndex(stops, 300)) // 300 is closer to 400 than 200 in stops
        assertEquals(0, AstroStops.nearestIndex(stops, 10))
    }

    // --- white balance ------------------------------------------------------------------

    @Test
    fun chromaticityMatchesStandardIlluminants() {
        val (x65, y65) = KelvinWhiteBalance.chromaticity(6504.0)
        assertEquals(0.3127, x65, 0.002)
        assertEquals(0.3290, y65, 0.002)
        val (xa, ya) = KelvinWhiteBalance.chromaticity(2856.0)
        assertEquals(0.4476, xa, 0.002)
        assertEquals(0.4074, ya, 0.003)
    }

    @Test
    fun interpolationWeightIsClamped() {
        assertEquals(1.0, KelvinWhiteBalance.weight1(2000.0, 2856.0, 6504.0), 1e-9)
        assertEquals(0.0, KelvinWhiteBalance.weight1(9000.0, 2856.0, 6504.0), 1e-9)
        val mid = KelvinWhiteBalance.weight1(4000.0, 2856.0, 6504.0)
        assertTrue(mid in 0.4..0.7)
    }

    /** A made-up sensor: camera RGB = A * XYZ, slightly different at the two illuminants. */
    private val camA = doubleArrayOf(0.9, 0.3, -0.1, -0.2, 1.1, 0.15, 0.05, -0.1, 0.8)
    private val camD65 = doubleArrayOf(0.85, 0.32, -0.08, -0.25, 1.15, 0.12, 0.03, -0.12, 0.85)

    /** A forward matrix consistent with [cm] at a white: maps (1,1,1) to D50. */
    private fun forwardFor(cm: DoubleArray): DoubleArray {
        val base = KelvinWhiteBalance.inv(cm)!!
        val d50 = doubleArrayOf(0.96422, 1.0, 0.82521)
        // Scale columns so that base * k = D50 for k = inv(base) * D50.
        val k = KelvinWhiteBalance.mulVec(KelvinWhiteBalance.inv(base)!!, d50)
        return KelvinWhiteBalance.mul(base, KelvinWhiteBalance.diag(k))
    }

    private fun assertWhiteMapsToWhite(kelvin: Double, cal1: KelvinWhiteBalance.Calibration, cal2: KelvinWhiteBalance.Calibration?) {
        val r = KelvinWhiteBalance.solve(kelvin, cal1, cal2)
        assertNotNull(r)
        r!!
        assertEquals(1.0, r.gains[1], 1e-12)
        // What the sensor sees from a white surface under that light, through the same calibration path.
        val w1 = if (cal2 == null) 1.0 else KelvinWhiteBalance.weight1(kelvin, cal1.kelvin, cal2.kelvin)
        val cm = DoubleArray(9) { w1 * cal1.colorMatrix[it] + (1 - w1) * (cal2?.colorMatrix?.get(it) ?: cal1.colorMatrix[it]) }
        val (x, y) = KelvinWhiteBalance.chromaticity(kelvin)
        val neutral = KelvinWhiteBalance.mulVec(cm, KelvinWhiteBalance.xyToXyz(x, y))
        val balanced = DoubleArray(3) { neutral[it] * r.gains[it] }
        assertEquals(balanced[0], balanced[1], 1e-9)
        assertEquals(balanced[2], balanced[1], 1e-9)
        val rgb = KelvinWhiteBalance.mulVec(r.transform, balanced)
        rgb.forEach { assertEquals(1.0, it, 1e-3) }
    }

    @Test
    fun whiteBecomesNeutralWithForwardMatrices() {
        val cal1 = KelvinWhiteBalance.Calibration(2856.0, camA, forwardFor(camA), null)
        val cal2 = KelvinWhiteBalance.Calibration(6504.0, camD65, forwardFor(camD65), null)
        for (k in listOf(2500.0, 3200.0, 4000.0, 5500.0, 7500.0)) assertWhiteMapsToWhite(k, cal1, cal2)
    }

    @Test
    fun whiteBecomesNeutralWithoutForwardMatrices() {
        val cal1 = KelvinWhiteBalance.Calibration(2856.0, camA, null, null)
        val cal2 = KelvinWhiteBalance.Calibration(6504.0, camD65, null, null)
        for (k in listOf(2500.0, 4000.0, 6500.0)) assertWhiteMapsToWhite(k, cal1, cal2)
        assertWhiteMapsToWhite(4000.0, cal1, null)
    }

    @Test
    fun warmerLightNeedsMoreBlueGain() {
        val cal1 = KelvinWhiteBalance.Calibration(2856.0, camA, forwardFor(camA), null)
        val cal2 = KelvinWhiteBalance.Calibration(6504.0, camD65, forwardFor(camD65), null)
        val warm = KelvinWhiteBalance.solve(3000.0, cal1, cal2)!!
        val cool = KelvinWhiteBalance.solve(7000.0, cal1, cal2)!!
        assertTrue(warm.gains[2] / warm.gains[0] > cool.gains[2] / cool.gains[0])
    }

    @Test
    fun illuminantCodes() {
        assertEquals(2856.0, KelvinWhiteBalance.illuminantKelvin(17)!!, 0.0)
        assertEquals(6504.0, KelvinWhiteBalance.illuminantKelvin(21)!!, 0.0)
        assertNull(KelvinWhiteBalance.illuminantKelvin(255))
    }

    @Test
    fun vendorRangeExtendsTheShutterDial() {
        // Redmi Note 13 Pro 5G main camera: Camera2 says 1 s, the Qualcomm range 55.4 s.
        val c = caps.copy(exposureRangeNs = 83_456L..1_000_000_000L, extendedExposureMaxNs = 55_388_704_000L)
        assertEquals(55_388_704_000L, c.maxShutterNs)
        val stops = AstroStops.shutterStops(c.exposureRangeNs.first..c.maxShutterNs)
        assertTrue(30_000_000_000L in stops)
        assertEquals(55_388_704_000L, stops.last())
        assertFalse(c.isExtended(1_000_000_000L))
        assertTrue(c.isExtended(2_000_000_000L))
        assertEquals(55_388_704_000L, AstroConfig(shutterNs = 90_000_000_000L).clampedTo(c).shutterNs)
        assertEquals(20_000_000_000L, AstroConfig(shutterNs = 20_000_000_000L).clampedTo(c).shutterNs)
    }

    @Test
    fun withoutVendorRangeNothingIsExtended() {
        val c = caps.copy(exposureRangeNs = 83_456L..1_000_000_000L)
        assertFalse(c.isExtended(20_000_000_000L))
        assertEquals(1_000_000_000L, AstroConfig(shutterNs = 20_000_000_000L).clampedTo(c).shutterNs)
    }

    @Test
    fun presetFallbackFollowsTheTemperature() {
        assertEquals(AstroWbPreset.INCANDESCENT, AstroStops.presetFor(2800))
        assertEquals(AstroWbPreset.FLUORESCENT, AstroStops.presetFor(4000))
        assertEquals(AstroWbPreset.DAYLIGHT, AstroStops.presetFor(5500))
        assertEquals(AstroWbPreset.CLOUDY_DAYLIGHT, AstroStops.presetFor(6500))
    }

    @Test
    fun transformBecomesRationals() {
        val r = KelvinWhiteBalance.toRationals(doubleArrayOf(1.5, -0.25, 0.0, 0.0, 1.0, 0.0, 0.12346, 0.0, 2.0))
        assertEquals(18, r.size)
        assertEquals(15_000, r[0])
        assertEquals(KelvinWhiteBalance.RATIONAL_DENOMINATOR, r[1])
        assertEquals(-2_500, r[2])
        assertEquals(1_235, r[12]) // rounded to 4 decimal places
        assertTrue((1 until 18 step 2).all { r[it] == KelvinWhiteBalance.RATIONAL_DENOMINATOR })
    }

    // --- session state ------------------------------------------------------------------

    @Test
    fun sessionFollowsTheEngineEvents() {
        var s = AstroSessionState(AstroConfig(frames = 3), startedAtElapsedMs = 0L)
        s = s.after(AstroEvent.Started("DCIM/Astro/2026-12-07_2130", AstroConfig(frames = 3, iso = 800)))
        assertEquals("DCIM/Astro/2026-12-07_2130", s.folder)
        assertEquals(800, s.config.iso)
        s = s.after(AstroEvent.Exposing(1, 1_000L))
        assertEquals(AstroPhase.EXPOSING, s.phase)
        assertEquals(1, s.currentFrame)
        assertEquals(1_000L, s.exposureStartedAtElapsedMs)
        s = s.after(AstroEvent.Saved(1, "content://1", exposureNs = 20_000_000_000L, iso = 800))
        assertEquals(1, s.framesSaved)
        assertEquals(20_000_000_000L, s.lastExposureNs)
        s = s.after(AstroEvent.Waiting(5_000L))
        assertEquals(AstroPhase.WAITING, s.phase)
        assertEquals(5_000L, s.waitUntilElapsedMs)
        // A frame saved without metadata keeps the last known values.
        s = s.after(AstroEvent.Saved(2, "content://2"))
        assertEquals(2, s.framesSaved)
        assertEquals(800, s.lastIso)
    }

    @Test
    fun stoppingStaysStopping() {
        var s = AstroSessionState(AstroConfig(), startedAtElapsedMs = 0L, phase = AstroPhase.STOPPING)
        s = s.after(AstroEvent.Exposing(2, 10L))
        assertEquals(AstroPhase.STOPPING, s.phase)
        s = s.after(AstroEvent.Waiting(20L))
        assertEquals(AstroPhase.STOPPING, s.phase)
        s = s.after(AstroEvent.Saved(2, "content://2"))
        assertEquals(1, s.framesSaved)
    }

    // --- mode ---------------------------------------------------------------------------

    @Test
    fun astroIsItsOwnPhotoMode() {
        assertTrue(CameraMode.ASTRO in CameraModes.photo)
        assertEquals("Astro", CameraModes.label(CameraMode.ASTRO))
        val caps = ModeCapabilities.forMode(CameraMode.ASTRO, isFrontCamera = false, prefs = UserPreferences())
        assertEquals(CapturePipeline.ASTRO, caps.pipeline)
        assertTrue(caps.pipeline.usesCamera2)
        assertFalse(caps.pipeline.showsProcessingOverlay)
        // Its own panel: no flash, manual-controls row, QuickTake or macro.
        assertTrue(caps.lightModes.isEmpty())
        assertFalse(caps.supportsManualControls)
        assertFalse(caps.offersAdjustments)
        assertFalse(caps.supportsQuickTake)
        assertFalse(caps.showsMacro)
        // Night and Long exposure keep their own pipelines.
        assertEquals(CapturePipeline.NIGHT, ModeCapabilities.pipelineFor(CameraMode.NIGHT_SIGHT, false, UserPreferences()))
        assertEquals(CapturePipeline.LONG_EXPOSURE, ModeCapabilities.pipelineFor(CameraMode.LONG_EXPOSURE, false, UserPreferences()))
    }
}
