package com.fearmikey.camera.domain.model

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Where the picture has drifted to, for Portrait's live blur without a face (PortraitFaceAnalyzer).
 *
 * The analyzer hides the blur while the picture moves faster than MOTION_START (0.15 frame
 * long sides per second), which suits an overlay that is a quarter second behind. Without a face,
 * though, what the overlay keeps sharp is the subject found by the depth network, and that runs
 * only every second or so (up to three): a slow pan under the movement threshold left that
 * subject where it was seconds ago while the scene slid on, so the blur trailed over the
 * subject and a sharp patch stayed behind. A subject therefore only fits the frames that are
 * less than [LIMIT] from where the picture was at its own frame (see [fits]).
 *
 * This follows the picture's position: the frame-to-frame shift of the picture as a whole
 * (portrait::frameMotion's median of a 4 x 4 grid, signed) added up, so a hand's shake back and
 * forth comes to nothing while a pan adds up. It used to add up the speed of any movement above
 * a still hand's jitter, whatever its direction: at 2x zoom a hand-held phone's shake added up
 * past [LIMIT] within a depth run of its own (0.7 to 1.2 s on a Pixel 10 Pro XL), so 3 of 7
 * subjects were stale on arrival and the focus memory was dropped for shake (2026-12-09 phone
 * test). Frames whose shift could not be measured (a jump of more than about half a long side
 * per second, or no texture) add their movement's size to a part that only grows ([Mark.unknown]),
 * so that what cannot be followed counts fully, as before.
 */
class PictureDrift {
    /** A position of the picture, in frame long sides since this tracker started. */
    data class Mark(val x: Double = 0.0, val y: Double = 0.0, val unknown: Double = 0.0)

    /** The picture's position now. */
    var mark: Mark = Mark()
        private set

    /**
     * Adds one frame: the picture's signed shift [dx], [dy] since the previous frame (long sides;
     * NaN = unknown), and the size of the frame's fastest movement [moved] (long sides), which
     * counts in full when the shift is unknown.
     */
    fun add(dx: Double, dy: Double, moved: Double) {
        mark = if (dx.isFinite() && dy.isFinite()) {
            mark.copy(x = mark.x + dx, y = mark.y + dy)
        } else if (moved.isFinite() && moved > 0.0) {
            mark.copy(unknown = mark.unknown + moved)
        } else {
            mark
        }
    }

    companion object {
        /** Drift after which a subject no longer fits: a little over the overlay's soft edge. */
        const val LIMIT = 0.04

        /** How far the picture is from where it was at [from] (long sides). */
        fun distance(to: Mark, from: Mark): Double = hypot(to.x - from.x, to.y - from.y) + abs(to.unknown - from.unknown)

        /** True while a subject found at [atSubject] still fits a frame at [atFrame]. */
        fun fits(atFrame: Mark, atSubject: Mark): Boolean = distance(atFrame, atSubject) < LIMIT

        /**
         * Drift after which the picture counts as another scene. A subject that no longer fits
         * is found again by the next depth run, and that run is told where the last one focused
         * so that it stays on the same thing (the blur used to jump between two things about as
         * good a subject). After this much movement the photographer has aimed at something
         * else, and the run decides afresh: turning to another subject moves the picture a
         * quarter of the frame or more.
         */
        const val SCENE_LIMIT = 0.15

        /** True while a frame at [atFrame] still shows the scene of a subject found at [atSubject]. */
        fun sameScene(atFrame: Mark, atSubject: Mark): Boolean = distance(atFrame, atSubject) < SCENE_LIMIT
    }
}
