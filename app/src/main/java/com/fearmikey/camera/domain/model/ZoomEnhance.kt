package com.fearmikey.camera.domain.model

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Zoom Enhance detail level: how many pixels the upscaler gets as input (its run time grows
 * with that: estimated at about 19 s per megapixel on a Pixel 10 Pro XL's CPU, less where its
 * GPU or NPU takes over, see ZoomEnhanceBackends). Persisted by name.
 */
enum class ZoomEnhanceDetail(val label: String, val inputPixels: Long) {
    /** Picked from the phone's memory, cores and media performance class ([ZoomEnhance.autoDetail]). */
    AUTO("Auto", 0L),
    FAST("Fast", 250_000L),
    BALANCED("Balanced", 500_000L),
    MAX("Max detail", 1_000_000L);

    companion object {
        val manual = listOf(FAST, BALANCED, MAX)
    }
}

/**
 * Zoom Enhance denoise: the blend between Real-ESRGAN's weak-denoise (0, keeps grain and fine
 * texture) and strong-denoise (1, smoother) weights. Persisted by name.
 *
 * The strong weights paint flat patches over grass and leaves and draw darker rims at edges:
 * on simulated 4x zoom crops (tools/zoom-enhance/harness) LPIPS was best at 0-0.1 for clean
 * input, 0.25 for moderate noise and 0.5 for heavy noise, and above 0.5 was worse at every
 * noise level tested, so High stops at 0.5.
 */
enum class ZoomEnhanceDenoise(val label: String, val strength: Float) {
    /** Follows the shot's ISO ([ZoomEnhance.autoDenoise]). */
    AUTO("Auto", Float.NaN),
    LOW("Low", 0f),
    MEDIUM("Medium", 0.25f),
    HIGH("High", 0.5f),
}

/** What [ZoomEnhance.autoDetail] looks at; read from the system by the data layer. */
data class DeviceSpecs(
    val totalRamBytes: Long,
    val cpuCores: Int,
    /** Build.VERSION.MEDIA_PERFORMANCE_CLASS (0 when the phone declares none or before Android 12). */
    val mediaPerformanceClass: Int,
    val isLowRamDevice: Boolean,
)

/**
 * One photo's enhancement: the network input size (the photo is resized to it, upscaled 4x
 * and resized back to its own size) and the denoise strength (0..1).
 */
data class ZoomEnhancePlan(
    val inputWidth: Int,
    val inputHeight: Int,
    val denoise: Float,
    /** Zoom past the nearest lens stop, e.g. 2.0 at 10x on a 5x telephoto. */
    val digitalZoom: Float,
    /** The detail level used ([ZoomEnhanceDetail.AUTO] resolved). */
    val detail: ZoomEnhanceDetail,
)

/**
 * When and how a photo is upscaled (Zoom Enhance). Pure Kotlin so ZoomEnhanceTest runs on the JVM.
 *
 * Past a lens the camera crops the sensor and stretches the crop to full size, so a photo at
 * digital zoom d holds only about 1/d of its width in real detail. Enhancement starts at
 * [MIN_DIGITAL_ZOOM] past the nearest lens stop (ZoomPresets.enhanceStops: the zoom presets at
 * or above 1x, i.e. 1x, the 2x main-sensor crop and each telephoto, plus 2x a telephoto with a
 * high-resolution sensor), e.g. from 4x on the main camera, and on a Pixel Pro's 48 MP 5x
 * telephoto from 20x. The network gets the photo resized to that real detail, or to the
 * detail level's pixel budget when that is smaller.
 */
object ZoomEnhance {
    const val MIN_DIGITAL_ZOOM = 2f
    /** The network upscales 4x. */
    const val SCALE = 4
    private const val MIN_INPUT_SIDE = 8
    private const val STOP_TOLERANCE = 0.01f

    // totalMem reads below the marketed size (a 12 GB phone reports about 11 GB).
    private const val MAX_RAM_BYTES = 10_000_000_000L
    private const val BALANCED_RAM_BYTES = 5_000_000_000L
    private const val MIN_RAM_BYTES = 3_500_000_000L

    // MEDIA_PERFORMANCE_CLASS values: Build.VERSION_CODES.S = 31, TIRAMISU = 33.
    private const val PERFORMANCE_CLASS_S = 31
    private const val PERFORMANCE_CLASS_T = 33

    /** Zoom past the nearest lens stop at or below [zoomRatio] (stops below 1x are ignored). */
    fun digitalZoom(zoomRatio: Float, lensStops: List<Float>): Float {
        val base = lensStops.filter { it >= 1f && it <= zoomRatio + STOP_TOLERANCE }.maxOrNull() ?: 1f
        return zoomRatio / base
    }

    fun autoDetail(specs: DeviceSpecs): ZoomEnhanceDetail = when {
        specs.isLowRamDevice || specs.totalRamBytes < MIN_RAM_BYTES || specs.cpuCores < 6 -> ZoomEnhanceDetail.FAST
        specs.mediaPerformanceClass >= PERFORMANCE_CLASS_T ||
            (specs.totalRamBytes >= MAX_RAM_BYTES && specs.cpuCores >= 8) -> ZoomEnhanceDetail.MAX
        specs.mediaPerformanceClass >= PERFORMANCE_CLASS_S ||
            (specs.totalRamBytes >= BALANCED_RAM_BYTES && specs.cpuCores >= 8) -> ZoomEnhanceDetail.BALANCED
        else -> ZoomEnhanceDetail.FAST
    }

    /**
     * Denoise strength for a shot at [iso] (the viewfinder's sensitivity when the shutter was
     * pressed, post-RAW boost included; null when unknown): clean daylight shots keep their
     * texture, noisy ones get the smoother weights (see [ZoomEnhanceDenoise] for the levels).
     */
    fun autoDenoise(iso: Int?): Float = when {
        iso == null -> 0.25f
        iso <= 200 -> 0.05f
        iso <= 800 -> 0.25f
        else -> 0.5f
    }

    /**
     * The enhancement for a [photoWidth] x [photoHeight] photo taken at [zoomRatio], or null when
     * the zoom is not far enough past a lens. [lensStops] are the camera's zoom presets.
     */
    fun plan(
        photoWidth: Int,
        photoHeight: Int,
        zoomRatio: Float,
        lensStops: List<Float>,
        detail: ZoomEnhanceDetail,
        denoise: ZoomEnhanceDenoise,
        iso: Int?,
        specs: DeviceSpecs,
    ): ZoomEnhancePlan? {
        if (photoWidth < MIN_INPUT_SIDE || photoHeight < MIN_INPUT_SIDE) return null
        val digital = digitalZoom(zoomRatio, lensStops)
        if (digital < MIN_DIGITAL_ZOOM - STOP_TOLERANCE) return null
        val resolved = if (detail == ZoomEnhanceDetail.AUTO) autoDetail(specs) else detail
        val pixels = photoWidth.toDouble() * photoHeight
        val budgetScale = sqrt(resolved.inputPixels / pixels)
        val scale = min(1.0 / digital, budgetScale)
        return ZoomEnhancePlan(
            inputWidth = max(MIN_INPUT_SIDE, (photoWidth * scale).roundToInt()),
            inputHeight = max(MIN_INPUT_SIDE, (photoHeight * scale).roundToInt()),
            denoise = if (denoise == ZoomEnhanceDenoise.AUTO) autoDenoise(iso) else denoise.strength,
            digitalZoom = digital,
            detail = resolved,
        )
    }
}
