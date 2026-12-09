package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomBurstTest {

    private val on = UserPreferences(zoomEnhance = true)

    @Test
    fun appliesOnlyWhereZoomEnhanceWould() {
        assertTrue(ZoomBurst.applies(on, isFrontCamera = false, CapturePipeline.PHOTO, digitalZoom = 2f))
        assertTrue(ZoomBurst.applies(on, isFrontCamera = false, CapturePipeline.PHOTO, digitalZoom = 6f))
        // Not far enough past the lens, switch off, front camera, other pipelines, full resolution.
        assertFalse(ZoomBurst.applies(on, isFrontCamera = false, CapturePipeline.PHOTO, digitalZoom = 1.9f))
        assertFalse(ZoomBurst.applies(UserPreferences(zoomEnhance = false), false, CapturePipeline.PHOTO, 6f))
        assertFalse(ZoomBurst.applies(on.copy(zoomEnhanceSupport = FeatureSupport.UNAVAILABLE), false, CapturePipeline.PHOTO, 6f))
        assertFalse(ZoomBurst.applies(on, isFrontCamera = true, CapturePipeline.PHOTO, digitalZoom = 6f))
        assertFalse(ZoomBurst.applies(on, isFrontCamera = false, CapturePipeline.HDR, digitalZoom = 6f))
        assertFalse(ZoomBurst.applies(on, isFrontCamera = false, CapturePipeline.NIGHT, digitalZoom = 6f))
        assertFalse(ZoomBurst.applies(on.copy(resolution = ResolutionMode.MP_50), false, CapturePipeline.PHOTO, 6f))
        // The flash may fire (CameraX only) or manual controls are open: a single photo.
        assertFalse(ZoomBurst.applies(on.copy(lightMode = LightMode.FLASH), false, CapturePipeline.PHOTO, 6f))
        assertFalse(ZoomBurst.applies(on.copy(lightMode = LightMode.AUTO_FLASH), false, CapturePipeline.PHOTO, 6f))
        assertTrue(ZoomBurst.applies(on.copy(lightMode = LightMode.NONE), false, CapturePipeline.PHOTO, 6f))
        assertFalse(ZoomBurst.applies(on, false, CapturePipeline.PHOTO, 6f, manualControls = true))
    }

    @Test
    fun gridHoldsTwiceTheRealDetailWithinTheMemoryCap() {
        // 6x past the lens: a sixth of the width is real detail, the grid holds twice that.
        val p6 = ZoomBurst.plan(4000, 3000, digitalZoom = 6f, zoomRatio = 30f, cameraMaxZoom = 30f)
        assertEquals(1333, p6.gridWidth)
        assertEquals(1000, p6.gridHeight)
        assertEquals(1333L * 1000, p6.streamMaxPixels)
        // 4x: twice the detail would be 3 MP, over the cap.
        val p4 = ZoomBurst.plan(4000, 3000, digitalZoom = 4f, zoomRatio = 20f, cameraMaxZoom = 30f)
        assertTrue(p4.gridWidth.toLong() * p4.gridHeight <= ZoomBurst.MAX_GRID_PIXELS)
        assertEquals(1632, p4.gridWidth)
        assertEquals(1f, p6.crop)
        assertEquals(ZoomBurst.FRAMES, p6.frames)
        val p8 = ZoomBurst.plan(4000, 3000, digitalZoom = 8f, zoomRatio = 8f, cameraMaxZoom = 30f)
        assertEquals(1000, p8.gridWidth)
        assertEquals(750, p8.gridHeight)
        // 2x: the whole frame would be real detail x 2 > the frame; capped at MAX_GRID_PIXELS.
        val p2 = ZoomBurst.plan(4000, 3000, digitalZoom = 2f, zoomRatio = 2f, cameraMaxZoom = 30f)
        assertTrue(p2.gridWidth.toLong() * p2.gridHeight <= ZoomBurst.MAX_GRID_PIXELS)
        assertEquals(4f / 3f, p2.gridWidth.toFloat() / p2.gridHeight, 0.01f)
    }

    @Test
    fun zoomPastTheCameraCropsTheFrames() {
        // 50x on a camera whose zoom control stops at 30x: the frames' middle 1/1.67.
        val p = ZoomBurst.plan(4000, 3000, digitalZoom = 10f, zoomRatio = 50f, cameraMaxZoom = 30f)
        assertEquals(50f / 30f, p.crop, 0.001f)
        // The stream is larger by the crop, so the cropped middle still fills the grid.
        val expected = p.gridWidth.toLong() * p.gridHeight * 50 * 50 / (30 * 30)
        assertTrue(kotlin.math.abs(expected - p.streamMaxPixels) <= 2L)
    }

    @Test
    fun framesGetShorterWithZoom() {
        assertEquals(6_600_000L, ZoomBurst.maxExposureNs(10f, hasOis = true))
        assertEquals(1_100_000L, ZoomBurst.maxExposureNs(30f, hasOis = false))
        assertEquals(ZoomBurst.MIN_EXPOSURE_NS, ZoomBurst.maxExposureNs(100f, hasOis = false))
        assertEquals(ZoomBurst.MAX_EXPOSURE_1X_OIS_NS, ZoomBurst.maxExposureNs(0.5f, hasOis = true))
    }

    @Test
    fun exposureKeepsTheMeteredBrightness() {
        // 1/50 s at ISO 100 metered, 5 ms allowed: ISO 400.
        val bright = ZoomBurst.exposure(20_000_000L, 100, 5_000_000L, 50..3200, 10_000L..500_000_000L)
        assertEquals(5_000_000L, bright.exposureNs)
        assertEquals(400, bright.iso)
        // Already short enough: unchanged.
        val short = ZoomBurst.exposure(2_000_000L, 200, 5_000_000L, 50..3200, 10_000L..500_000_000L)
        assertEquals(2_000_000L, short.exposureNs)
        assertEquals(200, short.iso)
        // ISO runs out: the frame gets longer instead of darker.
        val dim = ZoomBurst.exposure(33_000_000L, 3000, 5_000_000L, 50..3200, 10_000L..500_000_000L)
        assertEquals(3200, dim.iso)
        assertEquals(30_937_500L, dim.exposureNs)
    }

    @Test
    fun mergedBurstGetsALargerNetworkInputAndLessDenoise() {
        val specs = DeviceSpecs(12_000_000_000L, 8, 33, false)
        val base = ZoomEnhance.plan(
            4000, 3000, zoomRatio = 20f, lensStops = listOf(1f, 5f), ZoomEnhanceDetail.MAX, ZoomEnhanceDenoise.AUTO, iso = 1600, specs,
        )!!
        assertEquals(1000, base.inputWidth)
        assertEquals(ZoomEnhance.autoDenoise(1600), base.denoise)
        val burst = ZoomBurst.enhancePlan(base, 4000, 3000, 2000, 1.5f, mergedFrames = 8, iso = 1600, ZoomEnhanceDenoise.AUTO)
        // 1.5 x 1000 = 1500 wide is over the 1 MP budget: 1155 x 866.
        assertEquals(1155, burst.inputWidth)
        assertEquals(866, burst.inputHeight)
        // Eight frames: the noise of ISO 200, a lighter Auto denoise.
        assertEquals(ZoomEnhance.autoDenoise(200), burst.denoise)
        assertTrue(burst.denoise < base.denoise)
        // A fixed denoise setting stays; a small grid caps the input; never below the single input.
        val fixed = ZoomBurst.enhancePlan(base, 4000, 3000, 1050, 1.5f, 8, 1600, ZoomEnhanceDenoise.HIGH)
        assertEquals(base.denoise, fixed.denoise)
        assertEquals(1050, fixed.inputWidth)
        val one = ZoomBurst.enhancePlan(base, 4000, 3000, 2000, 1f, 1, 1600, ZoomEnhanceDenoise.AUTO)
        assertEquals(base.inputWidth, one.inputWidth)
        assertEquals(base.denoise, one.denoise)
    }

    @Test
    fun mergedIsoFollowsTheFrameCount() {
        assertEquals(100, ZoomBurst.mergedIso(800, 8))
        assertEquals(800, ZoomBurst.mergedIso(800, 0))
        assertNull(ZoomBurst.mergedIso(null, 8))
    }
}
