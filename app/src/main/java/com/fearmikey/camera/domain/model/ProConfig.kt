package com.fearmikey.camera.domain.model

import android.util.Range
import androidx.compose.runtime.Immutable
import kotlin.math.roundToInt

/** Manual capture overrides. A null field means "auto". */
@Immutable
data class ProConfig(
    val iso: Int? = null,
    val shutterSpeedNs: Long? = null,
    val whiteBalanceKelvin: Int? = null,
    /** Lens focus distance in diopters (0 = infinity, larger = closer). */
    val focusDistance: Float? = null,
    val isRawEnabled: Boolean = false
) {
    /** Manual ISO or shutter is set, so auto-exposure is off. */
    val hasManualExposure: Boolean get() = iso != null || shutterSpeedNs != null

    companion object {
        /** Fills in the missing half of a manual exposure (both engines use the same values). */
        const val MANUAL_DEFAULT_ISO = 400
        const val MANUAL_DEFAULT_SHUTTER_NS = 16_666_666L // 1/60 s
    }
}

/**
 * What the viewfinder exposes with while a manual shutter is set. A stream can't deliver frames
 * faster than its exposure time, so a 1/2 s shutter on the viewfinder means two frames a second.
 * Past [MAX_SHUTTER_NS] the viewfinder therefore keeps a short exposure and makes up the
 * brightness with gain: ISO first, then the ISP's post-RAW [boost] (100 = none) where the camera
 * has one. The photo itself is taken with the shutter and ISO that were set. Where the gain runs
 * out (a long shutter at a high ISO) the viewfinder is darker than the photo will be.
 */
data class ViewfinderExposure(
    val shutterNs: Long,
    val iso: Int,
    /** Post-RAW boost to request; null = leave it alone (not needed or not supported). */
    val boost: Int?,
) {
    companion object {
        /** 1/30 s: the viewfinder never drops below ~30 frames a second. */
        const val MAX_SHUTTER_NS = 33_333_333L

        /** The set shutter is too slow for the viewfinder, which shows a brightness match instead. */
        fun isSimulated(shutterNs: Long): Boolean = shutterNs > MAX_SHUTTER_NS

        /** [maxBoost]: upper end of the camera's post-RAW boost range, null without that control. */
        fun of(shutterNs: Long, iso: Int, maxIso: Int, maxBoost: Int?): ViewfinderExposure {
            if (!isSimulated(shutterNs)) return ViewfinderExposure(shutterNs, iso, null)
            val wanted = iso.toDouble() * shutterNs / MAX_SHUTTER_NS
            val viewIso = wanted.coerceAtMost(maxOf(maxIso, iso).toDouble()).toInt()
            val boost = maxBoost?.takeIf { it > 100 }?.let { max ->
                (wanted / viewIso * 100).roundToInt().coerceIn(100, max)
            }
            return ViewfinderExposure(MAX_SHUTTER_NS, viewIso, boost)
        }
    }
}

@Immutable
data class CameraHardwareCapabilities(
    val isoRange: Range<Int>,
    val shutterSpeedRange: Range<Long>,
    /** Closest focus distance in diopters (0 means fixed-focus lens). */
    val minFocusDistance: Float,
    val zoomRange: Range<Float> = Range(1f, 10f),
    val zoomPresets: List<Float> = listOf(0.6f, 1.0f, 2.0f),
    /**
     * Zoom ratio -> zoom label. 0.7 on wide-angle selfie cameras, whose full field of view is
     * shown as ".7x" and a 1/0.7 crop as "1x" (like Google Camera); 1 elsewhere.
     */
    val zoomLabelScale: Float = 1f,
    /** Exposure compensation range in device steps (0..0 when unsupported). */
    val exposureRange: Range<Int> = Range(0, 0),
    /** EV per exposure compensation step. */
    val exposureStep: Float = 0f,
    /** True when the camera supports manual sensor control (manual ISO/shutter). */
    val supportsManualSensor: Boolean = false,
)
