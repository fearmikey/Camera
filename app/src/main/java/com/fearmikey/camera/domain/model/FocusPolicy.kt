package com.fearmikey.camera.domain.model

import kotlin.math.abs
import kotlin.math.cos

/** Rules of the tap-to-focus hold (CameraViewModel); pure so they can be unit-tested. */
object FocusPolicy {
    /** How far the camera may turn at 1x before a tap's focus hold is dropped. */
    const val RELEASE_DEG_AT_1X = 10f
    /** Hand shake stays well below this, so a tele hold isn't dropped by trembling. */
    const val MIN_RELEASE_DEG = 2.5f
    const val MAX_RELEASE_DEG = 14f

    /**
     * Turn (degrees) that drops a tap's hold at [zoom]. The view narrows with zoom, so the same
     * turn carries the subject further across the frame: 10 degrees is a nudge at 1x and more
     * than half the picture at 5x.
     */
    fun releaseAngleDeg(zoom: Float): Float =
        (RELEASE_DEG_AT_1X / zoom.coerceAtLeast(0.1f)).coerceIn(MIN_RELEASE_DEG, MAX_RELEASE_DEG)

    /**
     * Whether the camera has turned from [anchor] to [look] (unit viewing directions) by more
     * than [releaseAngleDeg].
     */
    fun hasTurnedAway(anchor: FloatArray, look: FloatArray, zoom: Float): Boolean {
        val dot = anchor[0] * look[0] + anchor[1] * look[1] + anchor[2] * look[2]
        return dot < cos(Math.toRadians(releaseAngleDeg(zoom).toDouble())).toFloat()
    }

    /**
     * A tap this close to the ring of a long-press lock (normalized viewfinder positions) brings
     * its brightness slider back instead of focusing somewhere new. The viewfinder is taller than
     * wide, so the same distance is a smaller share of its height.
     */
    fun isOnRing(tapX: Float, tapY: Float, ringX: Float, ringY: Float): Boolean =
        abs(tapX - ringX) <= RING_REACH_X && abs(tapY - ringY) <= RING_REACH_Y

    private const val RING_REACH_X = 0.11f
    private const val RING_REACH_Y = 0.08f
}
