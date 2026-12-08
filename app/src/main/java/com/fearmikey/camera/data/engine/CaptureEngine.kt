package com.fearmikey.camera.data.engine

import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.lifecycle.LifecycleOwner
import android.graphics.Bitmap
import com.fearmikey.camera.data.engine.analysis.CodeScanFrame
import com.fearmikey.camera.data.engine.analysis.DocumentFrame
import com.fearmikey.camera.data.engine.analysis.PortraitFaceFrame
import com.fearmikey.camera.data.engine.gesture.GestureResult
import androidx.camera.core.MeteringPoint
import com.fearmikey.camera.domain.model.AstroCapabilities
import com.fearmikey.camera.domain.model.AstroConfig
import com.fearmikey.camera.domain.model.AstroEvent
import com.fearmikey.camera.domain.model.CameraMode
import com.fearmikey.camera.domain.model.CaptureStage
import com.fearmikey.camera.domain.model.ProConfig
import com.fearmikey.camera.domain.model.CameraHardwareCapabilities
import com.fearmikey.camera.domain.model.UserPreferences
import com.fearmikey.camera.domain.model.FlashMode
import com.fearmikey.camera.domain.model.PanoramaProgress
import com.fearmikey.camera.domain.model.RearLens

/**
 * Maps a normalized (0..1) viewfinder position to a metering point whose `size` is a fraction
 * of the frame. Returns null while the viewfinder is not laid out yet.
 */
typealias MeteringPointProvider = (x: Float, y: Float, size: Float) -> MeteringPoint?

interface CaptureEngine {
    fun bindToLifecycle(
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
        cameraSelector: CameraSelector = CameraSelector.DEFAULT_BACK_CAMERA,
        meteringPointProvider: MeteringPointProvider = { _, _, _ -> null }
    )
    fun setMode(mode: CameraMode)
    fun applySettings(prefs: UserPreferences)
    fun capturePhoto(onSuccess: (String) -> Unit, onError: (Exception) -> Unit)
    fun startPanorama(onSuccess: () -> Unit, onError: (Exception) -> Unit)
    fun stopPanorama(onSuccess: (String) -> Unit, onError: (Exception) -> Unit)
    fun startSlowMoVideo(onSuccess: () -> Unit, onError: (Exception) -> Unit)
    /** Stops the recording; exactly one of [onSuccess] (saved URI) or [onError] is called. */
    fun stopSlowMoVideo(onSuccess: (String) -> Unit, onError: (Exception) -> Unit)

    /**
     * Live view for Camera2 recordings (Slow motion, Time lapse), or null when the UI has none.
     * Picked up when the next recording starts. CameraX ignores it (its PreviewView keeps working).
     */
    fun setRecordingPreview(target: RecordingPreviewTarget?)

    /**
     * Slow-motion capture rates (fps, ascending) of the selected camera's facing; empty when it
     * has no constrained high-speed video. The recording uses SlowMotion.resolveFps of
     * UserPreferences.slowMotionFps against this list.
     */
    fun getSlowMotionFrameRates(): List<Int>
    fun pauseVideo()
    fun resumeVideo()
    fun captureVideoSnapshot(onSuccess: (String) -> Unit, onError: (Exception) -> Unit)
    fun updateManualConfig(config: ProConfig)
    fun getCapabilities(): CameraHardwareCapabilities?
    fun setProMode(enabled: Boolean)
    fun setZoom(ratio: Float)
    /**
     * Focuses and meters at a normalized (0..1) viewfinder position and holds both there until
     * [cancelFocus], another call, or a restart of the camera session
     * ([setOnFocusReleasedListener]).
     *
     * [onComplete] (main thread) reports whether the lens locked on the spot; cameras without
     * autofocus report true. After a failed scan the spot is still metered but the lens goes
     * back to continuous autofocus. A request replaced by a newer one reports nothing.
     *
     * [lock] is the long-press AE/AF lock: once focused, exposure is frozen too as soon as it
     * has settled on the spot, so the picture can be recomposed. Camera2 captures (Night, HDR,
     * RAW) then reuse the locked lens position instead of focusing on the spot again.
     */
    fun focusAt(x: Float, y: Float, lock: Boolean = false, onComplete: (Boolean) -> Unit = {})

    /** Drops what [focusAt] holds: back to continuous autofocus and normal metering. */
    fun cancelFocus()

    /**
     * Called (main thread) when the engine itself dropped what [focusAt] held because the
     * camera session restarted (a settings rebind, or the camera coming back from a Camera2
     * capture or recording).
     */
    fun setOnFocusReleasedListener(listener: () -> Unit)

    /**
     * Width / height of the visible viewfinder (portrait UI). Photos are cropped to what it
     * shows (the full-screen ratio crops the 4:3 stream) and Camera2 maps taps through it.
     */
    fun setViewfinderAspectRatio(widthOverHeight: Float)
    fun setFlashMode(flashMode: FlashMode)
    fun setTorchEnabled(enabled: Boolean)
    fun playShutterSound()
    fun playTimerTickSound()
    fun playStartRecordingSound()
    fun playStopRecordingSound()
    fun setGestureTriggerEnabled(enabled: Boolean)
    fun setOnGestureListener(listener: (GestureResult) -> Unit)

    /** Live sweep progress (main thread) between startPanorama and stopPanorama. */
    fun setOnPanoramaProgressListener(listener: (PanoramaProgress) -> Unit)

    /**
     * Device rotation as a [android.view.Surface] ROTATION_* constant. The UI is
     * portrait-locked, so this is what makes landscape photos/videos upright.
     */
    fun setTargetRotation(rotation: Int)

    /** Invoked on the main thread whenever a camera finishes binding (capabilities are then valid). */
    fun setOnCameraReadyListener(listener: () -> Unit)

    /** Exposure compensation in device steps (see CameraHardwareCapabilities.exposureRange). */
    fun setExposureCompensation(index: Int)

    /** Called (main thread) when the scene becomes dark enough to suggest Night mode, and when it brightens again. */
    fun setOnLowLightListener(listener: (Boolean) -> Unit)

    /**
     * Progress (main thread, 0..1, non-decreasing per capture) of slow multi-frame captures
     * (Night / Auto Night, Long exposure, HDR): metering, frames received, merge, save.
     * Single-frame captures report nothing.
     */
    fun setOnCaptureProgressListener(listener: (Float) -> Unit)

    /**
     * Stages (main thread) of a capture whose pipeline has CapturePipeline.showsHoldStillUi
     * (Night / Auto Night): metering, exposing with the estimated time left (re-reported as
     * frames arrive), then processing. Other captures report nothing.
     */
    fun setOnCaptureStageListener(listener: (CaptureStage) -> Unit)

    /**
     * Ends the frame burst of the running multi-frame capture now and merges what it has (a
     * few frames at least); the photo still arrives through [capturePhoto]'s callbacks. Does
     * nothing when no such capture is running or it is already merging.
     */
    fun finishCaptureEarly()

    /**
     * Live QR/barcode scanning updates (main thread) while scanning is active (PHOTO mode and
     * prefs.scanQrCodes); [CodeScanFrame.EMPTY] when scanning stops.
     */
    fun setOnCodeScanListener(listener: (CodeScanFrame) -> Unit)

    /**
     * Live face boxes (main thread) while in PORTRAIT mode, for the viewfinder overlay;
     * [PortraitFaceFrame.EMPTY] whenever the camera rebinds.
     */
    fun setOnPortraitFacesListener(listener: (PortraitFaceFrame) -> Unit)

    /**
     * Live document outline (main thread) while in SCAN mode, for the viewfinder overlay;
     * [DocumentFrame.EMPTY] whenever the camera rebinds.
     */
    fun setOnDocumentListener(listener: (DocumentFrame) -> Unit) = Unit

    /**
     * Scan mode: takes a photo into memory (upright, cropped to the viewfinder) and looks for the
     * document in it. [onCaptured] (main thread) gets the photo and the outline (DocumentQuad
     * layout), null when none was found. Nothing is saved yet.
     */
    fun captureDocument(onCaptured: (Bitmap, FloatArray?) -> Unit, onError: (Exception) -> Unit) {
        onError(UnsupportedOperationException("Scanning isn't available"))
    }

    /** Saves a finished scan as a JPEG; [onSuccess] (main thread) gets its URI. */
    fun saveDocument(page: Bitmap, onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        onError(UnsupportedOperationException("Scanning isn't available"))
    }

    /**
     * Called (main thread) when the capture in progress no longer needs the camera or the
     * shutter: its photo is finished in the background and still arrives through
     * [capturePhoto]'s onSuccess/onError. Portrait hands off once the frame is in memory, so the
     * next shot can be taken while the last one is blurred and saved.
     */
    fun setOnCaptureHandedOffListener(listener: () -> Unit)

    /**
     * The next Photo shot is taken as a Zoom Enhance burst (CapturePipeline.ZOOM_BURST, see
     * domain/model/ZoomBurst.kt): Zoom Enhance is on and the zoom is far enough past a lens. The
     * ViewModel asks at the shutter, so the capture counts as a Camera2 one while it runs.
     */
    fun plansZoomBurst(): Boolean

    /**
     * What Astro mode can do on the current lens (manual sensor, real exposure range, RAW,
     * exact Kelvin), or null when unknown. Reads camera characteristics: call off the main thread.
     */
    fun getAstroCapabilities(): AstroCapabilities? = null

    /**
     * Starts an Astro interval session (star trails) with [config] on the current lens. Events
     * arrive on the main thread; exactly one [AstroEvent.Finished] ends every session,
     * including failed starts.
     */
    fun startAstro(config: AstroConfig, onEvent: (AstroEvent) -> Unit) {
        onEvent(AstroEvent.Finished(0, null, UnsupportedOperationException("Astro needs Camera2")))
    }

    /** Ends the running Astro session (keeps the frames already taken). */
    fun stopAstro() = Unit

    /**
     * Rear lenses photo and video can switch to besides the default back camera, because it
     * can't reach them by zooming (LensCatalog / LensRow.extraLenses); empty on most phones.
     * Bind one with LensSelectors.forId. Reads camera characteristics: call off the main thread.
     */
    fun getRearLenses(): List<RearLens>

    /**
     * Video on the bound lens records through Camera2, because CameraX has no recorder
     * qualities (CamcorderProfile) for it: the UI shows the Camera2 recording preview while
     * recording, and zoom, snapshots and the CameraX-only video options don't apply. Known once
     * the camera is ready.
     */
    val videoNeedsCamera2: Boolean

    fun unbind()
}
