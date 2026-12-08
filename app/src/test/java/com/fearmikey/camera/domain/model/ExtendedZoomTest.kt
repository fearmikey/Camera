package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ExtendedZoomTest {

    @Test
    fun rearPhotoExtendsThePixels30xTo100x() {
        assertEquals(100f, ExtendedZoom.maxRatio(CameraMode.PHOTO, false, 30f))
    }

    @Test
    fun shorterCamerasGetAboutThreeAndAThirdTimesTheirMaximum() {
        assertEquals(33f, ExtendedZoom.maxRatio(CameraMode.PHOTO, false, 10f))
        assertEquals(27f, ExtendedZoom.maxRatio(CameraMode.PHOTO, false, 8f))
        // Never past 100x, even on a camera that already zooms far.
        assertEquals(100f, ExtendedZoom.maxRatio(CameraMode.PHOTO, false, 60f))
        // A camera that zooms past 100x by itself keeps its own range.
        assertEquals(120f, ExtendedZoom.maxRatio(CameraMode.PHOTO, false, 120f))
    }

    @Test
    fun otherModesAndTheFrontCameraKeepTheCameraMaximum() {
        assertEquals(30f, ExtendedZoom.maxRatio(CameraMode.VIDEO, false, 30f))
        assertEquals(30f, ExtendedZoom.maxRatio(CameraMode.NIGHT_SIGHT, false, 30f))
        assertEquals(30f, ExtendedZoom.maxRatio(CameraMode.PORTRAIT, false, 30f))
        assertEquals(8f, ExtendedZoom.maxRatio(CameraMode.PHOTO, true, 8f))
    }

    @Test
    fun presetsGainTheTopOfAnExtendedRange() {
        val pixel = listOf(0.5f, 1f, 2f, 5f)
        assertEquals(pixel + 100f, ExtendedZoom.presets(pixel, 30f, 100f))
        // Not extended: unchanged.
        assertEquals(pixel, ExtendedZoom.presets(pixel, 30f, 30f))
        // Too close to the longest preset to be worth a button.
        assertEquals(listOf(1f, 10f), ExtendedZoom.presets(listOf(1f, 10f), 10f, 15f))
        assertEquals(listOf(1f, 2f, 27f), ExtendedZoom.presets(listOf(1f, 2f), 8f, 27f))
    }

    @Test
    fun zoomSplitsIntoTheCamerasZoomAndAnExtraCrop() {
        assertEquals(20f, ExtendedZoom.hardwareRatio(20f, 30f))
        assertEquals(1f, ExtendedZoom.extraCrop(20f, 30f))
        assertEquals(1f, ExtendedZoom.extraCrop(30f, 30f))
        assertEquals(30f, ExtendedZoom.hardwareRatio(100f, 30f))
        assertEquals(100f / 30f, ExtendedZoom.extraCrop(100f, 30f), 1e-5f)
        // Unknown camera maximum: no crop, the camera gets the ratio.
        assertEquals(1f, ExtendedZoom.extraCrop(50f, 0f))
        assertEquals(50f, ExtendedZoom.hardwareRatio(50f, 0f))
    }

    @Test
    fun visibleTapsMapIntoTheUncroppedFrame() {
        assertEquals(0.5f, ExtendedZoom.visibleToFrame(0.5f, 2f))
        assertEquals(0.25f, ExtendedZoom.visibleToFrame(0f, 2f))
        assertEquals(0.75f, ExtendedZoom.visibleToFrame(1f, 2f))
        assertEquals(0.3f, ExtendedZoom.visibleToFrame(0.3f, 1f))
    }

    @Test
    fun cropBoxIsCenteredInsideTheViewfinderBox() {
        val box = FrameGeometry.Box(0, 500, 4000, 3000)
        assertEquals(box, ExtendedZoom.cropBox(box, 1f))
        val half = ExtendedZoom.cropBox(box, 2f)
        assertEquals(FrameGeometry.Box(1000, 1250, 2000, 1500), half)
        val pixel100 = ExtendedZoom.cropBox(FrameGeometry.Box(0, 0, 4000, 3000), 100f / 30f)
        assertEquals(1200, pixel100.width)
        assertEquals(900, pixel100.height)
        assertEquals(1400, pixel100.left)
        assertEquals(1050, pixel100.top)
    }

    @Test
    fun zoomEnhanceSeesTheWholeRatioSoItsInputShrinksToTheCrop() {
        // Pixel 10 Pro: 48 MP 5x telephoto, so the sensor-crop stop is 10x.
        val stops = listOf(1f, 2f, 5f, 10f)
        val specs = DeviceSpecs(12_000_000_000L, 8, 34, false)
        val plan = ZoomEnhance.plan(
            4000, 3000, 100f, stops, ZoomEnhanceDetail.MAX, ZoomEnhanceDenoise.MEDIUM, 100, specs,
        )!!
        assertEquals(10f, plan.digitalZoom)
        assertEquals(400, plan.inputWidth)
        assertEquals(300, plan.inputHeight)
    }
}
