package com.fearmikey.camera.domain.model

/**
 * Pure decisions for the HDR exposure bracket (Camera2Provider.captureHdr), unit-tested in
 * HdrBracketTest. Some drivers (Qualcomm CamX) lose a bracket frame or fail its metadata, so the
 * shot merges whatever arrived instead of failing or waiting out the capture timeout.
 */
object HdrBracket {
    /** Burst watchdog: after this (plus the bracket exposures), merge the frames that arrived. */
    const val BURST_TIMEOUT_MS = 5_000L

    /** Second fusion attempt (after a failure, e.g. out of memory) at about this many pixels. */
    const val FALLBACK_PIXELS = 4_000_000L

    /** What to do with the frames that arrived. */
    enum class Merge {
        /** Two or more frames: fuse them. */
        FUSE,

        /** One frame: save it as is (better than no photo). */
        SINGLE,

        /** Nothing arrived: the shot fails. */
        NONE,
    }

    fun mergeFor(framesArrived: Int): Merge = when {
        framesArrived >= 2 -> Merge.FUSE
        framesArrived == 1 -> Merge.SINGLE
        else -> Merge.NONE
    }

    /** True once every bracket is accounted for: its image arrived or it was reported lost. */
    fun allAccountedFor(accounted: Int, expected: Int): Boolean = accounted >= expected

    /**
     * How long after the burst is submitted the watchdog merges what arrived: [BURST_TIMEOUT_MS],
     * plus the longest possible exposure of each frame when the brackets are manual.
     */
    fun watchdogMs(manual: Boolean, maxExposureNs: Long, frames: Int): Long =
        BURST_TIMEOUT_MS + if (manual) maxExposureNs / 1_000_000L * frames else 0L

    /**
     * Size (width to height) for the second fusion attempt at about [maxPixels], keeping the aspect
     * ratio, or null when the frames are no bigger than that already (retrying wouldn't help).
     */
    fun fallbackSize(width: Int, height: Int, maxPixels: Long = FALLBACK_PIXELS): Pair<Int, Int>? {
        val px = width.toLong() * height
        if (px <= maxPixels || width <= 0 || height <= 0) return null
        val scale = Math.sqrt(maxPixels.toDouble() / px)
        return (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
    }

    /** The frame saved alone when fusion fails: the middle (normal) exposure of those that arrived. */
    fun fallbackFrameIndex(framesArrived: Int): Int = framesArrived / 2
}
