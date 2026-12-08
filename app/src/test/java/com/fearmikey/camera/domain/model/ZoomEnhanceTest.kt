package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ZoomEnhanceTest {

    private val pixelRearStops = listOf(0.5f, 1f, 2f, 5f)
    private val flagship = DeviceSpecs(totalRamBytes = 15_500_000_000L, cpuCores = 8, mediaPerformanceClass = 34, isLowRamDevice = false)
    private val midRange = DeviceSpecs(totalRamBytes = 7_400_000_000L, cpuCores = 8, mediaPerformanceClass = 0, isLowRamDevice = false)
    private val budget = DeviceSpecs(totalRamBytes = 3_700_000_000L, cpuCores = 8, mediaPerformanceClass = 0, isLowRamDevice = false)

    @Test
    fun digitalZoomIsMeasuredFromTheNearestLensStopBelow() {
        assertEquals(1f, ZoomEnhance.digitalZoom(1f, pixelRearStops), 0.001f)
        assertEquals(1f, ZoomEnhance.digitalZoom(2f, pixelRearStops), 0.001f)
        assertEquals(2f, ZoomEnhance.digitalZoom(4f, pixelRearStops), 0.001f)
        assertEquals(1f, ZoomEnhance.digitalZoom(5f, pixelRearStops), 0.001f)
        assertEquals(2f, ZoomEnhance.digitalZoom(10f, pixelRearStops), 0.001f)
        assertEquals(6f, ZoomEnhance.digitalZoom(30f, pixelRearStops), 0.001f)
        // The ultrawide is not a base for zoom above it.
        assertEquals(0.8f, ZoomEnhance.digitalZoom(0.8f, pixelRearStops), 0.001f)
    }

    @Test
    fun onlyZoomTwiceAsFarAsALensIsEnhanced() {
        fun plan(zoom: Float) = ZoomEnhance.plan(4000, 3000, zoom, pixelRearStops, ZoomEnhanceDetail.MAX, ZoomEnhanceDenoise.MEDIUM, 100, flagship)
        assertNull(plan(1f))
        assertNull(plan(3.9f))
        assertNotNull(plan(4f))
        assertNull(plan(5f))
        assertNull(plan(9f))
        assertNotNull(plan(10f))
    }

    @Test
    fun inputIsThePhotosRealDetailWithinTheBudget() {
        // 30x on a 5x telephoto: 6x digital, 667 x 500 real pixels (under the 1 MP budget).
        val far = ZoomEnhance.plan(4000, 3000, 30f, pixelRearStops, ZoomEnhanceDetail.MAX, ZoomEnhanceDenoise.MEDIUM, 100, flagship)!!
        assertEquals(667, far.inputWidth)
        assertEquals(500, far.inputHeight)
        // 10x: 2x digital = 2000 x 1500 real pixels, capped to the 1 MP budget (1155 x 866).
        val near = ZoomEnhance.plan(4000, 3000, 10f, pixelRearStops, ZoomEnhanceDetail.MAX, ZoomEnhanceDenoise.MEDIUM, 100, flagship)!!
        assertEquals(1155, near.inputWidth)
        assertEquals(866, near.inputHeight)
        val fast = ZoomEnhance.plan(4000, 3000, 10f, pixelRearStops, ZoomEnhanceDetail.FAST, ZoomEnhanceDenoise.MEDIUM, 100, flagship)!!
        assertEquals(577, fast.inputWidth)
        assertEquals(433, fast.inputHeight)
    }

    @Test
    fun autoDetailFollowsThePhonesSpecs() {
        assertEquals(ZoomEnhanceDetail.MAX, ZoomEnhance.autoDetail(flagship))
        assertEquals(ZoomEnhanceDetail.BALANCED, ZoomEnhance.autoDetail(midRange))
        assertEquals(ZoomEnhanceDetail.FAST, ZoomEnhance.autoDetail(budget))
        assertEquals(ZoomEnhanceDetail.FAST, ZoomEnhance.autoDetail(flagship.copy(isLowRamDevice = true)))
        assertEquals(ZoomEnhanceDetail.FAST, ZoomEnhance.autoDetail(midRange.copy(cpuCores = 4)))
        // A declared media performance class counts even with less memory.
        assertEquals(ZoomEnhanceDetail.MAX, ZoomEnhance.autoDetail(midRange.copy(mediaPerformanceClass = 33)))
        assertEquals(ZoomEnhanceDetail.BALANCED, ZoomEnhance.autoDetail(midRange.copy(totalRamBytes = 4_500_000_000L, mediaPerformanceClass = 31)))
        // 12 GB without a performance class.
        assertEquals(ZoomEnhanceDetail.MAX, ZoomEnhance.autoDetail(midRange.copy(totalRamBytes = 11_200_000_000L)))
        val auto = ZoomEnhance.plan(4000, 3000, 10f, pixelRearStops, ZoomEnhanceDetail.AUTO, ZoomEnhanceDenoise.MEDIUM, 100, midRange)!!
        assertEquals(ZoomEnhanceDetail.BALANCED, auto.detail)
    }

    @Test
    fun denoiseIsManualOrFollowsIso() {
        fun denoise(setting: ZoomEnhanceDenoise, iso: Int?) =
            ZoomEnhance.plan(4000, 3000, 10f, pixelRearStops, ZoomEnhanceDetail.FAST, setting, iso, flagship)!!.denoise
        assertEquals(0f, denoise(ZoomEnhanceDenoise.LOW, 3200), 0.001f)
        assertEquals(0.25f, denoise(ZoomEnhanceDenoise.MEDIUM, 3200), 0.001f)
        assertEquals(0.5f, denoise(ZoomEnhanceDenoise.HIGH, 50), 0.001f)
        assertEquals(0.05f, denoise(ZoomEnhanceDenoise.AUTO, 100), 0.001f)
        assertEquals(0.25f, denoise(ZoomEnhanceDenoise.AUTO, 640), 0.001f)
        assertEquals(0.5f, denoise(ZoomEnhanceDenoise.AUTO, 1600), 0.001f)
        assertEquals(0.25f, denoise(ZoomEnhanceDenoise.AUTO, null), 0.001f)
    }
}
