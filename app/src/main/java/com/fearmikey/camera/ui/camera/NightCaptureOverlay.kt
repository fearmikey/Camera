package com.fearmikey.camera.ui.camera

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.fearmikey.camera.domain.model.CapturePhase
import com.fearmikey.camera.domain.model.CaptureStage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.ceil

// The viewfinder UI of a Night capture (CapturePipeline.showsHoldStillUi), modeled on Pixel's
// Night Sight: a status pill at the top, a motion reticle in the center and a countdown dial
// where the zoom row normally sits. The shutter is a stop button meanwhile (ShutterButton).

/**
 * "Hold still" while frames are exposed, "Move back" while the camera has drifted off its aim
 * (the reticle's target dot is outside the ring, see [NightCaptureReticle]), "Processing…" once the
 * frames are being merged.
 */
@Composable
fun NightCaptureStatusPill(processing: Boolean, motionFlow: StateFlow<Offset>, modifier: Modifier = Modifier) {
    val motion = motionFlow.collectAsState()
    // Derived, so sensor updates only recompose the pill when the answer changes.
    val offAim by remember { derivedStateOf { isOffAim(motion.value) } }
    Surface(color = ControlBackground, shape = RoundedCornerShape(10.dp), modifier = modifier) {
        AnimatedContent(
            targetState = when {
                processing -> "Processing…"
                offAim -> "Move back"
                else -> "Hold still"
            },
            transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) },
            label = "nightStatus",
        ) { status ->
            Text(
                text = status,
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
            )
        }
    }
}

/**
 * How far the aim may drift (degrees at 1x, CameraViewModel.captureMotion's unit) before the
 * dot leaves the ring: about a sixtieth of the frame, well within what the merge aligns.
 */
private const val AIM_TOLERANCE_DEG = 1f
private val ReticleRing = 14.dp
private val ReticleDot = 8.dp
private val ReticleMaxTravel = 34.dp
/** Dot color while the camera is off its aim. */
private val OffAimColor = Color(0xFFFFB74D)

private fun isOffAim(motion: Offset): Boolean = motion.getDistance() > AIM_TOLERANCE_DEG

/**
 * Center reticle: the ring (fixed in the middle of the viewfinder) is where the camera points
 * now, the dot is where it has to point: the aim when the shutter was pressed. The dot stays on
 * that spot of the scene, so it moves against the camera's drift ([motionFlow],
 * CameraViewModel.captureMotion; the ring's edge is [AIM_TOLERANCE_DEG]): turn the camera
 * toward the dot to bring it back into the ring. It turns amber outside the ring.
 */
@Composable
fun NightCaptureReticle(motionFlow: StateFlow<Offset>, modifier: Modifier = Modifier) {
    // Read in the draw phase: sensor updates redraw the reticle without recomposing.
    val motion = motionFlow.collectAsState()
    Canvas(modifier.size(96.dp).clearAndSetSemantics {}) {
        val offAim = isOffAim(motion.value)
        // Camera turned right -> the original aim is now left of the center.
        var offset = motion.value * (-ReticleRing.toPx() / AIM_TOLERANCE_DEG)
        val distance = offset.getDistance()
        val max = ReticleMaxTravel.toPx()
        if (distance > max) offset *= max / distance
        // A soft shadow keeps the white reticle readable on bright live frames.
        drawCircle(Color.Black.copy(alpha = 0.25f), radius = ReticleRing.toPx(), style = Stroke(3.5.dp.toPx()))
        drawCircle(Color.White, radius = ReticleRing.toPx(), style = Stroke(1.5.dp.toPx()))
        drawCircle(
            color = if (offAim) OffAimColor else Color.White.copy(alpha = 0.85f),
            radius = ReticleDot.toPx(),
            center = center + offset,
        )
    }
}

private val DialWidth = 264.dp
private val DialHeight = 44.dp
private val DialPerSecond = 55.dp
private const val DIAL_TICK_MS = 200f
private const val DIAL_TICKS_PER_SECOND = 5

/**
 * Countdown of a Night capture: the seconds left in a pill above a dial whose scale (a tall
 * tick per second, from the start of the burst to its end) slides left under a fixed marker.
 * Shown while [stage] is [CapturePhase.EXPOSING]; each report restarts the countdown from
 * its estimate and the dial eases over to it.
 */
@Composable
fun NightCaptureDial(stage: CaptureStage?, modifier: Modifier = Modifier) {
    // Length of the scale: the first estimate of this capture.
    val totalMs = remember { mutableFloatStateOf(0f) }
    val remainingMs = remember { mutableFloatStateOf(0f) }
    // Set before the first frame is drawn, so the dial never shows an empty scale.
    if (stage?.phase == CapturePhase.EXPOSING && totalMs.floatValue == 0f) {
        totalMs.floatValue = stage.remainingMs.toFloat()
        remainingMs.floatValue = stage.remainingMs.toFloat()
    }
    LaunchedEffect(stage) {
        if (stage?.phase != CapturePhase.EXPOSING) return@LaunchedEffect
        val reported = stage.remainingMs.toFloat()
        val start = withFrameNanos { it }
        var last = start
        while (true) {
            withFrameNanos { now ->
                val target = (reported - (now - start) / 1e6f).coerceAtLeast(0f)
                val blend = ((now - last) / 1e9f * 10f).coerceIn(0f, 1f)
                last = now
                remainingMs.floatValue += (target - remainingMs.floatValue) * blend
            }
        }
    }
    val seconds by remember { derivedStateOf { ceil(remainingMs.floatValue / 1000f).toInt().coerceAtLeast(1) } }
    val accent = CameraHighlight

    AnimatedVisibility(
        visible = stage?.phase == CapturePhase.EXPOSING,
        enter = fadeIn(tween(180)) + scaleIn(tween(220), initialScale = 0.92f),
        exit = fadeOut(tween(160)),
        modifier = modifier,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.clearAndSetSemantics { contentDescription = "$seconds seconds left" },
        ) {
            Box(
                modifier = Modifier
                    .background(accent, CircleShape)
                    .padding(horizontal = 13.dp, vertical = 3.dp)
            ) {
                Text(
                    text = "${seconds}s",
                    color = OnCameraHighlight,
                    style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                )
            }
            Canvas(
                Modifier
                    .size(DialWidth, DialHeight)
                    .clip(CircleShape)
                    .background(ControlBackground)
            ) {
                val total = totalMs.floatValue
                val elapsed = total - remainingMs.floatValue
                val perMs = DialPerSecond.toPx() / 1000f
                val centerY = size.height / 2f
                val edge = size.height / 2f
                val stroke = 1.5.dp.toPx()

                fun tick(timeMs: Float, major: Boolean) {
                    val x = size.width / 2f + (timeMs - elapsed) * perMs
                    // Ticks fade out toward the rounded ends.
                    val fade = ((minOf(x, size.width - x) - edge / 2f) / edge).coerceIn(0f, 1f)
                    if (fade <= 0f) return
                    val half = (if (major) 5.5.dp else 2.5.dp).toPx()
                    drawLine(
                        color = if (major) accent.copy(alpha = fade) else Color.White.copy(alpha = 0.45f * fade),
                        start = Offset(x, centerY - half),
                        end = Offset(x, centerY + half),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                }

                val ticks = (total / DIAL_TICK_MS).toInt()
                for (i in 0..ticks) tick(i * DIAL_TICK_MS, major = i % DIAL_TICKS_PER_SECOND == 0)
                // The end of the burst always gets a tall tick.
                if (total - ticks * DIAL_TICK_MS > DIAL_TICK_MS / 2f || ticks % DIAL_TICKS_PER_SECOND != 0) {
                    tick(total, major = true)
                }

                val markerWidth = 4.dp.toPx()
                val markerHeight = 15.dp.toPx()
                drawRoundRect(
                    color = accent,
                    topLeft = Offset((size.width - markerWidth) / 2f, centerY - markerHeight / 2f),
                    size = Size(markerWidth, markerHeight),
                    cornerRadius = CornerRadius(markerWidth / 2f),
                )
            }
        }
    }
}

@Preview(widthDp = 320, heightDp = 300, showBackground = true, backgroundColor = 0xFF777777)
@Composable
private fun NightCaptureOverlayPreview() {
    com.fearmikey.camera.ui.theme.ViewfinderTheme {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.width(320.dp).height(300.dp).padding(16.dp),
        ) {
            val motion = remember { MutableStateFlow(Offset(0.5f, -0.3f)) }
            NightCaptureStatusPill(processing = false, motionFlow = motion)
            NightCaptureReticle(motion)
            NightCaptureDial(CaptureStage(CapturePhase.EXPOSING, remainingMs = 2000))
        }
    }
}
