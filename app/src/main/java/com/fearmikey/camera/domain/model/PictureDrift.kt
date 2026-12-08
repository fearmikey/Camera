package com.fearmikey.camera.domain.model

/**
 * How far the picture has drifted, for Portrait's live blur without a face (PortraitFaceAnalyzer).
 *
 * The analyzer hides the blur while the picture moves faster than MOTION_START (0.15 frame
 * long sides per second), which suits an overlay that is a quarter second behind. Without a face,
 * though, what the overlay keeps sharp is the subject found by the depth network, and that runs
 * only every second or so (up to three): a slow pan under the movement threshold left that
 * subject where it was seconds ago while the scene slid on, so the blur trailed over the
 * subject and a sharp patch stayed behind. This integrates the speed above a still hand's
 * jitter into a running total; a subject only fits the frames whose total is less than
 * [LIMIT] past its own frame's (see [fits]).
 *
 * Calibrated with the app's frameMotion on a synthetic pan with sensor noise (640 x 480 at
 * 30 fps): a still picture measures about 0.01 /s and a pan reads about 20% high. With these
 * values a subject stops being used after about 0.05 long sides of pan at 0.06 to 0.12 /s,
 * where it used to stay for its whole life (0.18 to 0.36 long sides after three seconds).
 */
class PictureDrift(
    private val floor: Double = FLOOR,
) {
    /** Running total in frame long sides; only grows. */
    var total: Double = 0.0
        private set

    /** Adds one frame: the analyzer's (median) [speed] in long sides per second over [seconds]. */
    fun add(speed: Double, seconds: Double) {
        if (seconds <= 0.0 || speed.isNaN()) return
        total += (speed - floor).coerceAtLeast(0.0) * seconds
    }

    companion object {
        /**
         * Speed taken as a hand holding still (long sides per second). The comment on
         * MOTION_START in PortraitFaceAnalyzer: a viewfinder held still measured 0.01 to 0.05
         * in a screen recording; that jitter goes back and forth instead of adding up.
         */
        const val FLOOR = 0.03

        /** Drift after which a subject no longer fits: a little over the overlay's soft edge. */
        const val LIMIT = 0.04

        /** True while a subject found at drift [atSubject] still fits a frame at drift [atFrame]. */
        fun fits(atFrame: Double, atSubject: Double): Boolean = atFrame - atSubject < LIMIT
    }
}
