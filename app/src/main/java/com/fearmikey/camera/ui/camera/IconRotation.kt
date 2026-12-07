package com.fearmikey.camera.ui.camera

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember

/**
 * Turn angle for the on-screen glyphs, which stay upright while the UI itself stays portrait.
 * CameraViewModel.orientationState gives 0/90/180/270; the glyphs turn the short way to it
 * (0 -> 270 is a 90-degree turn back, not three quarters forward), so the angle keeps going
 * past 360 or below 0 instead of wrapping.
 */
object IconRotation {
    /** The angle closest to [current] that shows [orientation] (degrees, any multiple of 360 apart). */
    fun next(current: Float, orientation: Int): Float {
        var delta = (orientation - current) % 360f
        if (delta > 180f) delta -= 360f else if (delta <= -180f) delta += 360f
        return current + delta
    }
}

/** Animated glyph angle for [orientation]; read it in the draw phase (graphicsLayer) where possible. */
@Composable
fun animateIconRotation(orientation: Int, label: String = "iconRotation"): State<Float> {
    // Plain holder, not state: the target only changes when [orientation] does.
    val target = remember { floatArrayOf(orientation.toFloat()) }
    target[0] = IconRotation.next(target[0], orientation)
    return animateFloatAsState(
        targetValue = target[0],
        animationSpec = spring(stiffness = Spring.StiffnessLow),
        label = label,
    )
}
