package com.fearmikey.camera.domain.model

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * One Zoom Enhance burst: how many frames, the merge grid, and the stream to ask the camera
 * for (all in the sensor's orientation, like the camera's sizes).
 */
data class ZoomBurstPlan(
    val frames: Int,
    /** Size the burst is merged at (ZoomBurst.cpp's grid): the real detail x [ZoomBurst.GRID_SCALE]. */
    val gridWidth: Int,
    val gridHeight: Int,
    /** The YUV stream: at most this many pixels (about the grid; the camera's own crop detail). */
    val streamMaxPixels: Long,
    /** Center crop of every frame (zoom past what the camera's zoom control reaches; 1 = none). */
    val crop: Float,
)

/** Manual exposure for every frame of a burst. */
data class ZoomBurstExposure(val exposureNs: Long, val iso: Int)

/**
 * Zoom Enhance's burst (multi-frame super-resolution): instead of one photo, a short burst at the
 * zoomed crop is merged (ZoomBurst.cpp: sub-pixel alignment, robust merge onto a finer grid)
 * and the merge is what Zoom Enhance upscales. Pure Kotlin so ZoomBurstTest runs on the JVM.
 *
 * Used for the same shots as Zoom Enhance (rear camera, Photo, 12 MP, at least
 * [ZoomEnhance.MIN_DIGITAL_ZOOM] past a lens stop).
 */
object ZoomBurst {
    /** Frames per burst: about 8x less noise variance; ~0.3 s of shooting at 30 fps. */
    const val FRAMES = 8
    /** Mirrors zoomsr::kGridScale: the grid holds up to twice the real detail of one frame per side. */
    const val GRID_SCALE = 2f
    /**
     * Largest merge grid: Zoom Enhance's network gets at most 1 MP (its Max detail budget), so
     * a larger grid would only cost time (and ~25 MB of sums and frames per extra megapixel).
     */
    const val MAX_GRID_PIXELS = 2_000_000L
    private const val MIN_GRID_SIDE = 64
    /**
     * Zoom Enhance's input for a merge, relative to a single photo's ([enhancePlan]). 1 keeps Zoom
     * Enhance as fast as for a single photo (owner's choice, 2026-12-08); 1.5 gave the harness's
     * extra AI detail (+0.24 dB) at about twice the time.
     */
    const val DETAIL_GAIN = 1f

    /** Longest frame time at 1x with OIS (shorter frames when zoomed, see [maxExposureNs]). */
    const val MAX_EXPOSURE_1X_OIS_NS = 66_000_000L
    const val MAX_EXPOSURE_1X_NO_OIS_NS = 33_000_000L
    /** Frames are never shorter than this (the sensor's minimum is usually far below). */
    const val MIN_EXPOSURE_NS = 1_000_000L

    /**
     * A shot gets a burst: Zoom Enhance is on and would enhance it (rear camera, Photo through
     * the CameraX 12 MP path, i.e. [pipeline] PHOTO, at least [ZoomEnhance.MIN_DIGITAL_ZOOM] past
     * a lens stop), and nothing the burst can't do is asked for: no flash (only CameraX fires
     * it) and no manual controls ([manualControls]: the adjustments panel is open).
     */
    fun applies(
        prefs: UserPreferences,
        isFrontCamera: Boolean,
        pipeline: CapturePipeline,
        digitalZoom: Float,
        manualControls: Boolean = false,
    ): Boolean =
        prefs.zoomEnhanceActive && !isFrontCamera && pipeline == CapturePipeline.PHOTO && !manualControls &&
            prefs.resolution == ResolutionMode.MP_12 && prefs.effectiveFlashMode == FlashMode.OFF &&
            digitalZoom >= ZoomEnhance.MIN_DIGITAL_ZOOM - STOP_TOLERANCE

    private const val STOP_TOLERANCE = 0.01f

    /**
     * The burst for a [photoWidth] x [photoHeight] photo (the size Camera2 would save, sensor
     * orientation) at [digitalZoom] past the lens. [zoomRatio] is the zoom the user chose and
     * [cameraMaxZoom] the most the camera's zoom control does: past it the frames are cropped.
     */
    fun plan(photoWidth: Int, photoHeight: Int, digitalZoom: Float, zoomRatio: Float, cameraMaxZoom: Float): ZoomBurstPlan {
        val crop = if (cameraMaxZoom > 0f && zoomRatio > cameraMaxZoom) zoomRatio / cameraMaxZoom else 1f
        var scale = min(1.0, GRID_SCALE / max(digitalZoom, 1f).toDouble())
        val pixels = photoWidth.toDouble() * photoHeight * scale * scale
        val capped = pixels > MAX_GRID_PIXELS
        if (capped) scale *= sqrt(MAX_GRID_PIXELS / pixels)
        // Rounded down when capped, so the grid stays within the cap.
        fun side(length: Int) = max(MIN_GRID_SIDE, if (capped) (length * scale).toInt() else (length * scale).roundToInt())
        val w = side(photoWidth)
        val h = side(photoHeight)
        // The stream: about the grid, times the extra crop (the cropped middle then fills it).
        val stream = (w.toDouble() * h * crop * crop).roundToLong()
        return ZoomBurstPlan(FRAMES, w, h, stream, crop)
    }

    /**
     * Longest hand-holdable frame at [zoomRatio]: shake grows with the zoom and blur within a
     * frame can't be aligned away. 66 ms (OIS) or 33 ms at 1x, divided by the zoom.
     */
    fun maxExposureNs(zoomRatio: Float, hasOis: Boolean): Long {
        val base = if (hasOis) MAX_EXPOSURE_1X_OIS_NS else MAX_EXPOSURE_1X_NO_OIS_NS
        return max(MIN_EXPOSURE_NS, (base / max(zoomRatio, 1f).toDouble()).roundToLong())
    }

    /**
     * The metered brightness ([meteredNs] x [meteredIso], post-RAW boost left to the caller) in
     * frames no longer than [maxExposureNs], with the rest as ISO. When the sensor's ISO runs
     * out, the frame gets longer instead (a darker photo would be worse than a little blur).
     */
    fun exposure(
        meteredNs: Long,
        meteredIso: Int,
        maxExposureNs: Long,
        isoRange: IntRange,
        exposureRangeNs: LongRange,
    ): ZoomBurstExposure {
        val amount = meteredNs.toDouble() * meteredIso
        var exposure = min(meteredNs, maxExposureNs).coerceIn(exposureRangeNs.first, exposureRangeNs.last)
        var iso = (amount / exposure).roundToInt()
        if (iso > isoRange.last) {
            iso = isoRange.last
            exposure = (amount / iso).roundToLong().coerceIn(exposureRangeNs.first, exposureRangeNs.last)
        }
        return ZoomBurstExposure(exposure, iso.coerceIn(isoRange.first, isoRange.last))
    }

    /**
     * Zoom Enhance's input for a merged burst: the merge holds more detail than one frame, so
     * the network gets [detailGain] x the single-photo input of [plan] (never less, and never
     * more than the merge grid or the detail level's pixel budget). Auto denoise follows the
     * merge's lower noise ([mergedIso]).
     */
    fun enhancePlan(
        plan: ZoomEnhancePlan,
        photoWidth: Int,
        photoHeight: Int,
        gridWidth: Int,
        detailGain: Float,
        mergedFrames: Int,
        iso: Int?,
        denoise: ZoomEnhanceDenoise,
    ): ZoomEnhancePlan {
        val budget = sqrt(plan.detail.inputPixels.toDouble() / (photoWidth.toDouble() * photoHeight))
        val single = plan.inputWidth.toDouble() / photoWidth
        val scale = minOf(single * detailGain, budget, gridWidth.toDouble() / photoWidth, 1.0)
        return plan.copy(
            inputWidth = max(plan.inputWidth, (photoWidth * scale).roundToInt()),
            inputHeight = max(plan.inputHeight, (photoHeight * scale).roundToInt()),
            denoise = if (denoise == ZoomEnhanceDenoise.AUTO) ZoomEnhance.autoDenoise(mergedIso(iso, mergedFrames)) else plan.denoise,
        )
    }

    /** The merge's noise is that of a single frame at ISO / frames: Auto denoise follows that. */
    fun mergedIso(iso: Int?, mergedFrames: Int): Int? = iso?.let { max(1, it / max(1, mergedFrames)) }
}
