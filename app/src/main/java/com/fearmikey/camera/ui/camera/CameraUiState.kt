package com.fearmikey.camera.ui.camera

import android.net.Uri
import com.fearmikey.camera.domain.model.CaptureType
import com.fearmikey.camera.domain.model.CameraMode
import com.fearmikey.camera.domain.model.CapturePhase
import com.fearmikey.camera.domain.model.CapturePipeline
import com.fearmikey.camera.domain.model.CaptureStage
import com.fearmikey.camera.domain.model.CameraModes
import com.fearmikey.camera.domain.model.LensRow
import com.fearmikey.camera.domain.model.ModeCapabilities
import com.fearmikey.camera.domain.model.RearLens
import com.fearmikey.camera.domain.model.ProConfig
import com.fearmikey.camera.domain.model.CameraHardwareCapabilities
import com.fearmikey.camera.domain.model.UserPreferences
import com.fearmikey.camera.domain.model.ScannedCode
import androidx.compose.runtime.Stable
import androidx.compose.ui.geometry.Offset

/** Outcome of the autofocus scan a tap or long-press started. */
enum class FocusStatus {
    SCANNING,
    FOCUSED,
    /** Nothing sharp there: the spot is still metered, the lens is back on continuous autofocus. */
    FAILED,
}

/**
 * What a tap or long-press on the viewfinder holds, until it is released (the camera turns
 * away, another tap, a mode/camera switch, the camera session restarts).
 */
@Stable
data class FocusState(
    /** Normalized (0..1) viewfinder position. */
    val point: Offset,
    val status: FocusStatus = FocusStatus.SCANNING,
    /**
     * Long-press AE/AF lock: focus and exposure stay as they are while the picture is
     * recomposed. Turning the camera doesn't release it.
     */
    val isPinned: Boolean = false,
    /**
     * Full-size ring with the brightness slider (the first seconds, and while adjusting);
     * afterwards the ring shrinks to a marker that shows the hold is still on.
     */
    val isExpanded: Boolean = true,
)

/**
 * Device attitude for the levelers (from CameraViewModel's rotation sensor). The UI is
 * portrait-locked, so screen axes equal device axes.
 */
@Stable
data class LevelState(
    /** Roll in the screen plane, degrees: 0 = upright portrait, +-90 = landscape. */
    val roll: Float = 0f,
    /** Held in landscape (not pointing up/down): shows the horizon leveler. */
    val isLandscape: Boolean = false,
    /** Camera has pointed (nearly) straight down for a moment: shows the top-down leveler. */
    val isFacingDown: Boolean = false,
    /** Tilt away from straight down, degrees: + = right edge raised. */
    val downTiltX: Float = 0f,
    /** Tilt away from straight down, degrees: + = top edge raised. */
    val downTiltY: Float = 0f,
)

/**
 * Live zoom (CameraViewModel.zoomState). Kept out of [CameraUiState] because it changes every
 * frame while pinching or gliding to a preset; only the zoom row and the pinch handler read it,
 * so those updates don't recompose the whole camera screen.
 */
data class ZoomUiState(
    val level: Float = 1.0f,
    /** Preset the zoom is gliding to (CameraViewModel.animateZoomTo); null when not animating. */
    val target: Float? = null,
)

/** The first-launch setup's device check (CameraViewModel.deviceCheck): progress, then the result. */
data class DeviceCheckUiState(
    val running: Boolean = false,
    val step: com.fearmikey.camera.domain.model.DeviceCheckStep? = null,
    val report: com.fearmikey.camera.domain.model.DeviceReport? = null,
)

@Stable
data class CameraUiState(
    val captureType: CaptureType = CaptureType.PHOTO,
    val currentMode: CameraMode = CameraMode.PHOTO,
    val lastCapturedUri: Uri? = null,
    val isRecording: Boolean = false,
    val isPaused: Boolean = false,
    val recordingDuration: String = "00:00",
    val isProMode: Boolean = false,
    val isProcessing: Boolean = false,
    /** Photos captured but still being finished in the background (Portrait); the shutter is free. */
    val pendingSaves: Int = 0,
    val backgroundTaskMessage: String? = null,
    val isPanoramaCapturing: Boolean = false,
    val timerCountdown: Int? = null,
    /** 0..1 progress of the running multi-frame capture (CaptureEngine.setOnCaptureProgressListener). */
    val captureProgress: Float = 0f,
    /** Stage of the running hold-still capture (Night); null when idle or not reported yet. */
    val captureStage: CaptureStage? = null,
    /** Preset buttons for the current mode and camera (ZoomPolicy.presets). */
    val zoomPresets: List<Float> = listOf(0.6f, 1.0f, 2.0f),
    /** Zoom ratio -> label factor (CameraHardwareCapabilities.zoomLabelScale, e.g. 0.7 -> ".7x"). */
    val zoomLabelScale: Float = 1f,
    val proConfig: ProConfig = ProConfig(),
    val capabilities: CameraHardwareCapabilities? = null,
    val userPreferences: UserPreferences = UserPreferences(),
    /** [userPreferences] holds the stored values, not the defaults it starts with (MainActivity waits for it before choosing between the setup and the camera). */
    val preferencesLoaded: Boolean = false,
    val showSettingsSheet: Boolean = false,
    val isFrontCamera: Boolean = false,
    /** Exposure compensation in device steps (see capabilities.exposureStep). */
    val exposureIndex: Int = 0,
    /** Scene is dark: offer to switch to Night mode. */
    val lowLightSuggested: Boolean = false,
    /** Raw scene state from the engine's low-light monitor (rear camera, Photo mode). */
    val isLowLight: Boolean = false,
    /** Pipeline of the capture in progress, snapshotted at the shutter press; null when idle. */
    val capturePipeline: CapturePipeline? = null,
    /** QR codes/barcodes seen in the last few seconds (minus dismissed ones), first-seen order. */
    val scannedCodes: List<ScannedCode> = emptyList(),
    /** Codes shown in the result sheet (live scan snapshot or a picked image), null when closed. */
    val codeSheet: List<ScannedCode>? = null,
    /** Decoding a picked image is in progress. */
    val isScanningImage: Boolean = false,
    /** Slow-motion capture rates of the current camera (CaptureEngine.getSlowMotionFrameRates); empty = none. */
    val slowMotionRates: List<Int> = emptyList(),
    /** What Astro mode can do on the current lens (CaptureEngine.getAstroCapabilities); null until known. */
    val astroCapabilities: com.fearmikey.camera.domain.model.AstroCapabilities? = null,
    /** The running Astro session; null when none. The camera (and mode changes) are locked while set. */
    val astroSession: com.fearmikey.camera.domain.model.AstroSessionState? = null,
    /** Scan mode's review of the photo just taken (corners, look, preview); null otherwise. */
    val scanReview: ScanReview? = null,
    /** Rear lenses outside the default camera (CaptureEngine.getRearLenses); empty on most phones. */
    val rearLenses: List<RearLens> = emptyList(),
    /** The extra rear lens photo and video use (a [rearLenses] id); null = the default camera. */
    val rearLensId: String? = null,
    /** Video on the bound lens records through Camera2 (CaptureEngine.videoNeedsCamera2). */
    val videoViaCamera2: Boolean = false,
    /** The lens/zoom row (extra lenses + the main camera's presets) shown instead of the zoom presets; empty = plain presets. */
    val lensRow: List<LensRow.Entry> = emptyList(),
) {
    /**
     * What the current mode, camera and settings support, and which pipeline the next shot
     * runs. Same rule as HybridCaptureEngine's routing (ModeCapabilities).
     */
    val modeCaps: ModeCapabilities
        get() = ModeCapabilities.forMode(
            currentMode, isFrontCamera, userPreferences, isLowLight,
            manualExposure = isProMode && proConfig.hasManualExposure,
            videoViaCamera2 = videoViaCamera2,
        )

    /** A recording holds the camera through Camera2 (Slow motion, Time lapse, Video on a lens without CameraX profiles). */
    val isCamera2Recording: Boolean
        get() = isRecording && (CameraModes.isCamera2Video(currentMode) || (currentMode == CameraMode.VIDEO && videoViaCamera2))

    /** The next Photo shot will use the Night pipeline (flash setting Auto Night in a dark scene). */
    val autoNightActive: Boolean
        get() = modeCaps.autoNightActive

    /** The capture in progress reports [captureProgress] (Night / Auto Night, Long exposure, HDR). */
    val showsCaptureProgress: Boolean
        get() = capturePipeline?.reportsProgress == true

    /** A slow multi-frame capture is running under the full-screen progress overlay. */
    val showsProcessingOverlay: Boolean
        get() = isProcessing && capturePipeline?.showsProcessingOverlay == true

    /**
     * A Night capture is running with its viewfinder UI ("Hold still" pill, countdown dial,
     * stop shutter) instead of the overlay.
     */
    val isHoldStillCapture: Boolean
        get() = isProcessing && capturePipeline?.showsHoldStillUi == true

    /** The shutter is a stop button: the hold-still capture can still be finished early. */
    val canFinishCaptureEarly: Boolean
        get() = isHoldStillCapture && captureStage?.phase != CapturePhase.PROCESSING

    /** A slow multi-frame capture holds the camera: no mode changes, Back is swallowed. */
    val isSlowCapture: Boolean
        get() = showsProcessingOverlay || isHoldStillCapture
}

/** Which page of the scan review is showing. */
enum class ScanStep {
    /** The photo with the document outline, whose corners can be dragged. */
    ADJUST,
    /** The flattened page with its look, ready to save. */
    RESULT,
}

/**
 * Scan mode review. [source] is the photo (kept in memory, not saved), [corners] the outline
 * (DocumentQuad layout) and [detectedCorners] what detection found (null if nothing), for
 * Reset. [preview] is the flattened page at screen size for [corners] and [filter], null while
 * it renders.
 */
@androidx.compose.runtime.Immutable
data class ScanReview(
    val source: android.graphics.Bitmap,
    val corners: FloatArray,
    val detectedCorners: FloatArray?,
    val filter: com.fearmikey.camera.domain.model.ScanFilter,
    val step: ScanStep,
    val preview: android.graphics.Bitmap? = null,
    val saving: Boolean = false,
)
