package com.fearmikey.camera.domain.model

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Zoom past the camera's own maximum (CameraX maxZoomRatio / CONTROL_ZOOM_RATIO_RANGE, 30x on a
 * Pixel 10 Pro), up to [MAX_RATIO]: rear Photo only. The camera stays at its maximum and the rest
 * is a center crop of the frame ("extra crop"): the viewfinder scales its TextureView by it on the
 * GPU (ViewfinderPreview), and the photo is cropped by it and scaled back to its full size, so the
 * file looks like any other digital zoom. Zoom Enhance then sees the whole zoom ratio, so its
 * network input shrinks to the crop's real detail (ZoomEnhance.plan). Pure Kotlin (ExtendedZoomTest).
 */
object ExtendedZoom {
    /** Pixel Camera's "Pro Res Zoom" limit. */
    const val MAX_RATIO = 100f

    /** At most this much crop on top of the camera's maximum (30x -> 100x). */
    const val MAX_EXTRA_CROP = MAX_RATIO / 30f

    private const val EPSILON = 0.001f

    /**
     * Highest zoom the UI offers for [mode] on a camera whose own maximum is [hardwareMax]:
     * [hardwareMax] times up to [MAX_EXTRA_CROP], rounded to a whole ratio and capped at
     * [MAX_RATIO] (30x -> 100x, 10x -> 33x, 8x -> 27x). Only rear Photo shots can crop their
     * saved photo in every capture path, so other modes keep the camera's maximum.
     */
    fun maxRatio(mode: CameraMode, isFront: Boolean, hardwareMax: Float): Float {
        if (mode != CameraMode.PHOTO || isFront || hardwareMax < 1f) return hardwareMax
        val extended = min(MAX_RATIO, (hardwareMax * MAX_EXTRA_CROP).roundToInt().toFloat())
        return max(hardwareMax, extended)
    }

    /**
     * The zoom preset row for an extended range: the lens presets plus the top of the range
     * ("100" on a Pixel Pro) when it is at least twice the longest preset.
     */
    fun presets(lensPresets: List<Float>, hardwareMax: Float, maxRatio: Float): List<Float> {
        if (maxRatio <= hardwareMax + EPSILON) return lensPresets
        val longest = lensPresets.maxOrNull() ?: 1f
        return if (maxRatio >= 2f * longest) lensPresets + maxRatio else lensPresets
    }

    /** The zoom the camera applies itself: [ratio] up to its own [hardwareMax]. */
    fun hardwareRatio(ratio: Float, hardwareMax: Float): Float =
        if (hardwareMax > 0f) min(ratio, hardwareMax) else ratio

    /** The center crop on top of the camera's zoom (1 = none). */
    fun extraCrop(ratio: Float, hardwareMax: Float): Float {
        if (hardwareMax <= 0f || ratio <= hardwareMax + EPSILON) return 1f
        return ratio / hardwareMax
    }

    /**
     * A normalized viewfinder coordinate (0..1 across what is visible) in the uncropped camera
     * frame, for tap focus/metering while the view is scaled by [extra] around its center.
     */
    fun visibleToFrame(n: Float, extra: Float): Float =
        if (extra <= 1f) n else 0.5f + (n - 0.5f) / extra

    /** The center [extra] crop of [box] (in the same pixel coordinates); [box] itself at 1. */
    fun cropBox(box: FrameGeometry.Box, extra: Float): FrameGeometry.Box {
        if (extra <= 1f + EPSILON) return box
        val w = (box.width / extra).roundToInt().coerceIn(1, box.width)
        val h = (box.height / extra).roundToInt().coerceIn(1, box.height)
        return FrameGeometry.Box(box.left + (box.width - w) / 2, box.top + (box.height - h) / 2, w, h)
    }
}
