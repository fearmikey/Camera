package com.fearmikey.camera.domain.model

import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Exposure planning for the Night stack: how long each frame exposes, with how much gain, and
 * how many frames there are. Pure (unit-tested in NightExposureTest); Camera2Provider.captureStack
 * applies the result.
 *
 * Two things decide a night photo: how much light the frames collect, and that the scene sits
 * well above the bottom of the 8-bit frames (a room that comes out at 0-2 code values cannot be
 * brightened afterwards, however many frames are averaged).
 *  - Auto-exposure is only trusted while it converges. In a dark room it is pinned at its limit
 *    and the viewfinder stays black, so a test frame is measured ([brightenFor]) and the plan
 *    is raised by what is missing ([plan]'s `brighten`).
 *  - Brightness goes into exposure time first: up to the hand-holdable time, and in the dark
 *    (where the gain would pass [LONG_FRAME_ISO]) up to [longestFrameNs]. The rest is ISO, then
 *    the ISP's post-RAW boost, then a gain applied when the stack is merged.
 *  - The burst is planned to take about [BURST_BUDGET_NS]: frames are aligned as they arrive,
 *    which takes about [FRAME_PACE_NS] each, so more short frames only make the capture longer.
 */
object NightExposure {
    const val FRAMES_MIN = 6
    const val FRAMES_MAX = 12 // very dark scenes
    const val VERY_DARK_ISO_SECONDS = 400.0
    /** Planned time for the burst: how long the phone has to be held still. */
    const val BURST_BUDGET_NS = 3_000_000_000L
    /** Time per frame the pipeline needs at least (sensor readout + alignment of a 12 MP frame). */
    const val FRAME_PACE_NS = 250_000_000L
    /** At most this many times the metered exposure time (bright scenes keep short frames). */
    const val EXPOSURE_STRETCH = 4L
    /** Frames slightly brighter than auto-exposure wanted; the merge brightens further. */
    const val CAPTURE_GAIN = 1.25
    /** Past this ISO-equivalent gain a frame gets a longer exposure than the usual handheld limit. */
    const val LONG_FRAME_ISO = 3200.0
    /** Brightness the sensor settings could not reach, applied in the merge. */
    const val MAX_MERGE_GAIN = 4.0
    /**
     * Ceiling for the total amplification (ISO x post-RAW boost x merge gain) once a test frame
     * asks for more than auto-exposure metered. A few seconds of light are all there is: past
     * this the picture gets no more detail, only brighter noise, so a scene that dark stays
     * dim. (Pixel's Night Sight shot the owner's dark-hallway comparison at ISO 16500, 0.38 s.)
     */
    const val MAX_SENSITIVITY = 25_600.0

    /** A test frame is fine as it is when it asks for less than this. */
    const val PROBE_TOLERANCE = 1.3
    /** Largest correction from one test frame (4 EV): a black frame says "more", not how much. */
    const val MAX_BRIGHTEN = 16.0
    /** Test frame targets in linear light: the mean, and the 99th percentile (lamps aside). */
    const val FRAME_MEAN = 0.06
    const val FRAME_HIGH = 0.18

    /** What the camera can do. [boostRange]: post-RAW boost (100 = none), null without that control. */
    data class Limits(
        val exposureRangeNs: LongRange,
        val isoRange: IntRange,
        val boostRange: IntRange?,
        /** Longest hand-holdable exposure for an ordinary frame (already divided by the zoom). */
        val handheldMaxNs: Long,
        val hasOis: Boolean,
        /** Shortest frame duration of the capture stream at the stack's size. */
        val minFrameNs: Long,
    )

    /** Converged (or pinned) auto-exposure. [boost] 100 = none. */
    data class Metered(val exposureNs: Long, val iso: Int, val boost: Int?)

    data class Plan(
        val exposureNs: Long,
        val iso: Int,
        val boost: Int?,
        /** Minimum gain for the merge: brightness the sensor settings could not reach. */
        val digitalGain: Float,
        /** Most the merge may brighten: up to [MAX_SENSITIVITY] in total, never less than [digitalGain]. */
        val maxMergeGain: Float,
        val frames: Int,
    )

    /** Metered exposure "amount" in ns x ISO, with the ISP's post-RAW gain folded in. */
    fun meteredAmount(metered: Metered): Double =
        metered.exposureNs.toDouble() * metered.iso * (metered.boost ?: 100).coerceAtLeast(100) / 100.0

    /**
     * Longest frame in the dark. With optical stabilization 8/3 of the handheld limit (1/3 s at
     * 1x): OIS holds the image still within the frame and alignment takes care of the drift
     * between frames. Without it every frame is smeared by hand shake, so only twice the limit.
     */
    fun longestFrameNs(limits: Limits): Long =
        if (limits.hasOis) limits.handheldMaxNs * 8 / 3 else limits.handheldMaxNs * 2

    /**
     * [brighten]: how much brighter than the metered exposure the frames have to be (1 while
     * auto-exposure is trusted, more after a dark test frame).
     */
    fun plan(metered: Metered, limits: Limits, brighten: Double = 1.0): Plan {
        val amount = meteredAmount(metered) * brighten.coerceAtLeast(1.0)
        val target = amount * CAPTURE_GAIN

        var exposure = (metered.exposureNs * EXPOSURE_STRETCH).coerceAtMost(limits.handheldMaxNs)
        // Dark: rather a longer frame than more gain.
        if (target / exposure > LONG_FRAME_ISO) {
            exposure = (target / LONG_FRAME_ISO).toLong().coerceIn(exposure, maxOf(exposure, longestFrameNs(limits)))
        }
        // Bright: don't go below the base ISO, shorten the exposure instead.
        if (target / exposure < limits.isoRange.first) exposure = (target / limits.isoRange.first).toLong()
        exposure = exposure.coerceIn(limits.exposureRangeNs.first, limits.exposureRangeNs.last)

        // A test frame can ask for more than the light supports; what AE itself metered stands.
        val metered1x = meteredAmount(metered) * CAPTURE_GAIN / exposure
        val sensitivity = (target / exposure).coerceAtMost(maxOf(MAX_SENSITIVITY, metered1x))
        val iso = sensitivity.toInt().coerceIn(limits.isoRange.first, limits.isoRange.last)
        var remaining = sensitivity / iso
        val boost = limits.boostRange?.let { (remaining * 100).roundToInt().coerceIn(it.first, it.last) }
        if (boost != null) remaining /= boost / 100.0
        val digitalGain = remaining.coerceIn(1.0, MAX_MERGE_GAIN)
        val delivered = iso * (boost ?: 100) / 100.0
        val maxMergeGain = (MAX_SENSITIVITY / delivered).coerceAtLeast(digitalGain)

        // Darker scenes get more frames (averaging N cuts the noise by sqrt(N)), as far as the
        // time budget allows.
        val isoSeconds = amount / 1e9
        val wanted = when {
            isoSeconds >= VERY_DARK_ISO_SECONDS -> FRAMES_MAX
            isoSeconds >= 150 -> 10
            isoSeconds >= 50 -> 8
            else -> FRAMES_MIN
        }
        val pace = maxOf(exposure, limits.minFrameNs, FRAME_PACE_NS)
        val frames = minOf(wanted, (BURST_BUDGET_NS / pace).toInt()).coerceAtLeast(FRAMES_MIN)
        return Plan(exposure, iso, boost, digitalGain.toFloat(), maxMergeGain.toFloat(), frames)
    }

    /**
     * How much brighter the frames should be, from a test frame's 8-bit luma [histogram] (256
     * bins): enough for the mean to reach [FRAME_MEAN], but not so much that the 99th percentile
     * passes [FRAME_HIGH] (a lit doorway in a black hallway sets the exposure, not the hallway;
     * lamps are the top percent and may clip). 1 = fine as it is; never less, since a frame
     * auto-exposure was happy with is left alone. [evBias]: the user's exposure compensation,
     * which moves both targets (a deliberately dark shot stays dark).
     */
    fun brightenFor(histogram: IntArray, evBias: Double = 0.0): Double {
        val total = histogram.sumOf { it.toLong() }
        if (histogram.size != 256 || total == 0L) return 1.0
        var sum = 0.0
        var seen = 0L
        var high = -1
        for (code in 0..255) {
            sum += histogram[code] * srgbToLinear(code / 255.0)
            seen += histogram[code]
            if (high < 0 && seen >= total * 0.99) high = code
        }
        // Half a code value: below that the frame holds no measurement, only "too dark".
        val floor = srgbToLinear(0.5 / 255.0)
        val mean = (sum / total).coerceAtLeast(floor)
        val top = srgbToLinear(high / 255.0).coerceAtLeast(floor)
        val bias = 2.0.pow(evBias)
        return minOf(FRAME_MEAN * bias / mean, FRAME_HIGH * bias / top).coerceIn(1.0, MAX_BRIGHTEN)
    }

    private fun srgbToLinear(c: Double): Double =
        if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
}
