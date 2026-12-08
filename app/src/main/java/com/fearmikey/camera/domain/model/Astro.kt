package com.fearmikey.camera.domain.model

import androidx.compose.runtime.Immutable
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Settings of an Astro session: a tripod interval shooter for star trails. Every frame uses
 * exactly these values (no auto exposure, no auto focus) so the frames stack cleanly.
 * Persisted in [UserPreferences.astro].
 */
@Immutable
data class AstroConfig(
    val iso: Int = 1600,
    val shutterNs: Long = 1_000_000_000L,
    /** Color temperature in Kelvin; null = auto white balance (may drift between frames). */
    val kelvin: Int? = 4000,
    /** Lens focus in diopters: 0 = infinity, larger = closer. */
    val focusDiopters: Float = 0f,
    /** Frames to take; 0 = keep going until stopped. */
    val frames: Int = 1,
    /** Pause after each frame before the next exposure starts. */
    val gapMs: Long = 0L,
    /** Also save a DNG of every frame (where the camera supports RAW). */
    val saveRaw: Boolean = true,
) {
    /** The values the camera can actually do (it would otherwise clamp them silently). */
    fun clampedTo(caps: AstroCapabilities): AstroConfig = copy(
        iso = iso.coerceIn(caps.isoRange),
        shutterNs = shutterNs.coerceIn(caps.exposureRangeNs.first, caps.maxShutterNs),
        kelvin = kelvin?.coerceIn(AstroStops.KELVIN_MIN, AstroStops.KELVIN_MAX),
        focusDiopters = if (caps.maxFocusDiopters > 0f) focusDiopters.coerceIn(0f, caps.maxFocusDiopters) else 0f,
        frames = frames.coerceAtLeast(0),
        gapMs = gapMs.coerceAtLeast(0L),
        saveRaw = saveRaw && caps.raw,
    )

    /** Wall-clock time of the planned session (null when it runs until stopped). */
    val plannedDurationMs: Long?
        get() = if (frames <= 0) null else frames * (shutterNs / 1_000_000L + gapMs)
}

/** What the Camera2 device of the current lens allows for Astro. */
@Immutable
data class AstroCapabilities(
    val isoRange: IntRange,
    /** SENSOR_INFO_EXPOSURE_TIME_RANGE, uncapped (the viewfinder's 1 s cap doesn't apply). */
    val exposureRangeNs: LongRange,
    /** MANUAL_SENSOR: manual ISO and exposure time are honored. Astro needs it. */
    val manualSensor: Boolean,
    val raw: Boolean,
    /** MANUAL_POST_PROCESSING plus calibration data: Kelvin is computed exactly, not mapped to a preset. */
    val exactWhiteBalance: Boolean,
    /** LENS_INFO_MINIMUM_FOCUS_DISTANCE; 0 = fixed-focus lens. */
    val maxFocusDiopters: Float,
    /** LENS_INFO_FOCUS_DISTANCE_CALIBRATION is not UNCALIBRATED: 0 diopters really is infinity. */
    val focusCalibrated: Boolean,
    /**
     * Longest exposure through Qualcomm's exposure-time-priority vendor controls
     * (org.codeaurora.qcamera3.iso_exp_priority.exposure_time_range), when it goes beyond
     * [exposureRangeNs]; null when the driver has no such controls. Experimental: in that mode
     * the camera chooses the ISO itself.
     */
    val extendedExposureMaxNs: Long? = null,
) {
    /** The longest shutter the dial offers, extended range included. */
    val maxShutterNs: Long get() = maxOf(exposureRangeNs.last, extendedExposureMaxNs ?: 0L)

    /** [shutterNs] needs the vendor long-exposure path (ISO then becomes automatic). */
    fun isExtended(shutterNs: Long): Boolean =
        extendedExposureMaxNs != null && shutterNs > exposureRangeNs.last
}

/** Values offered on the Astro dials (photographic stops), limited to what the camera allows. */
object AstroStops {
    const val KELVIN_MIN = 2500
    const val KELVIN_MAX = 7500
    const val KELVIN_STEP = 100

    private val ISO = listOf(
        50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600,
        2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800, 16000, 25600,
    )
    private val SHUTTER_S = listOf(
        0.25, 0.5, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 8.0, 10.0, 13.0, 15.0, 20.0, 25.0, 30.0,
        40.0, 50.0, 60.0, 90.0, 120.0,
    )

    /** Frame counts; 0 means until stopped (last on the dial). */
    val frames = listOf(1, 5, 10, 20, 30, 50, 75, 100, 150, 200, 300, 400, 500, 750, 1000, 0)
    val gapsMs = listOf(0L, 500L, 1_000L, 2_000L, 3_000L, 5_000L, 10_000L, 15_000L, 30_000L, 60_000L)
    val kelvins: List<Int> = (KELVIN_MIN..KELVIN_MAX step KELVIN_STEP).toList()

    fun isoStops(range: IntRange): List<Int> =
        withEnds(ISO.filter { it in range }, range.first, range.last)

    fun shutterStops(rangeNs: LongRange): List<Long> =
        withEnds(SHUTTER_S.map { (it * 1e9).roundToLong() }.filter { it in rangeNs }, null, rangeNs.last)

    /** Index of the stop closest to [value] (ratio-wise for ISO/shutter, so 1/3-stop errors look equal). */
    fun <T : Number> nearestIndex(stops: List<T>, value: T): Int {
        if (stops.isEmpty()) return 0
        val v = value.toDouble().coerceAtLeast(1e-9)
        return stops.indices.minBy { abs(kotlin.math.ln(stops[it].toDouble().coerceAtLeast(1e-9) / v)) }
    }

    /** Keeps the camera's real limits on the dial (e.g. a 32 s maximum, ISO 3200 maximum). */
    private fun <T : Comparable<T>> withEnds(stops: List<T>, first: T?, last: T): List<T> {
        val out = stops.toMutableList()
        if (first != null && (out.isEmpty() || out.first() > first) && first !in out) out.add(0, first)
        if (out.isEmpty() || out.last() < last) out.add(last)
        return out
    }

    /**
     * Fallback when the camera can't take an exact Kelvin white balance (no manual color
     * pipeline or calibration data): the closest fixed AWB preset, still the same on every frame.
     */
    fun presetFor(kelvin: Int): AstroWbPreset = when {
        kelvin < 3300 -> AstroWbPreset.INCANDESCENT
        kelvin < 4600 -> AstroWbPreset.FLUORESCENT
        kelvin < 6000 -> AstroWbPreset.DAYLIGHT
        else -> AstroWbPreset.CLOUDY_DAYLIGHT
    }

    fun formatShutter(ns: Long): String {
        val s = ns / 1e9
        return when {
            s >= 60 && s % 60 < 0.05 -> "${(s / 60).roundToInt()}m"
            s >= 60 -> "${(s / 60).toInt()}m ${(s % 60).roundToInt()}s"
            s >= 10 -> "${s.roundToInt()}s"
            s >= 0.95 -> String.format(Locale.US, "%.1fs", s).replace(".0s", "s")
            else -> "1/${(1 / s).roundToInt()}s"
        }
    }

    fun formatFrames(frames: Int): String = if (frames <= 0) "Until stopped" else "$frames frames"

    fun formatGap(ms: Long): String = when {
        ms <= 0L -> "No gap"
        ms < 1_000L -> String.format(Locale.US, "%.1fs gap", ms / 1000.0)
        else -> "${ms / 1000}s gap"
    }

    fun formatFocus(diopters: Float): String =
        if (diopters < 0.005f) "∞" else String.format(Locale.US, "%.1fm", 1f / diopters)

    /** "1h 05m", "12m 30s", "45s". */
    fun formatDuration(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return when {
            h > 0 -> String.format(Locale.US, "%dh %02dm", h, m)
            m > 0 -> String.format(Locale.US, "%dm %02ds", m, s)
            else -> "${s}s"
        }
    }
}

/** Fixed AWB presets [AstroStops.presetFor] maps a Kelvin value to (CONTROL_AWB_MODE_*). */
enum class AstroWbPreset { INCANDESCENT, FLUORESCENT, DAYLIGHT, CLOUDY_DAYLIGHT }

/** Progress of a running session, as reported by the engine (main thread). */
sealed interface AstroEvent {
    /** The camera is open; frames go to [folder] (MediaStore relative path). */
    data class Started(val folder: String, val config: AstroConfig) : AstroEvent

    /** Exposure of [frame] (1-based) began at [atElapsedMs] (SystemClock.elapsedRealtime). */
    data class Exposing(val frame: Int, val atElapsedMs: Long) : AstroEvent

    /** Pausing (the configured gap, or waiting for the storage to catch up) until [untilElapsedMs]. */
    data class Waiting(val untilElapsedMs: Long) : AstroEvent

    /**
     * [frame] is on disk; [uri] is its JPEG. [exposureNs] and [iso] are what the camera actually
     * used (from the capture result), so an extended exposure can be checked.
     */
    data class Saved(val frame: Int, val uri: String, val exposureNs: Long? = null, val iso: Int? = null) : AstroEvent

    /** The session ended; [error] is null when it finished or was stopped normally. */
    data class Finished(val framesSaved: Int, val folder: String?, val error: Exception?) : AstroEvent
}

enum class AstroPhase { STARTING, EXPOSING, WAITING, STOPPING }

/** UI state of a running session (CameraUiState.astroSession); null when idle. */
@Immutable
data class AstroSessionState(
    val config: AstroConfig,
    val startedAtElapsedMs: Long,
    val phase: AstroPhase = AstroPhase.STARTING,
    val folder: String? = null,
    /** Frame being exposed (1-based); 0 before the first. */
    val currentFrame: Int = 0,
    val exposureStartedAtElapsedMs: Long = 0L,
    val waitUntilElapsedMs: Long = 0L,
    val framesSaved: Int = 0,
    /** The session uses the vendor long-exposure path: ISO is chosen by the camera. */
    val extendedExposure: Boolean = false,
    /** Exposure and ISO the camera reported for the last saved frame. */
    val lastExposureNs: Long? = null,
    val lastIso: Int? = null,
)

/**
 * The session state after [event] (the UI's reducer; [AstroEvent.Finished] is handled by the
 * caller, which clears the session). Once stopping, the phase stays STOPPING.
 */
fun AstroSessionState.after(event: AstroEvent): AstroSessionState {
    val stopping = phase == AstroPhase.STOPPING
    return when (event) {
        is AstroEvent.Started -> copy(folder = event.folder, config = event.config)
        is AstroEvent.Exposing -> copy(
            phase = if (stopping) phase else AstroPhase.EXPOSING,
            currentFrame = event.frame,
            exposureStartedAtElapsedMs = event.atElapsedMs,
        )
        is AstroEvent.Waiting -> copy(
            phase = if (stopping) phase else AstroPhase.WAITING,
            waitUntilElapsedMs = event.untilElapsedMs,
        )
        is AstroEvent.Saved -> copy(
            framesSaved = framesSaved + 1,
            lastExposureNs = event.exposureNs ?: lastExposureNs,
            lastIso = event.iso ?: lastIso,
        )
        is AstroEvent.Finished -> this
    }
}
