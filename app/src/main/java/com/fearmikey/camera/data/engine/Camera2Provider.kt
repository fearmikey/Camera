package com.fearmikey.camera.data.engine

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.location.Location
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.fearmikey.camera.data.engine.gesture.GestureResult
import com.fearmikey.camera.data.engine.processing.ImageProcessor
import com.fearmikey.camera.data.engine.processing.NightStacker
import com.fearmikey.camera.data.engine.processing.ZoomBurstMerger
import com.fearmikey.camera.domain.model.CapturePhase
import com.fearmikey.camera.domain.model.CaptureStage
import com.fearmikey.camera.data.repository.MediaSaver
import com.fearmikey.camera.domain.model.CameraHardwareCapabilities
import com.fearmikey.camera.domain.model.CameraMode
import com.fearmikey.camera.domain.model.CapturePipeline
import com.fearmikey.camera.domain.model.ExtendedZoom
import com.fearmikey.camera.domain.model.FlashMode
import com.fearmikey.camera.domain.model.FrameGeometry
import com.fearmikey.camera.domain.model.HdrBracket
import com.fearmikey.camera.domain.model.HighSpeedConfig
import com.fearmikey.camera.domain.model.SlowMotion
import com.fearmikey.camera.domain.model.ImageSaveMode
import com.fearmikey.camera.domain.model.LightMode
import com.fearmikey.camera.domain.model.ModeCapabilities
import com.fearmikey.camera.domain.model.NightExposure
import com.fearmikey.camera.domain.model.ProConfig
import com.fearmikey.camera.domain.model.UserPreferences
import com.fearmikey.camera.domain.model.ZoomBurst
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Direct Camera2 access for features CameraX cannot express:
 *  - Night: manual-exposure YUV burst merged by [NightStacker]
 *  - HDR: deterministic exposure bracket fused with OpenCV Mertens
 *  - RAW+JPEG stills (DNG via [DngCreator])
 *  - Slow motion via a constrained high-speed session + [MediaRecorder]
 *  - Astro: long manual-exposure interval shooting for star trails ([AstroCapture])
 *
 * The caller ([HybridCaptureEngine]) must release CameraX before calling into
 * this class and restore it afterwards. Callbacks may arrive on a background thread.
 */
class Camera2Provider(
    private val context: Context,
    private val processor: ImageProcessor,
    private val mediaSaver: MediaSaver,
    private val locationProvider: () -> Location?,
) : CaptureEngine {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var currentMode: CameraMode = CameraMode.PHOTO
    private var currentProConfig: ProConfig = ProConfig()
    /** Manual controls panel is on; [currentProConfig] only applies while it is. */
    @Volatile private var isProMode = false
    private var currentPrefs: UserPreferences = UserPreferences()
    private var currentCameraSelector: CameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
    private var currentZoomRatio: Float = 1.0f
    private var targetRotation: Int = Surface.ROTATION_0
    private var exposureIndex: Int = 0
    /** Visible viewfinder width / height (setViewfinderAspectRatio); null until measured. */
    @Volatile private var viewfinderWOverH: Float? = null
    /** Last tap (normalized viewfinder position) until cancelFocus or a camera switch. */
    @Volatile private var focusPoint: Pair<Float, Float>? = null
    /** Lens position (diopters) of a long-press lock (setLockedFocusDistance); null without one. */
    @Volatile private var lockedFocusDistance: Float? = null

    @Volatile private var progressListener: ((Float) -> Unit)? = null

    private fun reportProgress(progress: Float) {
        progressListener?.invoke(progress.coerceIn(0f, 1f))
    }

    @Volatile private var stageListener: ((CaptureStage) -> Unit)? = null

    /**
     * Ends the running stack's burst early (set by captureStack while it runs; must be run on
     * the background thread, see [finishCaptureEarly]).
     */
    @Volatile private var stackStopper: (() -> Unit)? = null

    // Recording state (Slow motion, Time lapse). Only touched on the background thread: start,
    // stop, pause and abort are all posted there, so a stop can't race a start that is still
    // opening the camera.
    private var mediaRecorder: MediaRecorder? = null
    private var slowMoUri: Uri? = null
    private var slowMoPfd: ParcelFileDescriptor? = null
    /** Surface over the UI's recording preview texture for the current recording. */
    private var recordingPreviewSurface: Surface? = null
    /** Bumped by every stop/abort; callbacks of an older start see a new value and back out. */
    private var recordingToken = 0
    @Volatile private var recordingPreview: RecordingPreviewTarget? = null
    /** Slow-motion configurations per camera id (static characteristics). */
    private val highSpeedConfigCache = java.util.concurrent.ConcurrentHashMap<String, List<HighSpeedConfig>>()
    /** getSlowMotionFrameRates per facing and chosen lens ("front", "back", or a LensSelectors id). */
    private val slowMotionRatesCache = java.util.concurrent.ConcurrentHashMap<String, List<Int>>()

    private fun startBackgroundThread() {
        if (backgroundThread == null) {
            backgroundThread = HandlerThread("Camera2Background").also { it.start() }
            backgroundHandler = Handler(backgroundThread!!.looper)
        }
    }

    private fun stopBackgroundThread() {
        val thread = backgroundThread ?: return
        backgroundThread = null
        backgroundHandler = null
        thread.quitSafely()
    }

    private fun handlerExecutor(): Executor =
        backgroundHandler?.let { h -> Executor { r -> h.post(r) } } ?: ContextCompat.getMainExecutor(context)

    private fun createSession(
        camera: CameraDevice,
        surfaces: List<Surface>,
        type: Int = SessionConfiguration.SESSION_REGULAR,
        onConfigured: (CameraCaptureSession) -> Unit,
        onFailed: () -> Unit,
    ) {
        val config = SessionConfiguration(
            type,
            surfaces.map { OutputConfiguration(it) },
            handlerExecutor(),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    onConfigured(session)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) = onFailed()
            }
        )
        camera.createCaptureSession(config)
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(cameraId: String, onOpened: (CameraDevice) -> Unit, onError: (Exception) -> Unit) {
        try {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    onOpened(camera)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cameraDevice == camera) cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cameraDevice == camera) cameraDevice = null
                    onError(Exception("Camera open error: $error"))
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            onError(e)
        }
    }

    private fun closeCamera() {
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        cameraDevice?.close()
        cameraDevice = null
    }

    override fun bindToLifecycle(
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider,
        cameraSelector: CameraSelector,
        meteringPointProvider: MeteringPointProvider
    ) {
        // Camera2 opens the device on demand; just remember which lens to use. A new lens
        // starts at 1x (like CameraX); the ViewModel then sends the mode's starting zoom.
        if (cameraSelector != currentCameraSelector) {
            currentZoomRatio = 1f
            focusPoint = null
            lockedFocusDistance = null
        }
        currentCameraSelector = cameraSelector
    }

    private val isFrontCamera: Boolean
        get() = currentCameraSelector == CameraSelector.DEFAULT_FRONT_CAMERA

    override fun setMode(mode: CameraMode) {
        currentMode = mode
    }

    override fun applySettings(prefs: UserPreferences) {
        currentPrefs = prefs
    }

    override fun getCapabilities(): CameraHardwareCapabilities? {
        val cameraId = findCameraId(currentCameraSelector) ?: return null
        val characteristics = cameraManager.getCameraCharacteristics(cameraId)

        val isoRange = characteristics[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE] ?: Range(100, 3200)
        val shutterSpeedRange =
            characteristics[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE] ?: Range(1_000_000L, 1_000_000_000L)
        val minFocusDistance = characteristics[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0.0f
        val zoomRange = characteristics[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE] ?: Range(1.0f, 10.0f)
        val isFront = characteristics[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_FRONT

        val labelScale = ZoomPresets.labelScale(cameraManager, cameraId, isFront)
        return CameraHardwareCapabilities(
            isoRange = isoRange,
            shutterSpeedRange = shutterSpeedRange,
            minFocusDistance = minFocusDistance,
            zoomRange = zoomRange,
            zoomPresets = ZoomPresets.compute(cameraManager, cameraId, zoomRange.lower, zoomRange.upper, isFront, labelScale),
            zoomLabelScale = labelScale,
        )
    }

    /**
     * Standalone entry point (HybridCaptureEngine calls [capture] with the pipeline it routed,
     * including Auto Night). Routes with [ModeCapabilities.pipelineFor] like the router does.
     */
    override fun capturePhoto(onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        val pipeline = ModeCapabilities.pipelineFor(
            currentMode, isFrontCamera, currentPrefs,
            manualExposure = isProMode && currentProConfig.hasManualExposure,
        )
        capture(if (pipeline.usesCamera2) pipeline else CapturePipeline.RAW_STILL, onSuccess, onError)
    }

    /** Runs one Camera2 still [pipeline] (Night, Long exposure, HDR or RAW + JPEG still). */
    fun capture(pipeline: CapturePipeline, onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        if (pipeline in setOf(CapturePipeline.VIDEO, CapturePipeline.SLOW_MO, CapturePipeline.TIME_LAPSE)) {
            onError(Exception("Use the record button in video modes."))
            return
        }
        if (pipeline == CapturePipeline.ASTRO) {
            onError(Exception("Astro sessions start with startAstro."))
            return
        }
        if (pipeline == CapturePipeline.ZOOM_BURST) {
            onError(Exception("Zoom Enhance bursts start with captureZoomBurst."))
            return
        }
        runCapture(onSuccess, onError) { camera, ok, err ->
            when (pipeline) {
                CapturePipeline.NIGHT -> captureStack(camera, StackKind.NIGHT, ok, err)
                CapturePipeline.LONG_EXPOSURE -> captureStack(camera, StackKind.LONG_EXPOSURE, ok, err)
                CapturePipeline.HDR -> captureHdr(camera, ok, err)
                else -> captureStill(camera, ok, err)
            }
        }
    }

    /** Opens the current lens and runs [block] with single-shot completion callbacks and a timeout. */
    private fun runCapture(
        onSuccess: (String) -> Unit,
        onError: (Exception) -> Unit,
        block: (CameraDevice, (String) -> Unit, (Exception) -> Unit) -> Unit,
    ) {
        startBackgroundThread()
        val cameraId = findCameraId(currentCameraSelector) ?: run {
            onError(Exception("No camera found"))
            return
        }
        // Guarantee exactly one completion callback and always release the device.
        val done = AtomicBoolean(false)
        val finishOk: (String) -> Unit = { uri ->
            if (done.compareAndSet(false, true)) {
                closeCamera()
                onSuccess(uri)
            }
        }
        val finishErr: (Exception) -> Unit = { e ->
            if (done.compareAndSet(false, true)) {
                closeCamera()
                onError(e)
            }
        }
        // Never leave the UI stuck in "processing" if a frame goes missing.
        backgroundHandler?.postDelayed({
            finishErr(java.util.concurrent.TimeoutException("Capture timed out"))
        }, CAPTURE_TIMEOUT_MS)
        openCamera(cameraId, { block(it, finishOk, finishErr) }, finishErr)
    }

    // ---------------------------------------------------------------------
    // Shared helpers
    // ---------------------------------------------------------------------

    /**
     * Converged auto-exposure. [boost] is CONTROL_POST_RAW_SENSITIVITY_BOOST (100 = none): in
     * dark scenes AE adds digital gain after RAW on many devices (e.g. Pixels). It must be
     * carried over into manual requests, otherwise the shot is darker than the preview.
     */
    private class Meter(val exposureNs: Long?, val iso: Int?, val boost: Int?, val focusDistance: Float?)

    private fun characteristics(camera: CameraDevice) = cameraManager.getCameraCharacteristics(camera.id)

    private fun supportsManualSensor(chars: CameraCharacteristics): Boolean =
        chars[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES]
            ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true

    private fun supportsRaw(chars: CameraCharacteristics): Boolean =
        chars[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES]
            ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) == true

    /** What the viewfinder shows (long/short); photos are cropped to it. Null = no crop. */
    private fun photoAspect(): Float? = FrameGeometry.photoAspect(currentPrefs.aspectRatio, viewfinderWOverH)

    /**
     * Output size for [format] of at most [maxPixels] matching the viewfinder ([aspect]), see
     * [FrameGeometry.pickSize]. [preferExact]: a size of exactly that shape if there is one
     * (the camera's JPEG is then saved without re-encoding).
     */
    private fun pickSize(
        chars: CameraCharacteristics,
        format: Int,
        maxPixels: Long,
        aspect: Float? = photoAspect(),
        preferExact: Boolean = false,
    ): Size {
        val sizes = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]?.getOutputSizes(format)
            ?.map { it.width to it.height }
        val picked = sizes?.let { FrameGeometry.pickSize(it, maxPixels, aspect, preferExact) }
            ?: return Size(1920, 1080)
        return Size(picked.first, picked.second)
    }

    /**
     * Makes an upright [bitmap] match the viewfinder: center crop to [photoAspect] and, for
     * front-camera selfies with "Keep selfies as seen", the preview's mirror image. Recycles
     * [bitmap] when a new one is made.
     */
    private fun finishBitmap(bitmap: Bitmap, chars: CameraCharacteristics): Bitmap {
        val view = photoAspect()?.let { FrameGeometry.centerCrop(bitmap.width, bitmap.height, it) }
            ?: FrameGeometry.Box(0, 0, bitmap.width, bitmap.height)
        // Zoom past the camera's maximum: crop further and scale back to the view's size.
        val box = ExtendedZoom.cropBox(view, extraCrop())
        val mirror = currentPrefs.mirrorSelfies && isFront(chars)
        if (!mirror && box.width == bitmap.width && box.height == bitmap.height) return bitmap
        val matrix = Matrix().apply {
            if (box.width != view.width) postScale(view.width.toFloat() / box.width, view.height.toFloat() / box.height)
            if (mirror) postScale(-1f, 1f)
        }
        return Bitmap.createBitmap(bitmap, box.left, box.top, box.width, box.height, matrix, true).also {
            if (it !== bitmap) bitmap.recycle()
        }
    }

    private fun isFront(chars: CameraCharacteristics): Boolean =
        chars[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_FRONT

    /** Tap-to-focus for a Camera2 capture: [region] in active-array coordinates. */
    private class TapMetering(val region: MeteringRectangle, val focus: Boolean)

    /**
     * The last tap ([focusPoint]) as a metering region, mapped from the viewfinder to the
     * sensor like CameraX's tap-to-focus. 3A regions are relative to the zoomed field of view
     * (CONTROL_ZOOM_RATIO), so zoom needs no correction. Null without a tap or region support.
     */
    private fun tapMetering(chars: CameraCharacteristics): TapMetering? {
        // A long-press lock replaces the tap: the picture has been recomposed since, so the
        // spot now shows something else. The lens position is reused and the frame metered whole.
        if (lockedFocus(chars) != null) return null
        val extra = extraCrop()
        // The tap is on the visible (cropped) view; map it into the camera's zoomed frame.
        val (x, y) = focusPoint?.let { (px, py) -> ExtendedZoom.visibleToFrame(px, extra) to ExtendedZoom.visibleToFrame(py, extra) }
            ?: return null
        val active = chars[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE] ?: return null
        val maxAf = chars[CameraCharacteristics.CONTROL_MAX_REGIONS_AF] ?: 0
        val maxAe = chars[CameraCharacteristics.CONTROL_MAX_REGIONS_AE] ?: 0
        val focus = maxAf > 0 && chars[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]
            ?.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) == true
        if (!focus && maxAe <= 0) return null
        val (ax, ay) = FrameGeometry.viewfinderToSensor(
            x, y, viewfinderWOverH,
            streamAspect = FrameGeometry.previewStreamAspect(currentPrefs.aspectRatio),
            activeAspect = FrameGeometry.longOverShort(active.width(), active.height()),
            sensorOrientation = chars[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90,
            isFront = isFront(chars),
        )
        val w = (active.width() * TAP_REGION_SIZE / extra).roundToInt().coerceAtLeast(1)
        val h = (active.height() * TAP_REGION_SIZE / extra).roundToInt().coerceAtLeast(1)
        val left = ((ax * active.width()).roundToInt() - w / 2).coerceIn(0, active.width() - w)
        val top = ((ay * active.height()).roundToInt() - h / 2).coerceIn(0, active.height() - h)
        return TapMetering(MeteringRectangle(left, top, w, h, MeteringRectangle.METERING_WEIGHT_MAX), focus)
    }

    /** AF (AUTO mode, no trigger: keeps a locked lens), AE and AWB regions where supported. */
    private fun applyTapMetering(builder: CaptureRequest.Builder, chars: CameraCharacteristics, tap: TapMetering) {
        val regions = arrayOf(tap.region)
        if (tap.focus) {
            builder[CaptureRequest.CONTROL_AF_MODE] = CaptureRequest.CONTROL_AF_MODE_AUTO
            builder[CaptureRequest.CONTROL_AF_REGIONS] = regions
        }
        if ((chars[CameraCharacteristics.CONTROL_MAX_REGIONS_AE] ?: 0) > 0) {
            builder[CaptureRequest.CONTROL_AE_REGIONS] = regions
        }
        if ((chars[CameraCharacteristics.CONTROL_MAX_REGIONS_AWB] ?: 0) > 0) {
            builder[CaptureRequest.CONTROL_AWB_REGIONS] = regions
        }
    }

    /**
     * Lens position (diopters) to shoot with under the viewfinder's long-press lock; null
     * without a lock, or where the lens can't be set (the tapped spot is then focused as usual).
     */
    private fun lockedFocus(chars: CameraCharacteristics): Float? {
        val distance = lockedFocusDistance ?: return null
        val nearest = chars[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f
        val settable = nearest > 0f && chars[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]
            ?.contains(CameraMetadata.CONTROL_AF_MODE_OFF) == true
        return if (settable) distance.coerceIn(0f, nearest) else null
    }

    private fun applyLockedFocus(builder: CaptureRequest.Builder, distance: Float) {
        builder[CaptureRequest.CONTROL_AF_MODE] = CaptureRequest.CONTROL_AF_MODE_OFF
        builder[CaptureRequest.LENS_FOCUS_DISTANCE] = distance
    }

    /** Small offscreen target used to let AE/AF/AWB converge before a burst. */
    private fun createWarmupSurface(chars: CameraCharacteristics): Pair<SurfaceTexture, Surface> {
        val sizes = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
            ?.getOutputSizes(SurfaceTexture::class.java)
        val size = sizes?.filter { it.width <= 1280 }?.maxByOrNull { it.width * it.height } ?: Size(640, 480)
        val texture = SurfaceTexture(false).apply { setDefaultBufferSize(size.width, size.height) }
        return texture to Surface(texture)
    }

    /** Clockwise rotation that makes the sensor output upright for the current device rotation. */
    private fun outputRotation(chars: CameraCharacteristics): Int {
        val sensor = chars[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90
        val device = when (targetRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val front = chars[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_FRONT
        return if (front) (sensor + device) % 360 else (sensor - device + 360) % 360
    }

    private fun applyCommon(builder: CaptureRequest.Builder) {
        // Past the camera's maximum the rest is a crop of the result (extraCrop, finishBitmap).
        builder[CaptureRequest.CONTROL_ZOOM_RATIO] = ExtendedZoom.hardwareRatio(currentZoomRatio, maxHardwareZoom())
        // Honor the user's brightness slider (metering during warm-up includes it).
        builder[CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION] = exposureIndex
    }

    /**
     * Runs a repeating auto request on [warmup] until AE (and AF if active) settle
     * or [timeoutMs] passes, then reports the converged exposure parameters.
     * [longExposureMetering] lets AE use the slowest frame rate the camera offers, so in the
     * dark it meters with a long exposure instead of maxing out gain at 1/30 s.
     * After a tap ([focusPoint]) AE/AWB meter the tapped spot and AF runs one AUTO scan there
     * (trigger), waiting for the lens to lock; the burst then keeps that focus. Under a
     * long-press lock ([lockedFocus]) the lens is set to the locked position instead and
     * nothing is scanned.
     */
    private fun warmUp(
        camera: CameraDevice,
        session: CameraCaptureSession,
        warmup: Surface,
        timeoutMs: Long = 1500,
        longExposureMetering: Boolean = false,
        stopWhenPinned: Boolean = false,
        onReady: (Meter) -> Unit,
    ) {
        val start = System.currentTimeMillis()
        val fired = AtomicBoolean(false)
        val chars = characteristics(camera)
        val lockedFocus = lockedFocus(chars)
        val tap = tapMetering(chars)
        val tapFocus = tap?.focus == true
        // An AF scan takes longer than continuous AF settling, especially at low frame rates.
        val timeout = if (tapFocus) timeoutMs + TAP_FOCUS_EXTRA_MS else timeoutMs
        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(warmup)
            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            if (longExposureMetering) {
                chars[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]
                    ?.minWithOrNull(compareBy<Range<Int>> { it.lower }.thenBy { it.upper })
                    ?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            }
            applyCommon(this)
            tap?.let { applyTapMetering(this, chars, it) }
            lockedFocus?.let { applyLockedFocus(this, it) }
        }
        var frames = 0
        // Frames in a row with the same exposure, ISO and boost (stopWhenPinned).
        var unchanged = 0
        var lastExposure: Long? = null
        var lastIso: Int? = null
        var lastBoost: Int? = null
        var failedFrames = 0
        var lastResult: CaptureResult? = null
        // Reports once: when AE/AF settle, or when the time is up however results arrive. Some
        // drivers (Qualcomm CamX, e.g. Redmi Note 13 Pro 5G on LineageOS) fail the result
        // metadata of these frames, so onCaptureCompleted may never come; the timer below still
        // ends the warm-up. All callbacks run on the background handler thread.
        fun fire(result: CaptureResult?, why: String) {
            if (!fired.compareAndSet(false, true)) return
            try {
                session.stopRepeating()
            } catch (_: Exception) {
            }
            Log.i(TAG, "Warm-up done ($why): $frames frames, $failedFrames failed, ${System.currentTimeMillis() - start} ms")
            onReady(
                Meter(
                    result?.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                    result?.get(CaptureResult.SENSOR_SENSITIVITY),
                    result?.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST),
                    result?.get(CaptureResult.LENS_FOCUS_DISTANCE),
                )
            )
        }
        backgroundHandler?.postDelayed({ fire(lastResult, "timer") }, timeout + WARMUP_GRACE_MS)
        session.setRepeatingRequest(builder.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                failedFrames++
                if (System.currentTimeMillis() - start > timeout) fire(lastResult, "timeout, failed results")
            }

            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                frames++
                lastResult = result
                val ae = result[CaptureResult.CONTROL_AE_STATE]
                val af = result[CaptureResult.CONTROL_AF_STATE]
                val exposureNow = result[CaptureResult.SENSOR_EXPOSURE_TIME]
                val isoNow = result[CaptureResult.SENSOR_SENSITIVITY]
                val boostNow = result[CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST]
                unchanged = if (exposureNow == lastExposure && isoNow == lastIso && boostNow == lastBoost) unchanged + 1 else 0
                lastExposure = exposureNow
                lastIso = isoNow
                lastBoost = boostNow
                // In the dark AE never reports converged: it sits at its longest exposure and
                // highest gain until the timeout. Values that have stopped moving are its answer.
                val pinned = stopWhenPinned && unchanged >= AE_PINNED_FRAMES
                val aeDone = pinned || ae == null || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                    ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED
                val locked = af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                // With the lens set by hand (long-press lock) AF reports INACTIVE: nothing to wait for.
                val afDone = af == null || lockedFocus != null || locked || (!tapFocus && (
                    af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
                        af == CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED))
                val timedOut = System.currentTimeMillis() - start > timeout
                if ((frames >= 5 && aeDone && afDone) || timedOut) {
                    fire(result, if (timedOut) "timeout" else "converged")
                }
            }
        }, backgroundHandler)
        if (tapFocus) {
            // One AF scan on the tapped region; the repeating request (AUTO, no trigger) then
            // holds the lens where it locked.
            try {
                builder[CaptureRequest.CONTROL_AF_TRIGGER] = CaptureRequest.CONTROL_AF_TRIGGER_START
                session.capture(builder.build(), null, backgroundHandler)
            } catch (e: Exception) {
                Log.w(TAG, "AF trigger failed", e)
            }
        }
    }

    // ---------------------------------------------------------------------
    // Night mode
    // ---------------------------------------------------------------------

    /**
     * Multi-frame stacks. Night: long hand-holdable frames, merged and brightened in linear
     * light with a highlight roll-off. Long exposure: back-to-back frames at base ISO, averaged
     * in linear light for motion blur, with light-trail recovery.
     */
    private enum class StackKind(val label: String, val prefix: String, val fallbackFrames: Int) {
        NIGHT("Night", "NIGHT", NightExposure.FRAMES_MIN),
        LONG_EXPOSURE("Long exposure", "LONG", LONG_EXPOSURE_FRAMES_MIN),
    }

    /**
     * Manual exposure for every frame of a stack. [frameDurationNs] >= [exposureNs]; equal
     * means no gap between frames. [boost] is null when the camera has no post-RAW boost
     * control; [digitalGain] is the brightness the sensor settings could not reach, applied (in
     * linear light) when the stack is merged.
     */
    private data class StackPlan(
        val exposureNs: Long,
        val frameDurationNs: Long,
        val iso: Int,
        val boost: Int?,
        val digitalGain: Float,
        val frames: Int,
        /** Night: the most the merge may brighten (NightExposure.MAX_SENSITIVITY). */
        val maxMergeGain: Float = Float.MAX_VALUE,
    ) {
        /** What the sensor and ISP deliver (ns x ISO, boost included), without the merge gain. */
        val sensorAmount: Double get() = exposureNs.toDouble() * iso * (boost ?: 100) / 100.0
    }

    /** Splits an ISO-equivalent [sensitivity] into sensor ISO, post-RAW boost and merge gain. */
    private data class SensorGain(val iso: Int, val boost: Int?, val digitalGain: Float)

    private fun splitSensitivity(chars: CameraCharacteristics, sensitivity: Double): SensorGain {
        val isoRange = chars[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE] ?: Range(100, 3200)
        val boostRange = chars[CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE]
        val iso = sensitivity.toInt().coerceIn(isoRange.lower, isoRange.upper)
        var remaining = sensitivity / iso
        val boost = boostRange?.let { r -> (remaining * 100).roundToInt().coerceIn(r.lower, r.upper) }
        if (boost != null) remaining /= boost / 100.0
        return SensorGain(iso, boost, remaining.coerceIn(1.0, MAX_PLAN_GAIN).toFloat())
    }

    /** Metered exposure "amount" in ns x ISO, with the ISP's post-RAW gain folded in. */
    private fun meteredAmount(meter: Meter): Double =
        meter.exposureNs!!.toDouble() * meter.iso!! * (meter.boost ?: 100).coerceAtLeast(100) / 100.0

    /**
     * Longest hand-holdable time per frame. Without OIS every frame is smeared by hand shake,
     * and alignment can't undo blur within a frame. Shorter when zoomed in.
     */
    private fun handheldMaxExposureNs(chars: CameraCharacteristics): Long {
        val base = if (hasOis(chars)) HANDHELD_MAX_EXPOSURE_NS else HANDHELD_MAX_EXPOSURE_NO_OIS_NS
        return (base / currentZoomRatio.coerceAtLeast(1f)).toLong().coerceAtLeast(HANDHELD_MIN_EXPOSURE_NS)
    }

    /**
     * Night frames: the metered brightness (including AE's post-RAW boost) times [brighten],
     * with as much of it as possible in exposure time. The rules are [NightExposure.plan]; this
     * only reads the camera's limits. [brighten] comes from a test frame (see captureStack):
     * in a dark room AE is pinned at its limit and what it metered is still a black frame.
     */
    private fun planNight(chars: CameraCharacteristics, meter: Meter, size: Size, brighten: Double = 1.0): StackPlan {
        val expRange = chars[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE] ?: Range(100_000L, 250_000_000L)
        val isoRange = chars[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE] ?: Range(100, 3200)
        val boostRange = chars[CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE]
        val limits = NightExposure.Limits(
            exposureRangeNs = expRange.lower..expRange.upper,
            isoRange = isoRange.lower..isoRange.upper,
            boostRange = boostRange?.let { it.lower..it.upper },
            handheldMaxNs = handheldMaxExposureNs(chars),
            hasOis = hasOis(chars),
            minFrameNs = minFrameDurationNs(chars, size),
        )
        val plan = NightExposure.plan(NightExposure.Metered(meter.exposureNs!!, meter.iso!!, meter.boost), limits, brighten)
        return StackPlan(plan.exposureNs, plan.exposureNs, plan.iso, plan.boost, plan.digitalGain, plan.frames, plan.maxMergeGain)
    }

    /** Shortest frame duration of the YUV stream at [size] (the stack's capture stream). */
    private fun minFrameDurationNs(chars: CameraCharacteristics, size: Size): Long =
        chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
            ?.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size)
            ?.takeIf { it > 0 } ?: DEFAULT_FRAME_DURATION_NS

    /**
     * 8-bit luma histogram of a YUV frame, from every [PROBE_SAMPLE_STEP]th pixel each way
     * (~200k samples of a 12 MP frame). Does not close [image].
     */
    private fun lumaHistogram(image: Image): IntArray {
        val histogram = IntArray(256)
        val plane = image.planes[0]
        val buffer = plane.buffer
        val stride = plane.rowStride
        var row = PROBE_SAMPLE_STEP / 2
        while (row < image.height) {
            var i = row * stride + PROBE_SAMPLE_STEP / 2
            val end = minOf(row * stride + image.width, buffer.limit())
            while (i < end) {
                histogram[buffer.get(i).toInt() and 0xFF]++
                i += PROBE_SAMPLE_STEP
            }
            row += PROBE_SAMPLE_STEP
        }
        return histogram
    }

    /**
     * Long exposure: keeps the metered brightness (incl. post-RAW boost and the user's exposure
     * compensation) but puts as much of it as possible into time at the base ISO, so each frame
     * is as long as hand-holding allows (motion smears within a frame instead of leaving
     * stepped copies between frames, and noise is lowest). Frames run back to back (frame
     * duration = exposure, or the stream's minimum when the exposure is shorter) and cover
     * about [LONG_EXPOSURE_TARGET_NS]; more frames also average out the residual noise.
     */
    private fun planLongExposure(chars: CameraCharacteristics, meter: Meter, size: Size): StackPlan {
        val expRange = chars[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE] ?: Range(100_000L, 250_000_000L)
        val isoRange = chars[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE] ?: Range(100, 3200)
        val target = meteredAmount(meter)
        val exposure = (target / isoRange.lower).toLong()
            .coerceAtMost(handheldMaxExposureNs(chars))
            .coerceIn(expRange.lower, expRange.upper)
        val gain = splitSensitivity(chars, target / exposure)

        val minFrameNs = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
            ?.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size)
            ?.takeIf { it > 0 } ?: DEFAULT_FRAME_DURATION_NS
        val frameNs = maxOf(exposure, minFrameNs)
        val frames = ((LONG_EXPOSURE_TARGET_NS + frameNs - 1) / frameNs).toInt()
            .coerceIn(LONG_EXPOSURE_FRAMES_MIN, LONG_EXPOSURE_FRAMES_MAX)
        return StackPlan(exposure, frameNs, gain.iso, gain.boost, gain.digitalGain, frames)
    }

    private fun hasOis(chars: CameraCharacteristics): Boolean =
        chars[CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION]
            ?.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) == true

    /**
     * Noise reduction for stacked frames: the lightest mode available. Averaging already
     * removes most noise, and HIGH_QUALITY smooths each frame into identical flat 8-bit steps,
     * leaving nothing for the average to dither (the merge shows them as contour bands),
     * smears fine texture, and may lower the frame rate (gaps in a long exposure).
     */
    private fun stackNoiseReduction(chars: CameraCharacteristics): Int {
        val modes = chars[CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES]
            ?: return CaptureRequest.NOISE_REDUCTION_MODE_FAST
        return listOf(
            CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL,
            CaptureRequest.NOISE_REDUCTION_MODE_FAST,
        ).firstOrNull { it in modes } ?: CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
    }

    private fun captureStack(camera: CameraDevice, kind: StackKind, onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        val chars = characteristics(camera)
        val size = pickSize(chars, ImageFormat.YUV_420_888, MAX_NIGHT_PIXELS)
        val rotation = outputRotation(chars)
        val location = locationProvider()
        val stacker = processor.createNightStacker(size.width, size.height, longExposure = kind == StackKind.LONG_EXPOSURE)
        // All of this state is touched only on the background handler thread (warm-up, burst
        // and reader callbacks share it). [expected] is set when the burst is planned; frames
        // only arrive afterwards.
        var received = 0
        var dropped = 0
        var expected = kind.fallbackFrames
        var digitalGain = 1f
        var maxMergeGain = Float.MAX_VALUE
        var firstTimestamp = 0L
        var lastTimestamp = 0L
        var done = false
        // Early finish (finishCaptureEarly) and the countdown estimate.
        var stopped = false
        var burstSession: CameraCaptureSession? = null
        var plannedFrameMs = 0L
        var firstFrameAtMs = 0L
        val reportStage = { stage: CaptureStage -> stageListener?.invoke(stage) }
        // Night: the countdown appears at the shutter press with the planned burst time and holds
        // while the camera meters (the plan's own estimate follows once the burst starts).
        reportStage(
            CaptureStage(
                CapturePhase.METERING,
                if (kind == StackKind.NIGHT) NightExposure.BURST_BUDGET_NS / 1_000_000 else 0L,
            )
        )

        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
        val (texture, warmup) = createWarmupSurface(chars)
        // Live view: when the UI offers a preview target (Night), metering and every burst frame
        // also go to it, so the viewfinder keeps moving while CameraX is away.
        val live = attachRecordingPreview(liveViewSize(chars, size), chars)
        val cleanup = {
            stackStopper = null
            reader.close()
            warmup.release()
            texture.release()
            releaseRecordingPreviewSurface()
            stacker.release()
        }
        val fail = { e: Exception ->
            if (!done) {
                done = true
                onError(e)
                cleanup()
            }
        }

        // Merges once every planned frame has arrived or been lost. A lost frame (buffer error,
        // failed request) costs a little noise/smoothness instead of the whole shot.
        val maybeFinish = finish@{
            if (done || received + dropped < expected) return@finish
            done = true
            // Finished early: the rest of the burst is not needed (its frames are closed unread).
            if (stopped) runCatching { burstSession?.abortCaptures() }
            reportStage(CaptureStage(CapturePhase.PROCESSING))
            try {
                Log.i(
                    TAG, "${kind.label}: ${stacker.frameCount} merged, $dropped lost, " +
                        "burst span ${(lastTimestamp - firstTimestamp) / 1_000_000} ms"
                )
                val result = stacker.finish(rotation, digitalGain, maxMergeGain)
                    ?.let { finishBitmap(it, chars) }
                    ?: throw Exception("Merge produced no frames")
                reportProgress(PROGRESS_MERGED)
                val uri = mediaSaver.saveJpeg(result, kind.prefix, location)
                result.recycle()
                if (uri != null) {
                    reportProgress(1f)
                    onSuccess(uri.toString())
                } else {
                    onError(Exception("Failed to save ${kind.label.lowercase()} photo"))
                }
            } catch (e: Exception) {
                onError(e)
            } finally {
                cleanup()
            }
        }

        // Night's test frame: while set, the next image is measured here instead of being stacked.
        var onProbeFrame: ((Image) -> Unit)? = null

        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireNextImage() ?: return@setOnImageAvailableListener
            if (done) {
                image.close()
                return@setOnImageAvailableListener
            }
            val probe = onProbeFrame
            if (probe != null) {
                onProbeFrame = null
                probe(image) // closes the image
                return@setOnImageAvailableListener
            }
            stacker.addFrame(image) // closes the image
            received++
            reportProgress(PROGRESS_METERED + (STACK_PROGRESS_FRAMES_END - PROGRESS_METERED) * received / expected)
            // Countdown: the measured pace (sensor + alignment) once two frames are in.
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (firstFrameAtMs == 0L) firstFrameAtMs = nowMs
            val left = expected - received - dropped
            if (left > 0) {
                val frameMs = if (received >= 2) (nowMs - firstFrameAtMs) / (received - 1) else plannedFrameMs
                reportStage(CaptureStage(CapturePhase.EXPOSING, left * frameMs.coerceAtLeast(1L)))
            }
            maybeFinish()
        }, backgroundHandler)

        // Stop button: merge what has arrived, or the first few frames if it is pressed right
        // away (a merge of one or two frames would only be noise). Runs on the background thread.
        stackStopper = stop@{
            if (done || stopped) return@stop
            stopped = true
            expected = (received + dropped).coerceAtLeast(STACK_EARLY_STOP_MIN_FRAMES).coerceAtMost(expected)
            Log.i(TAG, "${kind.label}: finishing early with $expected frames ($received received)")
            maybeFinish()
        }

        // runCapture's timeout closes the camera, after which no more frames arrive: free the
        // native accumulator (hundreds of MB at 12 MP) instead of leaking it. Posted after
        // runCapture's own timeout, so it runs second; a merge in progress blocks this thread.
        backgroundHandler?.postDelayed({ fail(java.util.concurrent.TimeoutException("Capture timed out")) }, CAPTURE_TIMEOUT_MS)

        // Meters on [preview] (the live view, or the offscreen surface), then runs the burst.
        fun meterAndCapture(session: CameraCaptureSession, preview: Surface) {
            val isLive = preview === live
            val night = kind == StackKind.NIGHT
            // Night doesn't wait out a pinned AE: its test frame measures what AE left open.
            warmUp(camera, session, preview, longExposureMetering = true, stopWhenPinned = night) { meter ->
                reportProgress(PROGRESS_METERED)
                val manual = supportsManualSensor(chars) && meter.exposureNs != null && meter.iso != null

                fun request(plan: StackPlan?): CaptureRequest =
                    camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(reader.surface)
                        if (isLive) addTarget(preview)
                        applyCommon(this)
                        set(CaptureRequest.NOISE_REDUCTION_MODE, stackNoiseReduction(chars))
                        // Sharpening is done once, after the merge.
                        set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                        if (hasOis(chars)) {
                            set(
                                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                            )
                        }
                        // Same white balance for every frame of the stack.
                        set(CaptureRequest.CONTROL_AWB_LOCK, true)
                        if (plan != null) {
                            applyStackExposure(this, plan, meter)
                        } else {
                            set(CaptureRequest.CONTROL_AE_LOCK, true)
                        }
                    }.build()

                // Submits the frames of [plan] (null: no manual sensor). A test frame that was
                // kept is already in the stack and counts as the first one.
                fun burst(plan: StackPlan?) {
                    try {
                        if (plan != null) {
                            // Stopped while still metering: only the minimum number of frames.
                            expected = if (stopped) minOf(plan.frames, STACK_EARLY_STOP_MIN_FRAMES) else plan.frames
                            digitalGain = plan.digitalGain
                            maxMergeGain = plan.maxMergeGain
                            Log.i(
                                TAG, "${kind.label}: metered ${meter.exposureNs}ns ISO ${meter.iso} boost ${meter.boost} -> " +
                                    "${plan.frames} x ${plan.exposureNs}ns (frame ${plan.frameDurationNs}ns) ISO ${plan.iso} " +
                                    "boost ${plan.boost} gain ${plan.digitalGain}..${plan.maxMergeGain}"
                            )
                        }
                        // The stream can be slower than the exposure at this size, and each frame is
                        // aligned as it arrives (NightExposure.FRAME_PACE_NS): the countdown's first
                        // estimate uses the slowest, so the measured pace rarely makes it longer.
                        plannedFrameMs = maxOf(
                            plan?.frameDurationNs ?: meter.exposureNs ?: 0L, minFrameDurationNs(chars, size),
                            NightExposure.FRAME_PACE_NS,
                        ) / 1_000_000
                        burstSession = session
                        val remaining = expected - received - dropped
                        if (remaining <= 0) {
                            maybeFinish()
                            return
                        }
                        reportStage(CaptureStage(CapturePhase.EXPOSING, remaining * plannedFrameMs))
                        session.captureBurst(List(remaining) { request(plan) }, object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                                val ts = result[CaptureResult.SENSOR_TIMESTAMP] ?: return
                                if (firstTimestamp == 0L) firstTimestamp = ts
                                lastTimestamp = ts
                            }

                            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                                Log.w(TAG, "${kind.label} frame failed: ${f.reason} (image captured: ${f.wasImageCaptured()})")
                                // A captured image still arrives at the reader; otherwise count it lost.
                                if (!f.wasImageCaptured()) {
                                    dropped++
                                    maybeFinish()
                                }
                            }

                            override fun onCaptureBufferLost(s: CameraCaptureSession, r: CaptureRequest, target: Surface, frameNumber: Long) {
                                // A lost live-view buffer costs nothing; only the stack's frames count.
                                if (target != reader.surface) return
                                Log.w(TAG, "${kind.label} frame $frameNumber: buffer lost")
                                dropped++
                                maybeFinish()
                            }
                        }, backgroundHandler)
                    } catch (e: Exception) {
                        fail(e)
                    }
                }

                // Night: one frame with the planned exposure is measured before the burst. AE's
                // answer is the viewfinder's brightness, and in a dark room that is a frame of
                // 0-2 code values, which no merge can brighten. A frame that is too dark raises
                // the plan ([brighten]) and is shot again, [NIGHT_PROBE_ROUNDS] times at most
                // (the first one may be so black that it only says "much more"); a frame that
                // is fine, or that the camera can't make brighter, becomes the stack's first.
                fun probe(plan: StackPlan, brighten: Double, round: Int) {
                    val evBias = exposureIndex * (chars[CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP]?.toDouble() ?: 0.0)
                    onProbeFrame = { image ->
                        var wanted = 1.0
                        var next = plan
                        try {
                            if (!stopped) wanted = NightExposure.brightenFor(lumaHistogram(image), evBias)
                            if (wanted >= NightExposure.PROBE_TOLERANCE) next = planNight(chars, meter, size, brighten * wanted)
                        } catch (e: Exception) {
                            Log.w(TAG, "Night: test frame not measured", e)
                        }
                        val reshoot = next.sensorAmount >= plan.sensorAmount * NightExposure.PROBE_TOLERANCE
                        Log.i(
                            TAG, "Night: test frame $round (${plan.exposureNs}ns ISO ${plan.iso} boost ${plan.boost}) " +
                                "wants x${"%.2f".format(wanted)} -> ${if (reshoot) "brighter" else "kept"}"
                        )
                        if (reshoot) {
                            image.close()
                            if (round < NIGHT_PROBE_ROUNDS) probe(next, brighten * wanted, round + 1) else burst(next)
                        } else {
                            stacker.addFrame(image) // closes the image
                            received++
                            // Same sensor settings as the kept frame; what is still missing goes to the merge.
                            burst(plan.copy(digitalGain = next.digitalGain, frames = next.frames, maxMergeGain = next.maxMergeGain))
                        }
                    }
                    val lost = {
                        if (onProbeFrame != null) {
                            onProbeFrame = null
                            burst(plan)
                        }
                    }
                    try {
                        session.capture(request(plan), object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                                if (!f.wasImageCaptured()) lost()
                            }

                            override fun onCaptureBufferLost(s: CameraCaptureSession, r: CaptureRequest, target: Surface, frameNumber: Long) {
                                if (target == reader.surface) lost()
                            }
                        }, backgroundHandler)
                    } catch (e: Exception) {
                        fail(e)
                    }
                }

                try {
                    val plan = when {
                        !manual -> null
                        kind == StackKind.LONG_EXPOSURE -> planLongExposure(chars, meter, size)
                        else -> planNight(chars, meter, size)
                    }
                    if (night && plan != null && !stopped) probe(plan, 1.0, 1) else burst(plan)
                } catch (e: Exception) {
                    fail(e)
                }
            }
        }

        // With the live view when the UI offers one; if the camera rejects that session, again
        // with the offscreen surface.
        fun start(preview: Surface) {
            val sessionFailed = { cause: Exception? ->
                if (preview === live) {
                    Log.w(TAG, "${kind.label} session with live view failed; capturing without it", cause)
                    start(warmup)
                } else {
                    fail(cause ?: Exception("${kind.label} session configuration failed"))
                }
            }
            try {
                createSession(
                    camera, listOf(preview, reader.surface),
                    onConfigured = { session -> meterAndCapture(session, preview) },
                    onFailed = { sessionFailed(null) },
                )
            } catch (e: Exception) {
                sessionFailed(e)
            }
        }
        start(live ?: warmup)
    }

    /**
     * Stream size for a stack's live view: the shape of the [capture] size (the view center-crops
     * like the photo is cropped), no larger than a guaranteed preview stream.
     */
    private fun liveViewSize(chars: CameraCharacteristics, capture: Size): Size {
        val sizes = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
            ?.getOutputSizes(SurfaceTexture::class.java).orEmpty()
            .filter { it.width <= 1440 && it.height <= 1080 }
        val aspect = capture.width.toFloat() / capture.height
        return sizes.filter { kotlin.math.abs(it.width.toFloat() / it.height - aspect) < 0.02f }
            .maxByOrNull { it.width * it.height }
            ?: sizes.maxByOrNull { it.width * it.height }
            ?: Size(640, 480)
    }

    /** Applies [plan] (AE off). The post-RAW boost is always set explicitly when supported. */
    private fun applyStackExposure(builder: CaptureRequest.Builder, plan: StackPlan, meter: Meter) {
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, plan.exposureNs)
        builder.set(CaptureRequest.SENSOR_SENSITIVITY, plan.iso)
        builder.set(CaptureRequest.SENSOR_FRAME_DURATION, plan.frameDurationNs)
        plan.boost?.let { builder.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, it) }
        meter.focusDistance?.let {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, it)
        }
    }

    // ---------------------------------------------------------------------
    // Zoom Enhance burst
    // ---------------------------------------------------------------------

    /**
     * Zoom Enhance's burst (multi-frame super-resolution, see [ZoomBurst]): meters on an
     * offscreen surface like the stacks, then shoots [ZoomBurst.FRAMES] short YUV frames of the
     * zoomed crop (stream about the merge grid, [ZoomBurst.plan]) with AE, AF and AWB locked,
     * ISP noise reduction minimal and sharpening off (the merge sharpens once), and streams them
     * into a [ZoomBurstMerger] on the camera thread. [onCaptured] gets the merger once every
     * frame has arrived or been lost, after the camera is closed; the caller finishes the merge
     * and saves (it owns the merger then). [digitalZoom] is the zoom past the lens stop.
     */
    fun captureZoomBurst(digitalZoom: Float, onCaptured: (ZoomBurstMerger) -> Unit, onError: (Exception) -> Unit) {
        // Set on the camera thread before the first frame; handed over only on success.
        var merger: ZoomBurstMerger? = null
        runCapture(
            onSuccess = {
                val m = merger
                if (m != null) onCaptured(m) else onError(Exception("Zoom burst produced no merge"))
            },
            onError = { e ->
                merger?.release()
                onError(e)
            },
        ) { camera, ok, err -> zoomBurst(camera, digitalZoom, { merger = it }, ok, err) }
    }

    private fun zoomBurst(
        camera: CameraDevice,
        digitalZoom: Float,
        onMerger: (ZoomBurstMerger) -> Unit,
        onSuccess: (String) -> Unit,
        onError: (Exception) -> Unit,
    ) {
        val chars = characteristics(camera)
        // The photo is what a 12 MP Camera2 still would be; the stream only needs the crop's detail.
        val photo = pickSize(chars, ImageFormat.YUV_420_888, MAX_NIGHT_PIXELS)
        val cameraMaxZoom = chars[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE]?.upper ?: currentZoomRatio
        val plan = ZoomBurst.plan(photo.width, photo.height, digitalZoom, currentZoomRatio, cameraMaxZoom)
        val size = pickSize(chars, ImageFormat.YUV_420_888, plan.streamMaxPixels)
        val merger = ZoomBurstMerger(plan, photo.width, photo.height, outputRotation(chars), photoAspect())
        if (!merger.isValid) {
            onError(Exception("Zoom burst: merge not available"))
            return
        }
        onMerger(merger)
        // Touched only on the background handler thread (session, reader and timer callbacks).
        var received = 0
        var dropped = 0
        var done = false
        val expected = plan.frames
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 4)
        val (texture, warmup) = createWarmupSurface(chars)
        val cleanup = {
            reader.close()
            warmup.release()
            texture.release()
        }
        val fail = { e: Exception ->
            if (!done) {
                done = true
                cleanup()
                onError(e)
            }
        }
        val maybeFinish = finish@{
            if (done || received + dropped < expected) return@finish
            done = true
            cleanup()
            Log.i(TAG, "Zoom burst: $received frames ($dropped lost) at ${size.width}x${size.height} -> grid ${plan.gridWidth}x${plan.gridHeight}")
            if (received == 0) onError(Exception("Zoom burst: every frame was lost")) else onSuccess("")
        }
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireNextImage() ?: return@setOnImageAvailableListener
            if (done) {
                image.close()
                return@setOnImageAvailableListener
            }
            if (!merger.addFrame(image)) dropped++ else received++ // closes the image
            reportProgress(PROGRESS_METERED + (STACK_PROGRESS_FRAMES_END - PROGRESS_METERED) * (received + dropped) / expected)
            maybeFinish()
        }, backgroundHandler)
        // runCapture's own timeout closes the camera; this frees the reader too (posted later, runs second).
        backgroundHandler?.postDelayed({ fail(java.util.concurrent.TimeoutException("Zoom burst timed out")) }, CAPTURE_TIMEOUT_MS)

        try {
            createSession(
                camera, listOf(warmup, reader.surface),
                onConfigured = { session ->
                    warmUp(camera, session, warmup) { meter ->
                        reportProgress(PROGRESS_METERED)
                        try {
                            val manual = supportsManualSensor(chars) && meter.exposureNs != null && meter.iso != null
                            val stackPlan = if (manual) {
                                val expRange = chars[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE] ?: Range(100_000L, 250_000_000L)
                                val isoRange = chars[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE] ?: Range(100, 3200)
                                val e = ZoomBurst.exposure(
                                    meter.exposureNs!!, meter.iso!!, ZoomBurst.maxExposureNs(currentZoomRatio, hasOis(chars)),
                                    isoRange.lower..isoRange.upper, expRange.lower..expRange.upper,
                                )
                                StackPlan(e.exposureNs, maxOf(e.exposureNs, minFrameDurationNs(chars, size)), e.iso, meter.boost, 1f, expected)
                            } else {
                                null
                            }
                            Log.i(
                                TAG, "Zoom burst: ${currentZoomRatio}x (${digitalZoom}x digital), metered ${meter.exposureNs}ns " +
                                    "ISO ${meter.iso} -> ${stackPlan?.let { "${it.exposureNs}ns ISO ${it.iso}" } ?: "AE lock"}"
                            )
                            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                addTarget(reader.surface)
                                applyCommon(this)
                                set(CaptureRequest.NOISE_REDUCTION_MODE, stackNoiseReduction(chars))
                                set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                                if (hasOis(chars)) {
                                    set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                                }
                                set(CaptureRequest.CONTROL_AWB_LOCK, true)
                                if (stackPlan != null) applyStackExposure(this, stackPlan, meter) else set(CaptureRequest.CONTROL_AE_LOCK, true)
                            }.build()
                            session.captureBurst(List(expected) { request }, object : CameraCaptureSession.CaptureCallback() {
                                override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                                    // A captured image still arrives at the reader; otherwise count it lost.
                                    if (!f.wasImageCaptured()) {
                                        dropped++
                                        maybeFinish()
                                    }
                                }

                                override fun onCaptureBufferLost(s: CameraCaptureSession, r: CaptureRequest, target: Surface, frameNumber: Long) {
                                    if (target != reader.surface) return
                                    dropped++
                                    maybeFinish()
                                }
                            }, backgroundHandler)
                        } catch (e: Exception) {
                            fail(e)
                        }
                    }
                },
                onFailed = { fail(Exception("Zoom burst session configuration failed")) },
            )
        } catch (e: Exception) {
            fail(e)
        }
    }

    // ---------------------------------------------------------------------
    // HDR
    // ---------------------------------------------------------------------

    private fun captureHdr(camera: CameraDevice, onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        val chars = characteristics(camera)
        val size = pickSize(chars, ImageFormat.JPEG, MAX_HDR_PIXELS)
        val rotation = outputRotation(chars)
        val location = locationProvider()
        // Frames by bracket index, so a missing one can't shift the order fusion expects.
        val frames = arrayOfNulls<Bitmap>(HDR_EV_STOPS.size)
        // Brackets accounted for: images that arrived plus frames reported lost.
        var received = 0
        // Merging runs once: when every bracket is accounted for, or from the watchdog with
        // what arrived. All of this runs on the background handler thread.
        val finished = AtomicBoolean(false)

        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, HDR_EV_STOPS.size)
        val (texture, warmup) = createWarmupSurface(chars)
        val cleanup = {
            reader.close()
            warmup.release()
            texture.release()
            frames.forEach { it?.recycle() }
            frames.fill(null)
        }

        fun mergeAndSave(why: String) {
            if (!finished.compareAndSet(false, true)) return
            val got = frames.filterNotNull()
            Log.i(TAG, "HDR: merging ${got.size}/${HDR_EV_STOPS.size} frames ($why)")
            try {
                val fused = when (HdrBracket.mergeFor(got.size)) {
                    HdrBracket.Merge.FUSE -> fuseWithFallback(got)
                    HdrBracket.Merge.SINGLE -> got[0].copy(Bitmap.Config.ARGB_8888, true)
                    HdrBracket.Merge.NONE -> throw Exception("HDR: the camera returned no frames")
                }
                reportProgress(PROGRESS_MERGED)
                val upright = finishBitmap(rotate(fused, rotation), chars)
                val uri = mediaSaver.saveJpeg(upright, "HDR", location)
                upright.recycle()
                if (uri != null) {
                    reportProgress(1f)
                    onSuccess(uri.toString())
                } else {
                    onError(Exception("Failed to save HDR photo"))
                }
            } catch (e: Exception) {
                Log.e(TAG, "HDR failed", e)
                onError(e)
            } finally {
                cleanup()
            }
        }

        fun frameLost(why: String) {
            received++
            if (HdrBracket.allAccountedFor(received, HDR_EV_STOPS.size)) mergeAndSave(why)
        }

        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireNextImage() ?: return@setOnImageAvailableListener
            val bitmap = image.use { decodeJpeg(it) }
            if (finished.get()) {
                bitmap?.recycle()
                return@setOnImageAvailableListener
            }
            // JPEGs of a burst arrive in request order.
            if (bitmap != null && received < frames.size) frames[received] = bitmap else bitmap?.recycle()
            received++
            // Fusion is the slow part of HDR, so frames only fill part of the ring.
            val counted = received.coerceAtMost(HDR_EV_STOPS.size)
            reportProgress(PROGRESS_METERED + (HDR_PROGRESS_FRAMES_END - PROGRESS_METERED) * counted / HDR_EV_STOPS.size)
            if (HdrBracket.allAccountedFor(received, HDR_EV_STOPS.size)) mergeAndSave("all frames")
        }, backgroundHandler)

        createSession(camera, listOf(warmup, reader.surface), onConfigured = { session ->
            warmUp(camera, session, warmup) { meter ->
                reportProgress(PROGRESS_METERED)
                try {
                    val manual = supportsManualSensor(chars) && meter.exposureNs != null && meter.iso != null
                    Log.i(TAG, "HDR: bursting ${HDR_EV_STOPS.size} frames, ${if (manual) "manual" else "AE compensation"} brackets")
                    val requests = HDR_EV_STOPS.map { ev ->
                        camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                            addTarget(reader.surface)
                            applyCommon(this)
                            if (manual) {
                                applyBracketExposure(this, chars, meter, ev)
                            } else {
                                val step = chars[CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP]?.toFloat() ?: (1f / 3f)
                                val range = chars[CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE] ?: Range(-6, 6)
                                // Bracket around the user's brightness setting, not around 0.
                                set(
                                    CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                                    (exposureIndex + Math.round(ev / step)).coerceIn(range.lower, range.upper)
                                )
                            }
                        }.build()
                    }
                    session.captureBurst(requests, object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                            // Only a lost image matters: failed metadata with the image captured
                            // still delivers the JPEG (CamX drivers fail metadata routinely).
                            Log.w(TAG, "HDR frame failed: reason ${f.reason}, image captured ${f.wasImageCaptured()}")
                            if (!f.wasImageCaptured()) frameLost("frames lost")
                        }

                        override fun onCaptureBufferLost(s: CameraCaptureSession, r: CaptureRequest, target: Surface, frameNumber: Long) {
                            Log.w(TAG, "HDR frame buffer lost")
                            frameLost("buffer lost")
                        }
                    }, backgroundHandler)
                    // Never wait out the 30 s capture timeout: merge whatever arrived in time.
                    backgroundHandler?.postDelayed(
                        { mergeAndSave("watchdog") },
                        HdrBracket.watchdogMs(manual, HDR_MAX_EXPOSURE_NS, HDR_EV_STOPS.size),
                    )
                } catch (e: Exception) {
                    if (finished.compareAndSet(false, true)) {
                        onError(e)
                        cleanup()
                    }
                }
            }
        }, onFailed = {
            if (finished.compareAndSet(false, true)) {
                onError(Exception("HDR session configuration failed"))
                cleanup()
            }
        })
    }

    /**
     * Fuses HDR brackets without failing the shot: full size first; if that fails (Mertens needs
     * several hundred MB at 8 MP, so OpenCV can run out of memory) at about
     * [HdrBracket.FALLBACK_PIXELS]; as a last resort the normal (middle) exposure on its own.
     */
    private fun fuseWithFallback(frames: List<Bitmap>): Bitmap {
        val start = System.currentTimeMillis()
        processor.fuseHdrFrames(frames)?.let {
            Log.i(TAG, "HDR: fused at full size in ${System.currentTimeMillis() - start} ms")
            return it
        }
        HdrBracket.fallbackSize(frames[0].width, frames[0].height)?.let { (w, h) ->
            val small = frames.map { Bitmap.createScaledBitmap(it, w, h, true) }
            try {
                processor.fuseHdrFrames(small)?.let {
                    Log.w(TAG, "HDR: full-size fusion failed; fused at ${w}x$h in ${System.currentTimeMillis() - start} ms")
                    return it
                }
            } finally {
                small.forEach { it.recycle() }
            }
        }
        Log.w(TAG, "HDR: fusion failed; saving the normal exposure only")
        return frames[HdrBracket.fallbackFrameIndex(frames.size)].copy(Bitmap.Config.ARGB_8888, true)
    }

    /** Sets a manual exposure [ev] stops away from the metered exposure. */
    private fun applyBracketExposure(builder: CaptureRequest.Builder, chars: CameraCharacteristics, meter: Meter, ev: Float) {
        val expRange = chars[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE] ?: Range(100_000L, 250_000_000L)
        val isoRange = chars[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE] ?: Range(100, 3200)
        val target = meter.exposureNs!! * Math.pow(2.0, ev.toDouble())
        val exposure = target.toLong().coerceAtMost(HDR_MAX_EXPOSURE_NS).coerceIn(expRange.lower, expRange.upper)
        // Make up for clamped exposure time with gain.
        val iso = (meter.iso!! * (target / exposure)).toInt().coerceIn(isoRange.lower, isoRange.upper)
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
        builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        builder.set(CaptureRequest.SENSOR_FRAME_DURATION, exposure)
        // Keep AE's post-RAW boost, or the 0 EV frame comes out darker than the metered exposure.
        if (chars[CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE] != null) {
            meter.boost?.let { builder.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, it) }
        }
        meter.focusDistance?.let {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, it)
        }
    }

    // ---------------------------------------------------------------------
    // Still capture (RAW + JPEG / manual controls)
    // ---------------------------------------------------------------------

    private fun captureStill(camera: CameraDevice, onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        val chars = characteristics(camera)
        // The camera's own JPEG is saved as is when it already has the viewfinder's shape;
        // otherwise (e.g. the full-screen ratio) it is cropped in finishJpeg. The DNG keeps the
        // whole sensor: RAW editors crop.
        val jpegSize = pickSize(chars, ImageFormat.JPEG, Long.MAX_VALUE, preferExact = true)
        val wantRaw = currentPrefs.saveMode == ImageSaveMode.RAW_JPEG && supportsRaw(chars)
        val rawSize = if (wantRaw) pickSize(chars, ImageFormat.RAW_SENSOR, Long.MAX_VALUE, aspect = null) else null
        val location = locationProvider()
        val tap = tapMetering(chars)

        val jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 1)
        val rawReader = rawSize?.let { ImageReader.newInstance(it.width, it.height, ImageFormat.RAW_SENSOR, 1) }
        val (texture, warmup) = createWarmupSurface(chars)

        var jpegUri: String? = null
        var rawImage: Image? = null
        var rawResult: TotalCaptureResult? = null
        var rawDone = rawReader == null
        val cleanup = {
            jpegReader.close()
            rawReader?.close()
            warmup.release()
            texture.release()
        }
        // Runs on the background handler thread only.
        val maybeFinish = {
            val img = rawImage
            val res = rawResult
            if (!rawDone && img != null && res != null) {
                saveDng(chars, img, res, rotation = outputRotation(chars), location = location)
                rawDone = true
            }
            val uri = jpegUri
            if (rawDone && uri != null) {
                onSuccess(uri)
                cleanup()
            }
        }

        jpegReader.setOnImageAvailableListener({ r ->
            val image = r.acquireNextImage() ?: return@setOnImageAvailableListener
            val bytes = image.use { ByteArray(it.planes[0].buffer.remaining()).also { b -> it.planes[0].buffer.get(b) } }
            val uri = try {
                finishJpeg(bytes, jpegSize, chars, location)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to crop photo", e)
                null
            }
            if (uri == null) {
                cleanup()
                onError(Exception("Failed to save photo"))
                return@setOnImageAvailableListener
            }
            jpegUri = uri.toString()
            maybeFinish()
        }, backgroundHandler)

        rawReader?.setOnImageAvailableListener({ r ->
            rawImage = r.acquireNextImage()
            maybeFinish()
        }, backgroundHandler)

        val surfaces = listOfNotNull(warmup, jpegReader.surface, rawReader?.surface)
        createSession(camera, surfaces, onConfigured = { session ->
            warmUp(camera, session, warmup) { _ ->
                try {
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(jpegReader.surface)
                        rawReader?.let { addTarget(it.surface) }
                        applyCommon(this)
                        set(CaptureRequest.JPEG_ORIENTATION, outputRotation(chars))
                        set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                        location?.let { set(CaptureRequest.JPEG_GPS_LOCATION, it) }
                        // Keep the focus/exposure warm-up locked on the tapped spot.
                        tap?.let { applyTapMetering(this, chars, it) }
                        // Long-press lock: same lens position as the warm-up (manual focus still wins).
                        lockedFocus(chars)?.let { applyLockedFocus(this, it) }
                        applyProConfig(this)
                    }.build()
                    session.capture(request, object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                            rawResult = result
                            maybeFinish()
                        }

                        override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                            cleanup()
                            onError(Exception("Capture failed: ${failure.reason}"))
                        }
                    }, backgroundHandler)
                } catch (e: Exception) {
                    cleanup()
                    onError(e)
                }
            }
        }, onFailed = {
            cleanup()
            onError(Exception("Session configuration failed"))
        })
    }

    /**
     * Saves the camera's JPEG as is when it already matches the viewfinder, otherwise decodes
     * only the visible region, turns it upright (the camera may have rotated the pixels or
     * only tagged EXIF), mirrors front selfies if wanted and re-encodes it.
     */
    private fun finishJpeg(bytes: ByteArray, size: Size, chars: CameraCharacteristics, location: Location?): Uri? {
        val extra = extraCrop()
        val view = photoAspect()?.let { FrameGeometry.centerCrop(size.width, size.height, it) }
        // Zoom past the camera's maximum (ExtendedZoom): decode only that crop, scaled back below.
        val box = if (extra > 1f) ExtendedZoom.cropBox(view ?: FrameGeometry.Box(0, 0, size.width, size.height), extra) else view
        val crop = box != null && (box.width != size.width || box.height != size.height)
        val mirror = currentPrefs.mirrorSelfies && isFront(chars)
        if (!crop && !mirror) return saveJpegBytes(bytes)
        val orientation = android.media.ExifInterface(java.io.ByteArrayInputStream(bytes))
            .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL)
        val degrees = when (orientation) {
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
        val region = box?.let { Rect(it.left, it.top, it.left + it.width, it.top + it.height) }
            ?: Rect(0, 0, size.width, size.height)
        // A centered crop of the stored image is the same centered crop after rotating it.
        val decoded = BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
            .run { try { decodeRegion(region, null) } finally { recycle() } }
            ?: return null
        val full = if (box != null && extra > 1f) {
            val target = view ?: FrameGeometry.Box(0, 0, size.width, size.height)
            Bitmap.createScaledBitmap(decoded, target.width, target.height, true).also { if (it !== decoded) decoded.recycle() }
        } else decoded
        val upright = rotate(full, degrees)
        val finished = if (mirror) {
            Bitmap.createBitmap(upright, 0, 0, upright.width, upright.height, Matrix().apply { postScale(-1f, 1f) }, true)
                .also { if (it !== upright) upright.recycle() }
        } else upright
        return mediaSaver.saveJpeg(finished, "IMG", location).also { finished.recycle() }
    }

    private fun saveJpegBytes(bytes: ByteArray): Uri? {
        val resolver = context.contentResolver
        val values = mediaSaver.newPhotoValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 1) }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri, "wt")?.use { it.write(bytes) } ?: throw IllegalStateException("No stream")
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            null
        }
    }

    private fun saveDng(chars: CameraCharacteristics, image: Image, result: TotalCaptureResult, rotation: Int, location: Location?) {
        val resolver = context.contentResolver
        val values = mediaSaver.newPhotoValues("RAW").apply {
            put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        try {
            if (uri == null) return
            DngCreator(chars, result).use { dng ->
                dng.setOrientation(
                    when (rotation) {
                        90 -> android.media.ExifInterface.ORIENTATION_ROTATE_90
                        180 -> android.media.ExifInterface.ORIENTATION_ROTATE_180
                        270 -> android.media.ExifInterface.ORIENTATION_ROTATE_270
                        else -> android.media.ExifInterface.ORIENTATION_NORMAL
                    }
                )
                location?.let { dng.setLocation(it) }
                resolver.openOutputStream(uri, "wt")?.use { dng.writeImage(it, image) }
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save DNG", e)
            uri?.let { resolver.delete(it, null, null) }
        } finally {
            image.close()
        }
    }

    private fun decodeJpeg(image: Image): Bitmap? {
        val buffer = image.planes[0].buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = false
        })
    }

    private fun rotate(bitmap: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return bitmap
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true).also {
            if (it !== bitmap) bitmap.recycle()
        }
    }

    /** Manual controls, only while the panel is on (same rules as CameraXProvider.applyProConfigLive). */
    private fun applyProConfig(builder: CaptureRequest.Builder) {
        if (!isProMode) return
        val cfg = currentProConfig
        if (cfg.hasManualExposure) {
            // Manual exposure needs both values; fill the missing one like the preview does.
            builder[CaptureRequest.CONTROL_AE_MODE] = CaptureRequest.CONTROL_AE_MODE_OFF
            builder[CaptureRequest.SENSOR_SENSITIVITY] = cfg.iso ?: ProConfig.MANUAL_DEFAULT_ISO
            builder[CaptureRequest.SENSOR_EXPOSURE_TIME] = cfg.shutterSpeedNs ?: ProConfig.MANUAL_DEFAULT_SHUTTER_NS
        }
        cfg.focusDistance?.let {
            builder[CaptureRequest.CONTROL_AF_MODE] = CaptureRequest.CONTROL_AF_MODE_OFF
            builder[CaptureRequest.LENS_FOCUS_DISTANCE] = it
        }
        cfg.whiteBalanceKelvin?.let { kelvin ->
            builder[CaptureRequest.CONTROL_AWB_MODE] = when {
                kelvin < 3300 -> CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
                kelvin < 4600 -> CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT
                kelvin < 6000 -> CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
                else -> CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
            }
        }
    }

    // ---------------------------------------------------------------------
    // Slow motion
    // ---------------------------------------------------------------------

    override fun startSlowMoVideo(onSuccess: () -> Unit, onError: (Exception) -> Unit) {
        startBackgroundThread()
        val handler = backgroundHandler ?: run {
            onError(IllegalStateException("Camera thread not running"))
            return
        }
        val timeLapse = currentMode == CameraMode.TIME_LAPSE
        // Plain video reaches Camera2 only for a lens CameraX can't record from (no profiles).
        val lensVideo = currentMode == CameraMode.VIDEO
        handler.post {
            val token = ++recordingToken
            val cameraId = if (timeLapse || lensVideo) findCameraId(currentCameraSelector) else findHighSpeedCamera()
            if (cameraId == null) {
                onError(
                    IllegalStateException(
                        when {
                            timeLapse -> "No camera found"
                            isFrontCamera -> "Slow motion isn't available on the front camera"
                            else -> "This device does not support high-speed video"
                        }
                    )
                )
                return@post
            }
            openCamera(cameraId, { camera ->
                when {
                    token != recordingToken -> {
                        // Stopped while the camera was opening: nothing was recorded.
                        camera.close()
                        if (cameraDevice == camera) cameraDevice = null
                    }
                    timeLapse -> setupTimeLapseRecording(camera, token, onSuccess, onError)
                    lensVideo -> setupLensVideoRecording(camera, token, onSuccess, onError)
                    else -> setupHighSpeedRecording(camera, token, onSuccess, onError)
                }
            }, { e ->
                if (token == recordingToken) {
                    abortSlowMo()
                    onError(e)
                }
            })
        }
    }

    /** MediaRecorder writing H.264 at 30 fps (silent unless [withAudio]) into a new pending MediaStore video. */
    private fun prepareRecorder(
        prefix: String,
        chars: CameraCharacteristics,
        withAudio: Boolean = false,
        configure: MediaRecorder.() -> Unit,
    ): MediaRecorder {
        val resolver = context.contentResolver
        val values = mediaSaver.newVideoValues(prefix).apply { put(MediaStore.MediaColumns.IS_PENDING, 1) }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Unable to create video entry")
        slowMoUri = uri // set first, so a failure below deletes the entry (abortSlowMo)
        val pfd = resolver.openFileDescriptor(uri, "rw") ?: throw IllegalStateException("Unable to open video file")
        slowMoPfd = pfd
        return MediaRecorder(context).apply {
            mediaRecorder = this
            // Sources come before the output format, encoders after it.
            if (withAudio) setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (withAudio) {
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(LENS_VIDEO_AUDIO_BIT_RATE)
                setAudioSamplingRate(LENS_VIDEO_AUDIO_SAMPLE_RATE)
                setAudioChannels(2)
            }
            setVideoFrameRate(SlowMotion.PLAYBACK_FPS)
            setOrientationHint(outputRotation(chars))
            locationProvider()?.let { setLocation(it.latitude.toFloat(), it.longitude.toFloat()) }
            configure()
            setOutputFile(pfd.fileDescriptor)
            prepare()
        }
    }

    /**
     * Surface over the UI's recording preview with buffers of the stream [size], or null when
     * the UI shows none. Reports the upright size first so the view can crop it.
     */
    private fun attachRecordingPreview(size: Size, chars: CameraCharacteristics): Surface? {
        val target = recordingPreview ?: return null
        return try {
            target.surfaceTexture.setDefaultBufferSize(size.width, size.height)
            val sideways = (chars[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90) % 180 != 0
            target.onStreamSize(if (sideways) Size(size.height, size.width) else size)
            Surface(target.surfaceTexture).also { recordingPreviewSurface = it }
        } catch (e: Exception) {
            Log.w(TAG, "Recording preview unavailable", e)
            null
        }
    }

    private fun releaseRecordingPreviewSurface() {
        recordingPreviewSurface?.release()
        recordingPreviewSurface = null
    }

    /**
     * Creates the recording session with the live [preview] as a second output when there is
     * one (if the camera rejects that, records without it), runs [repeat] to start the frames,
     * then starts [recorder]. Callbacks of a stopped recording ([token] outdated) do nothing.
     */
    private fun startRecordingSession(
        camera: CameraDevice,
        token: Int,
        recorder: MediaRecorder,
        recorderSurface: Surface,
        preview: Surface?,
        type: Int,
        label: String,
        onSuccess: () -> Unit,
        onError: (Exception) -> Unit,
        repeat: (CameraCaptureSession, List<Surface>) -> Unit,
    ) {
        val targets = listOfNotNull(preview, recorderSurface)
        fun fallBack(cause: Exception?) {
            if (preview != null) {
                Log.w(TAG, "$label session with live preview failed; recording without it", cause)
                releaseRecordingPreviewSurface()
                startRecordingSession(camera, token, recorder, recorderSurface, null, type, label, onSuccess, onError, repeat)
            } else {
                abortSlowMo()
                onError(cause ?: Exception("$label session configuration failed"))
            }
        }
        try {
            createSession(camera, targets, type, onConfigured = { session ->
                if (token != recordingToken) return@createSession
                try {
                    repeat(session, targets)
                    recorder.start()
                    onSuccess()
                } catch (e: Exception) {
                    abortSlowMo()
                    onError(e)
                }
            }, onFailed = {
                if (token == recordingToken) fallBack(null)
            })
        } catch (e: Exception) {
            fallBack(e)
        }
    }

    /**
     * Time lapse: a regular repeating session feeds MediaRecorder, which keeps one
     * frame every 1/[TIME_LAPSE_CAPTURE_FPS] s and encodes at 30 fps (15x speed-up).
     */
    private fun setupTimeLapseRecording(camera: CameraDevice, token: Int, onSuccess: () -> Unit, onError: (Exception) -> Unit) {
        try {
            val chars = characteristics(camera)
            val configs = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
            val size = configs?.getOutputSizes(MediaRecorder::class.java)
                ?.filter { it.width <= 1920 && it.height <= 1080 && it.width * 9 == it.height * 16 }
                ?.maxByOrNull { it.width * it.height }
                ?: Size(1280, 720)
            val fpsRange = chars[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]
                ?.filter { it.upper == 30 }?.minByOrNull { it.lower } ?: Range(15, 30)

            val recorder = prepareRecorder("TIMELAPSE", chars) {
                setVideoEncodingBitRate(12_000_000)
                setCaptureRate(TIME_LAPSE_CAPTURE_FPS)
                setVideoSize(size.width, size.height)
            }
            val preview = attachRecordingPreview(size, chars)
            startRecordingSession(
                camera, token, recorder, recorder.surface, preview, SessionConfiguration.SESSION_REGULAR,
                "Time-lapse", onSuccess, onError,
            ) { session, targets ->
                // The preview runs at 30 fps; MediaRecorder keeps 2 frames a second.
                val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                    targets.forEach { addTarget(it) }
                    applyCommon(this)
                    applyTorch(this, chars)
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                    set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                }.build()
                session.setRepeatingRequest(request, null, backgroundHandler)
            }
        } catch (e: Exception) {
            abortSlowMo()
            onError(e)
        }
    }

    /**
     * Ordinary video from a lens CameraX has no recorder profiles for (issue #19; adapted from
     * @theogatsios's fork, commit 71d78c2b): 30 fps H.264 with sound when allowed, at the chosen
     * resolution (4K or 1080p, 16:9, or the largest 16:9 size below it the lens offers),
     * stabilization as set. The zoom is fixed for the recording.
     */
    private fun setupLensVideoRecording(camera: CameraDevice, token: Int, onSuccess: () -> Unit, onError: (Exception) -> Unit) {
        try {
            val chars = characteristics(camera)
            val maxWidth = if (currentPrefs.videoResolution == com.fearmikey.camera.domain.model.VideoResolution.RES_4K) 3840 else 1920
            val size = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
                ?.getOutputSizes(MediaRecorder::class.java)
                ?.filter { it.width <= maxWidth && it.width * 9 == it.height * 16 }
                ?.maxByOrNull { it.width * it.height }
                ?: Size(1920, 1080)
            val fpsRange = chars[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]
                ?.filter { it.upper == 30 }?.maxByOrNull { it.lower } ?: Range(30, 30)
            val withAudio = currentPrefs.recordAudio &&
                ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            Log.i(TAG, "Lens video on ${camera.id}: ${size.width}x${size.height} at $fpsRange, audio $withAudio")

            val recorder = prepareRecorder("VID", chars, withAudio) {
                setVideoEncodingBitRate(if (size.width >= 3840) 40_000_000 else 16_000_000)
                setVideoSize(size.width, size.height)
            }
            val preview = attachRecordingPreview(size, chars)
            startRecordingSession(
                camera, token, recorder, recorder.surface, preview, SessionConfiguration.SESSION_REGULAR,
                "Lens video", onSuccess, onError,
            ) { session, targets ->
                val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                    targets.forEach { addTarget(it) }
                    applyCommon(this)
                    applyTorch(this, chars)
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                    set(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        if (currentPrefs.videoStabilization) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                        else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
                    )
                }.build()
                session.setRepeatingRequest(request, null, backgroundHandler)
            }
        } catch (e: Exception) {
            abortSlowMo()
            onError(e)
        }
    }

    /**
     * Slow motion: a constrained high-speed session at the chosen rate (UserPreferences.slowMotionFps,
     * else the closest the camera offers) feeds MediaRecorder, which encodes at 30 fps so the file
     * itself plays back slowed down. The live preview gets the first frame of every burst.
     */
    private fun setupHighSpeedRecording(camera: CameraDevice, token: Int, onSuccess: () -> Unit, onError: (Exception) -> Unit) {
        try {
            val chars = characteristics(camera)
            val configs = highSpeedConfigs(camera.id, chars)
            val fps = SlowMotion.resolveFps(currentPrefs.slowMotionFps, SlowMotion.rates(configs))
            val config = fps?.let { SlowMotion.pick(configs, it) }
                ?: throw IllegalStateException("This device does not support high-speed video")
            val fpsRange = Range(config.fps, config.fps)
            val size = Size(config.width, config.height)
            Log.i(TAG, "Slow motion: ${size.width}x${size.height} at ${config.fps} fps")

            val recorder = prepareRecorder("SLOMO", chars) {
                setVideoEncodingBitRate(SlowMotion.bitRate(config))
                setCaptureRate(config.fps.toDouble())
                setVideoSize(size.width, size.height)
            }
            // Every output of a high-speed session must have the recording's size.
            val preview = attachRecordingPreview(size, chars)
            startRecordingSession(
                camera, token, recorder, recorder.surface, preview, SessionConfiguration.SESSION_HIGH_SPEED,
                "High-speed", onSuccess, onError,
            ) { session, targets ->
                val highSpeed = session as CameraConstrainedHighSpeedCaptureSession
                fun request(withControls: Boolean) = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                    targets.forEach { addTarget(it) }
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                    if (withControls) {
                        // Zoom, brightness and torch are among the keys high-speed sessions accept.
                        applyCommon(this)
                        applyTorch(this, chars)
                    }
                }.build()
                // In each burst only the first request also targets the preview (30 fps there).
                try {
                    highSpeed.setRepeatingBurst(highSpeed.createHighSpeedRequestList(request(true)), null, backgroundHandler)
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "High-speed request rejected with zoom/torch; recording without them", e)
                    highSpeed.setRepeatingBurst(highSpeed.createHighSpeedRequestList(request(false)), null, backgroundHandler)
                }
            }
        } catch (e: Exception) {
            abortSlowMo()
            onError(e)
        }
    }

    /** Background thread. Drops a recording that failed to start: deletes the file, closes the camera. */
    private fun abortSlowMo() {
        recordingToken++
        mediaRecorder?.release()
        mediaRecorder = null
        slowMoPfd?.close()
        slowMoPfd = null
        slowMoUri?.let { context.contentResolver.delete(it, null, null) }
        slowMoUri = null
        closeCamera()
        releaseRecordingPreviewSurface()
    }

    override fun stopSlowMoVideo(onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        val handler = backgroundHandler ?: run {
            onError(IllegalStateException("Not recording"))
            return
        }
        // Off the main thread: finalizing the MP4 in MediaRecorder.stop can take a while.
        handler.post { finishRecording(onSuccess, onError) }
    }

    /** Background thread. Saves the recording and closes the camera; exactly one callback. */
    private fun finishRecording(onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        recordingToken++ // a start that is still opening the camera backs out
        val uri = slowMoUri
        var ok = mediaRecorder != null
        try {
            mediaRecorder?.stop()
        } catch (e: RuntimeException) {
            // Thrown when no frames were recorded (or the recorder never started).
            Log.w(TAG, "MediaRecorder.stop failed", e)
            ok = false
        }
        mediaRecorder?.release()
        mediaRecorder = null
        slowMoPfd?.close()
        slowMoPfd = null
        slowMoUri = null
        closeCamera()
        releaseRecordingPreviewSurface()

        when {
            // Stopped before the camera was even open.
            uri == null -> onError(Exception("Video too short"))
            ok -> {
                context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                onSuccess(uri.toString())
            }
            else -> {
                context.contentResolver.delete(uri, null, null)
                onError(Exception("Video too short"))
            }
        }
    }

    override fun setRecordingPreview(target: RecordingPreviewTarget?) {
        recordingPreview = target
    }

    /**
     * Cached per facing: the lookup reads the characteristics of every camera (a binder call
     * each) and the answer never changes, while this is asked after every rebind.
     */
    override fun getSlowMotionFrameRates(): List<Int> {
        val key = if (isFrontCamera) "front" else LensSelectors.idOf(currentCameraSelector) ?: "back"
        return slowMotionRatesCache.getOrPut(key) {
            val id = findHighSpeedCamera() ?: return@getOrPut emptyList()
            SlowMotion.rates(highSpeedConfigs(id, cameraManager.getCameraCharacteristics(id)))
        }
    }

    /** Fixed-rate high-speed sizes of a camera (recording needs a fixed rate). */
    private fun highSpeedConfigs(cameraId: String, chars: CameraCharacteristics): List<HighSpeedConfig> =
        highSpeedConfigCache.getOrPut(cameraId) {
            val hasHighSpeed = chars[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES]
                ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO) == true
            val map = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
            if (!hasHighSpeed || map == null) return@getOrPut emptyList()
            runCatching {
                map.highSpeedVideoSizes.flatMap { size ->
                    map.getHighSpeedVideoFpsRangesFor(size)
                        .filter { it.lower == it.upper }
                        .map { HighSpeedConfig(size.width, size.height, it.upper) }
                }
            }.getOrElse {
                Log.w(TAG, "High-speed configurations unreadable for camera $cameraId", it)
                emptyList()
            }
        }

    /** Video "Flash On" is a torch; CameraX is unbound while Camera2 records, so set it here. */
    private fun applyTorch(builder: CaptureRequest.Builder, chars: CameraCharacteristics) {
        val wanted = currentPrefs.lightMode == LightMode.FLASH && !isFrontCamera &&
            chars[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true
        if (!wanted) return
        builder[CaptureRequest.CONTROL_AE_MODE] = CaptureRequest.CONTROL_AE_MODE_ON
        builder[CaptureRequest.FLASH_MODE] = CaptureRequest.FLASH_MODE_TORCH
    }

    override fun pauseVideo() {
        backgroundHandler?.post {
            try {
                mediaRecorder?.pause()
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Pause before the recording started", e)
            }
        }
    }

    override fun resumeVideo() {
        backgroundHandler?.post {
            try {
                mediaRecorder?.resume()
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Resume without a paused recording", e)
            }
        }
    }

    /** Scanned once: the answer never changes while the app runs. */
    private val rearLensScan: List<com.fearmikey.camera.domain.model.RearLens> by lazy {
        findMainCameraId(CameraSelector.DEFAULT_BACK_CAMERA)?.let { LensCatalog.extraLenses(cameraManager, it) }.orEmpty()
    }

    override fun getRearLenses(): List<com.fearmikey.camera.domain.model.RearLens> = rearLensScan

    // CameraXProvider decides this (HybridCaptureEngine asks it); Camera2 records whatever it is given.
    override val videoNeedsCamera2: Boolean get() = false

    override fun captureVideoSnapshot(onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        onError(UnsupportedOperationException("Video snapshot not supported during slow motion"))
    }

    // ---------------------------------------------------------------------
    // Astro
    // ---------------------------------------------------------------------

    /** Session in progress; set on the main thread (start) and cleared from [AstroCapture]'s thread. */
    @Volatile private var astro: AstroCapture? = null

    override fun getAstroCapabilities(): com.fearmikey.camera.domain.model.AstroCapabilities? {
        val cameraId = findCameraId(currentCameraSelector) ?: return null
        return AstroCapture.capabilities(cameraManager.getCameraCharacteristics(cameraId))
    }

    /** [onEvent] is called on the Camera2 background thread (HybridCaptureEngine moves it to main). */
    override fun startAstro(
        config: com.fearmikey.camera.domain.model.AstroConfig,
        onEvent: (com.fearmikey.camera.domain.model.AstroEvent) -> Unit,
    ) {
        if (astro != null) {
            onEvent(com.fearmikey.camera.domain.model.AstroEvent.Finished(0, null, IllegalStateException("An Astro session is already running")))
            return
        }
        startBackgroundThread()
        val handler = backgroundHandler
        val cameraId = findCameraId(currentCameraSelector)
        if (handler == null || cameraId == null) {
            onEvent(com.fearmikey.camera.domain.model.AstroEvent.Finished(0, null, IllegalStateException("No camera found")))
            return
        }
        val session = try {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            AstroCapture(
                context = context,
                cameraManager = cameraManager,
                handler = handler,
                cameraId = cameraId,
                config = config,
                zoomRatio = currentZoomRatio,
                rotation = outputRotation(chars),
                location = locationProvider(),
                onEvent = { event ->
                    if (event is com.fearmikey.camera.domain.model.AstroEvent.Finished) astro = null
                    onEvent(event)
                },
            )
        } catch (e: Exception) {
            onEvent(com.fearmikey.camera.domain.model.AstroEvent.Finished(0, null, e))
            return
        }
        astro = session
        // Any device left open by an earlier capture goes first (on its thread), then Astro opens.
        handler.post { closeCamera() }
        session.start()
    }

    override fun stopAstro() {
        astro?.stop()
    }

    private fun findCameraId(selector: CameraSelector): String? {
        // A rear lens outside the default camera, chosen in the lens row (LensSelectors).
        LensSelectors.idOf(selector)?.let { return it }
        return findMainCameraId(selector)
    }

    /** The default camera facing [selector]'s way (CameraX's DEFAULT_*_CAMERA), whatever lens is chosen. */
    private fun findMainCameraId(selector: CameraSelector): String? {
        val lensFacing = if (selector == CameraSelector.DEFAULT_FRONT_CAMERA) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        return cameraManager.cameraIdList.firstOrNull {
            cameraManager.getCameraCharacteristics(it)[CameraCharacteristics.LENS_FACING] == lensFacing
        }
    }

    /**
     * A high-speed capable camera facing the same way as the selected one (never silently the
     * other side: selfie slow motion must not record from the rear camera).
     */
    private fun findHighSpeedCamera(): String? {
        val lensFacing = if (isFrontCamera) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val preferred = findCameraId(currentCameraSelector)
        val candidates = listOfNotNull(preferred) + cameraManager.cameraIdList.filter { it != preferred }
        return candidates.firstOrNull { id ->
            val chars = cameraManager.getCameraCharacteristics(id)
            chars[CameraCharacteristics.LENS_FACING] == lensFacing &&
                SlowMotion.rates(highSpeedConfigs(id, chars)).isNotEmpty()
        }
    }

    // ---------------------------------------------------------------------
    // State setters (CameraX owns live preview controls)
    // ---------------------------------------------------------------------

    override fun setProMode(enabled: Boolean) {
        isProMode = enabled
    }

    override fun updateManualConfig(config: ProConfig) {
        currentProConfig = config
    }

    override fun setZoom(ratio: Float) {
        // Applied to Camera2 bursts so Night/HDR respect the selected zoom.
        currentZoomRatio = ratio
    }

    /** CONTROL_ZOOM_RATIO_RANGE's upper end per camera id (read once; 0 = unknown). */
    private val maxZoomCache = java.util.concurrent.ConcurrentHashMap<String, Float>()

    /** The current camera's own maximum zoom, or 0 while unknown. */
    private fun maxHardwareZoom(): Float {
        val id = findCameraId(currentCameraSelector) ?: return 0f
        return maxZoomCache.getOrPut(id) {
            runCatching { cameraManager.getCameraCharacteristics(id)[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE]?.upper }
                .getOrNull() ?: 0f
        }
    }

    /** Center crop on top of the camera's zoom for zoom past its maximum (ExtendedZoom; 1 = none). */
    private fun extraCrop(): Float = ExtendedZoom.extraCrop(currentZoomRatio, maxHardwareZoom())

    /** Remembers the tap; the next capture meters and focuses there (CameraX reports focus). */
    override fun focusAt(x: Float, y: Float, lock: Boolean, onComplete: (Boolean) -> Unit) {
        focusPoint = x.coerceIn(0f, 1f) to y.coerceIn(0f, 1f)
        lockedFocusDistance = null
    }

    /**
     * Lens position (diopters) of the viewfinder's long-press lock, or null without one. Set by
     * HybridCaptureEngine right before a capture: CameraX measured it, and with the picture
     * recomposed since, focusing on the tapped spot again would hit something else.
     */
    fun setLockedFocusDistance(distance: Float?) {
        lockedFocusDistance = distance
    }

    override fun cancelFocus() {
        focusPoint = null
        lockedFocusDistance = null
    }

    override fun setOnFocusReleasedListener(listener: () -> Unit) {}

    override fun setViewfinderAspectRatio(widthOverHeight: Float) {
        if (widthOverHeight > 0f) viewfinderWOverH = widthOverHeight
    }
    override fun setFlashMode(flashMode: FlashMode) {}
    override fun setTorchEnabled(enabled: Boolean) {}
    override fun playShutterSound() {}
    override fun playTimerTickSound() {}
    override fun playStartRecordingSound() {}
    override fun playStopRecordingSound() {}
    override fun setGestureTriggerEnabled(enabled: Boolean) {}
    override fun setOnGestureListener(listener: (GestureResult) -> Unit) {}
    override fun setOnPanoramaProgressListener(listener: (com.fearmikey.camera.domain.model.PanoramaProgress) -> Unit) {}
    override fun setOnCameraReadyListener(listener: () -> Unit) {}

    override fun setTargetRotation(rotation: Int) {
        targetRotation = rotation
    }

    override fun setExposureCompensation(index: Int) {
        exposureIndex = index
    }

    // Scene analysis runs on the CameraX preview, not here.
    override fun setOnLowLightListener(listener: (Boolean) -> Unit) {}

    /** Called on the Camera2 background thread (HybridCaptureEngine moves it to the main thread). */
    override fun setOnCaptureProgressListener(listener: (Float) -> Unit) {
        progressListener = listener
    }

    /** Called on the Camera2 background thread, like the progress listener. Stacks only. */
    override fun setOnCaptureStageListener(listener: (CaptureStage) -> Unit) {
        stageListener = listener
    }

    override fun finishCaptureEarly() {
        val stop = stackStopper ?: return
        backgroundHandler?.post(stop)
    }
    override fun setOnCodeScanListener(listener: (com.fearmikey.camera.data.engine.analysis.CodeScanFrame) -> Unit) = Unit
    override fun setOnPortraitFacesListener(listener: (com.fearmikey.camera.data.engine.analysis.PortraitFaceFrame) -> Unit) = Unit

    // Camera2 captures (Night, HDR, RAW, ...) hold the camera until they are saved.
    override fun setOnCaptureHandedOffListener(listener: () -> Unit) = Unit
    /** Bursts are routed by HybridCaptureEngine (it calls [captureZoomBurst]). */
    override fun plansZoomBurst(): Boolean = false

    override fun startPanorama(onSuccess: () -> Unit, onError: (Exception) -> Unit) {
        onError(UnsupportedOperationException("Panorama not supported in Camera2Provider"))
    }

    override fun stopPanorama(onSuccess: (String) -> Unit, onError: (Exception) -> Unit) {
        onError(UnsupportedOperationException("Panorama not supported in Camera2Provider"))
    }

    override fun unbind() {
        // The camera thread quits below: an Astro session can't report any more.
        astro?.let { session ->
            astro = null
            backgroundHandler?.post { session.abandon() } ?: session.abandon()
        }
        // Recording state belongs to the background thread; quitSafely still runs this.
        val handler = backgroundHandler
        if (handler != null) {
            handler.post { if (mediaRecorder != null) abortSlowMo() else closeCamera() }
        } else {
            closeCamera()
        }
        stopBackgroundThread()
    }

    private companion object {
        const val TAG = "Camera2Provider"
        // Night's exposure and frame count rules are in domain/model/NightExposure.kt.
        const val NIGHT_PROBE_ROUNDS = 2 // test frames before the burst, at most
        const val PROBE_SAMPLE_STEP = 8 // luma histogram: every 8th pixel each way
        const val AE_PINNED_FRAMES = 6 // metering: AE values unchanged this long are final
        const val STACK_EARLY_STOP_MIN_FRAMES = 3 // finishCaptureEarly still merges at least this many
        const val LONG_EXPOSURE_FRAMES_MIN = 16
        const val LONG_EXPOSURE_FRAMES_MAX = 32
        const val LONG_EXPOSURE_TARGET_NS = 2_000_000_000L // planned burst length (back-to-back frames)
        const val DEFAULT_FRAME_DURATION_NS = 33_333_333L // if the stream's minimum is unknown
        const val TIME_LAPSE_CAPTURE_FPS = 2.0
        const val MAX_NIGHT_PIXELS = 12_600_000L // Night and Long exposure stacks
        const val MAX_HDR_PIXELS = 8_400_000L
        const val TAP_REGION_SIZE = 0.1f // tap metering region, fraction of the frame (as CameraX)
        const val TAP_FOCUS_EXTRA_MS = 1000L // extra warm-up time for an AF scan after a tap
        const val HANDHELD_MAX_EXPOSURE_NS = 125_000_000L // 1/8 s per frame at 1x: hand-holdable
        const val HANDHELD_MAX_EXPOSURE_NO_OIS_NS = 66_000_000L // 1/15 s without optical stabilization
        const val HANDHELD_MIN_EXPOSURE_NS = 33_000_000L // never cap below 1/30 s, even zoomed in
        const val MAX_PLAN_GAIN = 4.0 // Long exposure: brightness the sensor couldn't reach, applied in the merge
        const val HDR_MAX_EXPOSURE_NS = 250_000_000L
        const val LENS_VIDEO_AUDIO_BIT_RATE = 192_000
        const val LENS_VIDEO_AUDIO_SAMPLE_RATE = 48_000
        /** Warm-up ends this long after its limit even if no frame result ever arrives (CamX). */
        const val WARMUP_GRACE_MS = 300L
        const val CAPTURE_TIMEOUT_MS = 30_000L // up to 32 full-resolution frames + merge on slow phones
        // Shutter ring progress per stage (multi-frame captures).
        const val PROGRESS_METERED = 0.08f
        const val STACK_PROGRESS_FRAMES_END = 0.85f
        const val HDR_PROGRESS_FRAMES_END = 0.45f
        const val PROGRESS_MERGED = 0.95f
        val HDR_EV_STOPS = listOf(-2f, 0f, 2f)
    }
}
