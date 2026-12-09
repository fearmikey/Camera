package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ZoomPolicyTest {

    private val pixelRearPresets = listOf(0.5f, 1f, 2f, 5f)
    private val wideSelfiePresets = listOf(1f, 1f / 0.7f)

    @Test
    fun rearPortraitStartsAt2xWith1xAnd2xAndPinchTo3x() {
        val p = ZoomPolicy.forMode(CameraMode.PORTRAIT, false, 0.5f, 30f, pixelRearPresets, 1f)
        assertEquals(listOf(1f, 2f), p.presets)
        assertEquals(2f, p.defaultRatio)
        assertEquals(1f, p.min)
        assertEquals(3f, p.max)
        assertEquals(1f, p.clamp(0.5f))
        assertEquals(3f, p.clamp(5f))
    }

    @Test
    fun rearPortraitOnACameraWithoutMuchZoomStaysInRange() {
        val p = ZoomPolicy.forMode(CameraMode.PORTRAIT, false, 1f, 1.5f, listOf(1f), 1f)
        assertEquals(listOf(1f), p.presets)
        assertEquals(1.5f, p.defaultRatio)
        assertEquals(1.5f, p.max)
    }

    @Test
    fun frontPortraitOnWideSelfieCameraStartsAtPoint7AndPinchesTo2Point9Label() {
        val p = ZoomPolicy.forMode(CameraMode.PORTRAIT, true, 1f, 8f, wideSelfiePresets, 0.7f)
        assertEquals(wideSelfiePresets, p.presets)
        assertEquals(1f, p.defaultRatio) // full view, labeled .7x
        assertEquals(2.9f, p.max * 0.7f, 0.001f)
    }

    @Test
    fun frontPortraitIsCappedByTheCamera() {
        val p = ZoomPolicy.forMode(CameraMode.PORTRAIT, true, 1f, 2f, wideSelfiePresets, 0.7f)
        assertEquals(2f, p.max)
    }

    @Test
    fun otherRearModesUseTheCameraRangeAndEndTheRowAtTwiceTheLongestLens() {
        val p = ZoomPolicy.forMode(CameraMode.VIDEO, false, 0.5f, 30f, pixelRearPresets, 1f)
        assertEquals(pixelRearPresets + 10f, p.presets)
        assertEquals(1f, p.defaultRatio)
        assertEquals(0.5f, p.min)
        assertEquals(30f, p.max)
    }

    @Test
    fun rearPhotoPinchesTo100xButTheRowEndsAtTwiceTheLongestLens() {
        val p = ZoomPolicy.forMode(CameraMode.PHOTO, false, 0.5f, 30f, pixelRearPresets, 1f)
        assertEquals(pixelRearPresets + 10f, p.presets)
        assertEquals(1f, p.defaultRatio)
        assertEquals(0.5f, p.min)
        assertEquals(100f, p.max)
    }

    @Test
    fun theTopPresetFollowsThePhonesLongestLens() {
        // No telephoto: the longest lens is the main one, and its 2x crop is already the last button.
        assertEquals(1f, ZoomPolicy.longestLens(listOf(0.6f, 1f, 2f)))
        assertEquals(listOf(0.6f, 1f, 2f), ZoomPolicy.rearPresets(listOf(0.6f, 1f, 2f), 27f))
        // A 3x telephoto: 6. A 3x and a 10x: 20.
        assertEquals(listOf(0.6f, 1f, 2f, 3f, 6f), ZoomPolicy.rearPresets(listOf(0.6f, 1f, 2f, 3f), 30f))
        assertEquals(10f, ZoomPolicy.longestLens(listOf(0.6f, 1f, 2f, 3f, 10f)))
        assertEquals(listOf(0.6f, 1f, 2f, 3f, 10f, 20f), ZoomPolicy.rearPresets(listOf(0.6f, 1f, 2f, 3f, 10f), 100f))
        // A camera whose zoom stops short of it gets no button it can't reach.
        assertEquals(listOf(1f, 2f, 5f), ZoomPolicy.rearPresets(listOf(1f, 2f, 5f), 8f))
        assertEquals(listOf(1f), ZoomPolicy.rearPresets(listOf(1f), 1.5f))
    }

    @Test
    fun photoReachesATopPresetPastTheCamerasOwnMaximum() {
        // 5x telephoto on a camera that zooms to 8x: Photo extends to 27x, so 10 is in range there only.
        val presets = listOf(1f, 2f, 5f)
        assertEquals(presets + 10f, ZoomPolicy.forMode(CameraMode.PHOTO, false, 1f, 8f, presets, 1f).presets)
        assertEquals(presets, ZoomPolicy.forMode(CameraMode.VIDEO, false, 1f, 8f, presets, 1f).presets)
    }

    @Test
    fun frontPhotoKeepsTheCameraRange() {
        val p = ZoomPolicy.forMode(CameraMode.PHOTO, true, 1f, 8f, wideSelfiePresets, 0.7f)
        assertEquals(wideSelfiePresets, p.presets)
        assertEquals(8f, p.max)
    }
}
