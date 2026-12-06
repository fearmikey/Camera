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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Stable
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
 * The countdown of a Night capture, shared by [NightCaptureDial] and the ring around the stop
 * button ([ShutterButton]'s stopProgress) so both start and move together. Made by
 * [rememberNightCountdown].
 */
@Stable
class NightCountdown {
    /** Length of the scale: the first estimate of this capture (0 while none is running). */
    var totalMs by mutableFloatStateOf(0f)
        internal set
    /** Shown time left; never goes up during a capture. */
    var remainingMs by mutableFloatStateOf(0f)
        internal set
    /** 0 at the shutter press, 1 at the end of the burst. */
    val progress: Float get() = if (totalMs <= 0f) 0f else (1f - remainingMs / totalMs).coerceIn(0f, 1f)
}

/** The stage reports that drive a [NightCountdown]: metering (holds) and exposing (runs). */
internal fun CaptureStage?.countsDown(): Boolean =
    this != null && (phase == CapturePhase.EXPOSING || (phase == CapturePhase.METERING && remainingMs > 0L))

/**
 * Runs a [NightCountdown] from the engine's [stage] reports. It appears with the first report
 * (metering, at the shutter press) at that estimate and holds there while the camera meters;
 * once frames are exposed it runs down in real time toward each new estimate. It never goes
 * up: when an estimate is longer than what is shown (the measured frame pace is slower than
 * planned), it slows down so that it reaches zero together with that estimate instead.
 */
@Composable
fun rememberNightCountdown(stage: CaptureStage?): NightCountdown {
    val countdown = remember { NightCountdown() }
    // Set before the first frame is drawn, so the dial never shows an empty scale.
    if (stage.countsDown() && countdown.totalMs == 0f) {
        countdown.totalMs = stage!!.remainingMs.toFloat()
        countdown.remainingMs = countdown.totalMs
    }
    LaunchedEffect(stage == null) {
        // The capture ended: the next one starts a new scale.
        if (stage == null) {
            countdown.totalMs = 0f
            countdown.remainingMs = 0f
        }
    }
    LaunchedEffect(stage) {
        if (stage?.phase != CapturePhase.EXPOSING) return@LaunchedEffect
        val reported = stage.remainingMs.toFloat()
        val start = withFrameNanos { it }
        var last = start
        while (true) {
            withFrameNanos { now ->
                val target = (reported - (now - start) / 1e6f).coerceAtLeast(0f)
                val stepMs = (now - last) / 1e6f
                last = now
                countdown.remainingMs = countdownStep(countdown.remainingMs, target, stepMs)
            }
        }
    }
    return countdown
}

/**
 * One frame of a [NightCountdown]: the time left to show after [stepMs] when [shown] was shown
 * and the current estimate is [target]. At or below what is shown it eases down to the
 * estimate (at least in real time, closing a tenth of the gap per 10 ms); above it, it slows down so both reach zero together.
 * Never more than [shown].
 */
internal fun countdownStep(shown: Float, target: Float, stepMs: Float): Float =
    if (target <= shown) {
        val blend = (stepMs / 100f).coerceIn(0f, 1f)
        minOf(shown - stepMs.coerceAtMost(shown - target), shown + (target - shown) * blend)
    } else {
        (shown - stepMs * shown / target).coerceAtLeast(0f)
    }

/**
 * Countdown of a Night capture: the seconds left in a pill above a dial whose scale (a tall
 * tick per second, from the start of the burst to its end) slides left under a fixed marker.
 * Shown from the shutter press (the engine's metering report) until the frames are in; it
 * reads [countdown], the clock the stop button's ring follows too.
 */
@Composable
fun NightCaptureDial(countdown: NightCountdown, stage: CaptureStage?, modifier: Modifier = Modifier) {
    val totalMs = countdown::totalMs
    val remainingMs = countdown::remainingMs
    val seconds by remember { derivedStateOf { ceil(remainingMs() / 1000f).toInt().coerceAtLeast(1) } }
    val accent = CameraHighlight

    AnimatedVisibility(
        visible = stage.countsDown() && countdown.totalMs > 0f,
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
                val total = totalMs()
                val elapsed = total - remainingMs()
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
            NightCaptureDial(rememberNightCountdown(CaptureStage(CapturePhase.EXPOSING, remainingMs = 2000)), CaptureStage(CapturePhase.EXPOSING, remainingMs = 2000))
        }
    }
}
