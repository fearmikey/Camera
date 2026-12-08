package com.fearmikey.camera.ui.camera

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.Iso
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.ShutterSpeed
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fearmikey.camera.domain.model.AstroCapabilities
import com.fearmikey.camera.domain.model.AstroConfig
import com.fearmikey.camera.domain.model.AstroPhase
import com.fearmikey.camera.domain.model.AstroSessionState
import com.fearmikey.camera.domain.model.AstroStops
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

/*
 * Astro mode UI. Before a session: a row of value chips above the shutter (where the zoom row
 * sits), each opening its dial, so the whole setup reads at a glance. During a session: a
 * black, red-on-black screen (keeps your night vision and doesn't light up the scene) with the
 * frame count, the current exposure as a ring, and a Stop button.
 */

enum class AstroTool { ISO, SHUTTER, WHITE_BALANCE, FOCUS, FRAMES, GAP }

/**
 * Astro settings floating above the shutter. [selected] is the open dial (null = closed);
 * tapping a chip opens its dial, tapping it again closes it.
 */
@Composable
fun AstroPanel(
    config: AstroConfig,
    capabilities: AstroCapabilities?,
    selected: AstroTool?,
    onSelect: (AstroTool?) -> Unit,
    onConfigChange: (AstroConfig) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // No hints in Astro: a lens without manual exposure just shows no settings (the shutter
        // then reports the error).
        if (capabilities != null && !capabilities.manualSensor) return@Column
        if (selected != null && capabilities != null) {
            AstroDial(selected, config, capabilities, onConfigChange)
        }
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        ) {
            val chip = @Composable { tool: AstroTool, text: String ->
                AstroChip(text, selected = tool == selected) { onSelect(if (tool == selected) null else tool) }
            }
            chip(AstroTool.ISO, "ISO ${config.iso}")
            chip(AstroTool.SHUTTER, AstroStops.formatShutter(config.shutterNs))
            chip(AstroTool.WHITE_BALANCE, config.kelvin?.let { "${it}K" } ?: "Auto WB")
            if ((capabilities?.maxFocusDiopters ?: 1f) > 0f) {
                chip(AstroTool.FOCUS, "Focus ${AstroStops.formatFocus(config.focusDiopters)}")
            }
            chip(AstroTool.FRAMES, if (config.frames <= 0) "∞ frames" else "${config.frames} frames")
            chip(AstroTool.GAP, AstroStops.formatGap(config.gapMs))
            if (capabilities?.raw != false) {
                AstroChip(if (config.saveRaw) "RAW + JPEG" else "JPEG", selected = false, checked = config.saveRaw) {
                    onConfigChange(config.copy(saveRaw = !config.saveRaw))
                }
            }
        }
    }
}

@Composable
private fun AstroChip(text: String, selected: Boolean, checked: Boolean? = null, onClick: () -> Unit) {
    val bg by animateColorAsState(if (selected) CameraHighlight else Color.Black.copy(alpha = 0.6f), tween(160), label = "astroChipBg")
    val fg by animateColorAsState(if (selected) OnCameraHighlight else Color.White, tween(160), label = "astroChipFg")
    Text(
        text,
        color = if (checked == false) fg.copy(alpha = 0.6f) else fg,
        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
        maxLines = 1,
        modifier = Modifier
            .clip(CircleShape)
            .background(bg)
            .then(if (checked == true) Modifier.border(1.5.dp, CameraAccent, CircleShape) else Modifier)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
    )
}

/** The open dial: stops snap like a real camera's (1/3-stop ISO, common shutter times, 100 K steps). */
@Composable
private fun AstroDial(
    tool: AstroTool,
    config: AstroConfig,
    caps: AstroCapabilities,
    onConfigChange: (AstroConfig) -> Unit,
) {
    when (tool) {
        AstroTool.ISO -> StopDial(
            stops = AstroStops.isoStops(caps.isoRange),
            current = config.iso,
            format = { "ISO $it" },
            label = { if (it in setOf(100, 400, 1600, 6400)) "$it" else null },
            icon = { DialIcon(Icons.Default.Iso) },
            onValue = { onConfigChange(config.copy(iso = it)) },
        )
        AstroTool.SHUTTER -> StopDial(
            stops = AstroStops.shutterStops(caps.exposureRangeNs.first..caps.maxShutterNs),
            current = config.shutterNs,
            format = AstroStops::formatShutter,
            label = { ns -> AstroStops.formatShutter(ns).takeIf { ns / 1_000_000_000L in setOf(1L, 10L, 30L, 60L) && ns % 1_000_000_000L == 0L } },
            icon = { DialIcon(Icons.Default.ShutterSpeed) },
            onValue = { onConfigChange(config.copy(shutterNs = it)) },
        )
        AstroTool.WHITE_BALANCE -> StopDial(
            stops = AstroStops.kelvins,
            current = config.kelvin ?: 4000,
            format = { if (config.kelvin == null) "Auto WB" else "${it}K" },
            label = { if (it % 1000 == 0) "$it" else null },
            icon = { AutoButton(selected = config.kelvin == null) { onConfigChange(config.copy(kelvin = null)) } },
            trailingIcon = { DialIcon(Icons.Default.Thermostat) },
            dimmed = config.kelvin == null,
            onValue = { onConfigChange(config.copy(kelvin = it)) },
        )
        AstroTool.FOCUS -> {
            // Stars only need the last few diopters: 1 m to infinity, finely.
            val max = caps.maxFocusDiopters.coerceAtMost(FOCUS_DIAL_MAX_DIOPTERS)
            ProDial(
                valueText = "Focus ${AstroStops.formatFocus(config.focusDiopters)}",
                position = (config.focusDiopters / max).coerceIn(0f, 1f),
                tickCount = 41,
                isMajor = { it % 10 == 0 },
                tickLabel = { null },
                snapToTicks = false,
                onPosition = { f -> onConfigChange(config.copy(focusDiopters = if (f < 0.01f) 0f else f * max)) },
                leading = { InfinityButton(selected = config.focusDiopters == 0f) { onConfigChange(config.copy(focusDiopters = 0f)) } },
                trailing = { DialIcon(Icons.Default.CenterFocusStrong) },
            )
        }
        AstroTool.FRAMES -> StopDial(
            stops = AstroStops.frames,
            current = config.frames,
            format = AstroStops::formatFrames,
            label = { if (it == 0) "∞" else if (it in setOf(10, 100, 500)) "$it" else null },
            icon = { DialIcon(Icons.Default.Repeat) },
            onValue = { onConfigChange(config.copy(frames = it)) },
            // "Until stopped" (0) sits at the end of the dial, so match it exactly, not by ratio.
            indexOf = { stops, v -> stops.indexOf(v).takeIf { it >= 0 } ?: AstroStops.nearestIndex(stops.filter { it > 0 }, v) },
        )
        AstroTool.GAP -> StopDial(
            stops = AstroStops.gapsMs,
            current = config.gapMs,
            format = AstroStops::formatGap,
            label = { if (it == 0L) "0" else if (it in setOf(5_000L, 30_000L)) "${it / 1000}s" else null },
            icon = { DialIcon(Icons.Default.Timer) },
            onValue = { onConfigChange(config.copy(gapMs = it)) },
            indexOf = { stops, v -> stops.indices.minBy { kotlin.math.abs(stops[it] - v) } },
        )
    }
}

@Composable
private fun <T : Number> StopDial(
    stops: List<T>,
    current: T,
    format: (T) -> String,
    label: (T) -> String?,
    icon: @Composable () -> Unit,
    onValue: (T) -> Unit,
    trailingIcon: @Composable () -> Unit = {},
    dimmed: Boolean = false,
    indexOf: (List<T>, T) -> Int = { s, v -> AstroStops.nearestIndex(s, v) },
) {
    if (stops.isEmpty()) return
    val span = (stops.size - 1).coerceAtLeast(1)
    val index = indexOf(stops, current).coerceIn(0, stops.lastIndex)
    ProDial(
        valueText = format(stops[index]),
        position = index / span.toFloat(),
        tickCount = stops.size,
        isMajor = { label(stops[it]) != null },
        tickLabel = { label(stops[it]) },
        snapToTicks = true,
        onPosition = { f ->
            val i = (f * span).roundToInt().coerceIn(0, stops.lastIndex)
            if (i != index || dimmed) onValue(stops[i])
        },
        leading = icon,
        trailing = trailingIcon,
        dimmed = dimmed,
    )
}

@Composable
private fun InfinityButton(selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .size(30.dp)
            .clip(CircleShape)
            .background(if (selected) CameraAccent else Color.Transparent)
            .border(1.5.dp, if (selected) CameraAccent else Color.White.copy(alpha = 0.8f), CircleShape)
            .semantics { contentDescription = "Focus at infinity" }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text("∞", color = if (selected) OnCameraAccent else Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
    }
}

// ---------------------------------------------------------------------------------------------
// Running session
// ---------------------------------------------------------------------------------------------

/** Deep red on black: readable in the dark without spoiling night vision or lighting the foreground. */
private val NightRed = Color(0xFFE0483A)
private val NightRedDim = Color(0xFF8C2B22)
private val NightRedFaint = Color(0xFF3A1210)

/**
 * Covers the whole screen while a session runs, at minimum brightness. Back, the volume
 * shutter and the Stop button end the session (CameraViewModel.stopAstroSession).
 */
@Composable
fun AstroSessionOverlay(session: AstroSessionState, onStop: () -> Unit, modifier: Modifier = Modifier) {
    val activity = LocalContext.current.findActivity()
    // MainActivity keeps the screen on while resumed (turning it off would end the session).
    DisposableEffect(Unit) {
        val window = activity?.window
        val previous = window?.attributes?.screenBrightness
        if (window != null) window.attributes = window.attributes.apply { screenBrightness = 0.01f }
        onDispose {
            if (window != null && previous != null) {
                window.attributes = window.attributes.apply { screenBrightness = previous }
            }
        }
    }

    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = SystemClock.elapsedRealtime()
            delay(200)
        }
    }
    var freeBytes by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(Unit) {
        while (true) {
            freeBytes = withContext(Dispatchers.IO) {
                runCatching { StatFs(Environment.getExternalStorageDirectory().path).availableBytes }.getOrNull()
            }
            delay(15_000)
        }
    }

    val config = session.config
    val shutterMs = (config.shutterNs / 1_000_000L).coerceAtLeast(1L)
    val exposedMs = (now - session.exposureStartedAtElapsedMs).coerceAtLeast(0L)
    val ring = when (session.phase) {
        AstroPhase.EXPOSING -> (exposedMs.toFloat() / shutterMs).coerceIn(0f, 1f)
        else -> 0f
    }
    val status = when (session.phase) {
        AstroPhase.STARTING -> "Opening the camera"
        AstroPhase.STOPPING -> "Stopping, saving the last frames"
        AstroPhase.WAITING -> {
            val left = session.waitUntilElapsedMs - now
            if (left > 300) "Next frame in ${((left + 999) / 1000)}s" else "Saving"
        }
        AstroPhase.EXPOSING -> {
            val left = shutterMs - exposedMs
            if (left > 0) "Exposing, ${AstroStops.formatDuration(left + 999)} left" else "Reading out"
        }
    }

    Box(
        modifier
            .fillMaxSize()
            .background(Color.Black)
            // Take every touch so nothing underneath reacts.
            .pointerInput(Unit) {
                awaitEachGesture {
                    do {
                        val event = awaitPointerEvent()
                        event.changes.forEach { it.consume() }
                    } while (event.changes.any { it.pressed })
                }
            },
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("Astro", color = NightRed, style = MaterialTheme.typography.titleMedium)
            Text(
                session.folder ?: "",
                color = NightRedDim,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
            )
            Spacer(Modifier.weight(1f))

            Box(Modifier.size(260.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxSize()) {
                    val stroke = 6.dp.toPx()
                    val inset = stroke / 2
                    val arcSize = Size(size.width - stroke, size.height - stroke)
                    drawArc(NightRedFaint, 0f, 360f, false, Offset(inset, inset), arcSize, style = Stroke(stroke))
                    if (ring > 0f) {
                        drawArc(
                            NightRed, -90f, 360f * ring, false, Offset(inset, inset), arcSize,
                            style = Stroke(stroke, cap = StrokeCap.Round),
                        )
                    }
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        "${session.framesSaved}",
                        color = NightRed,
                        fontSize = 72.sp,
                        fontWeight = FontWeight.Light,
                        style = MaterialTheme.typography.displayLarge.copy(fontFeatureSettings = "tnum"),
                    )
                    Text(
                        if (config.frames > 0) "of ${config.frames} saved" else "frames saved",
                        color = NightRedDim,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
            Spacer(Modifier.height(20.dp))
            Text(status, color = NightRed, style = MaterialTheme.typography.titleSmall)

            Spacer(Modifier.weight(1f))
            val settings = buildString {
                append("ISO ${config.iso}")
                append("   ${AstroStops.formatShutter(config.shutterNs)}   ")
                append(config.kelvin?.let { "${it}K" } ?: "Auto WB")
                append("   Focus ${AstroStops.formatFocus(config.focusDiopters)}")
                if (config.gapMs > 0) append("   ${AstroStops.formatGap(config.gapMs)}")
            }
            Text(settings, color = NightRedDim, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
            session.lastExposureNs?.let { ns ->
                // What the camera really did: shows at once whether a long exposure took.
                // Flag a camera that overrode the ISO (long exposures) or the exposure.
                val isoOff = session.lastIso?.let { kotlin.math.abs(it - config.iso) > config.iso * 0.15 } == true
                val iso = session.lastIso?.let { " at ISO $it" + if (isoOff) " (camera's choice)" else "" } ?: ""
                Text(
                    "Last frame: ${AstroStops.formatShutter(ns)}$iso",
                    color = NightRedDim,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            Spacer(Modifier.height(6.dp))
            val running = AstroStops.formatDuration(now - session.startedAtElapsedMs)
            val left = config.plannedDurationMs?.let { planned ->
                val remaining = planned - (now - session.startedAtElapsedMs)
                if (remaining > 0) ", about ${AstroStops.formatDuration(remaining)} left" else null
            } ?: ""
            Text("Running $running$left", color = NightRedDim, style = MaterialTheme.typography.labelMedium)
            freeBytes?.let {
                Text(
                    String.format(Locale.US, "%.1f GB free", it / 1e9),
                    color = if (it < LOW_STORAGE_BYTES) NightRed else NightRedDim,
                    style = MaterialTheme.typography.labelMedium,
                )
            }

            Spacer(Modifier.height(28.dp))
            val stopping = session.phase == AstroPhase.STOPPING
            Box(
                Modifier
                    .size(76.dp)
                    .clip(CircleShape)
                    .border(3.dp, if (stopping) NightRedDim else NightRed, CircleShape)
                    .semantics { contentDescription = "Stop Astro session" }
                    .clickable(enabled = !stopping, onClick = onStop),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(26.dp).background(if (stopping) NightRedDim else NightRed, RoundedCornerShape(6.dp)))
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private const val FOCUS_DIAL_MAX_DIOPTERS = 1f
private const val LOW_STORAGE_BYTES = 2_000_000_000L
