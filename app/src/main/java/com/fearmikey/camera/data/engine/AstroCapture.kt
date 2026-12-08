package com.fearmikey.camera.data.engine

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.location.Location
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import com.fearmikey.camera.domain.model.AstroCapabilities
import com.fearmikey.camera.domain.model.AstroConfig
import com.fearmikey.camera.domain.model.AstroEvent
import com.fearmikey.camera.domain.model.AstroStops
import com.fearmikey.camera.domain.model.AstroWbPreset
import com.fearmikey.camera.domain.model.KelvinWhiteBalance
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Astro mode: a tripod interval shooter for star trails. Opens the lens with Camera2 and takes
 * [AstroConfig.frames] frames (or until [stop]) with fully manual, identical settings: ISO,
 * exposure time (up to the sensor's real maximum, not the viewfinder's 1 s cap), focus locked
 * at the set distance (infinity by default), a fixed white balance and OIS off. Each frame is
 * saved as the camera's JPEG plus an optional DNG into its own folder (DCIM/Astro/<start time>),
 * ready for stacking.
 *
 * The next exposure starts as soon as the previous one is read out (saving runs on its own
 * thread), so gaps in the trails are only the sensor readout plus [AstroConfig.gapMs].
 *
 * All Camera2 work runs on [handler]; [onEvent] is called on that thread too. The owner must
 * not use the camera while a session runs (CameraX is released by HybridCaptureEngine).
 */
class AstroCapture(
    private val context: Context,
    private val cameraManager: CameraManager,
    private val handler: Handler,
    private val cameraId: String,
    config: AstroConfig,
    private val zoomRatio: Float,
    /** Clockwise rotation that makes the sensor output upright (JPEG_ORIENTATION / DNG orientation). */
    private val rotation: Int,
    private val location: Location?,
    private val onEvent: (AstroEvent) -> Unit,
) {
    private val chars = cameraManager.getCameraCharacteristics(cameraId)
    private val config = capabilities(chars).let { config.clampedTo(it) }

    private val sessionStart = Date()
    private val folder = "${FOLDER_ROOT}/${FOLDER_DATE.format(sessionStart)}"
    private val filePrefix = "ASTRO_${FILE_DATE.format(sessionStart)}"

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var request: CaptureRequest? = null

    /** Saving runs here so the next exposure never waits for storage. */
    private val saver: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "AstroSaver") }
    private val pendingSaves = AtomicInteger(0)
    private val saved = AtomicInteger(0)

    // State below is confined to [handler]'s thread.
    private var frameIndex = 0
    private var inFlight: Frame? = null
    private var stopping = false
    private var finished = false
    private var waitingForStorage = false
    private var consecutiveFailures = 0
    private var error: Exception? = null
    /** Long exposures: still sending the manual ISO (dropped if the camera then ignores the exposure). */
    private var extendedWithIso = true

    private class Frame(val index: Int) {
        var jpeg: ByteArray? = null
        var raw: Image? = null
        var result: TotalCaptureResult? = null
    }

    private val frameTimeout = Runnable { fail(java.util.concurrent.TimeoutException("Frame $frameIndex never arrived")) }
    private val nextFrame = Runnable { captureNext() }

    fun start() = handler.post { open() }

    /** Ends the session: an exposure in progress is discarded, frames already taken are kept. */
    fun stop() = handler.post {
        if (finished || stopping) return@post
        stopping = true
        handler.removeCallbacks(nextFrame)
        handler.removeCallbacks(frameTimeout)
        try {
            session?.abortCaptures()
        } catch (_: Exception) {
        }
        inFlight?.raw?.close()
        inFlight = null
        finishWhenSaved()
    }

    // ---------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun open() {
        try {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    if (stopping) finishWhenSaved() else configure(camera)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    // Another app (or the system, when this one went to the background) took the camera.
                    camera.close()
                    device = null
                    fail(IllegalStateException("The camera was taken by another app or the screen turned off"))
                }

                override fun onError(camera: CameraDevice, code: Int) {
                    camera.close()
                    device = null
                    fail(IllegalStateException("Camera error $code"))
                }
            }, handler)
        } catch (e: Exception) {
            fail(e)
        }
    }

    private fun configure(camera: CameraDevice) {
        val map = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
        val rawSize = if (config.saveRaw) map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.pixels() } else null
        // Stacking wants the binned sensor size; huge quad-Bayer JPEGs only add noise and storage.
        val jpegSize = map?.getOutputSizes(ImageFormat.JPEG)?.let { sizes ->
            val cap = maxOf(rawSize?.pixels() ?: 0L, MAX_JPEG_PIXELS)
            sizes.filter { it.pixels() <= cap }.maxByOrNull { it.pixels() } ?: sizes.minByOrNull { it.pixels() }
        } ?: run {
            fail(IllegalStateException("No JPEG output"))
            return
        }
        val jpeg = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, READER_IMAGES)
        val raw = rawSize?.let { ImageReader.newInstance(it.width, it.height, ImageFormat.RAW_SENSOR, READER_IMAGES) }
        jpegReader = jpeg
        rawReader = raw

        jpeg.setOnImageAvailableListener({ r ->
            val image = r.acquireNextImage() ?: return@setOnImageAvailableListener
            val bytes = image.use { img ->
                val buf = img.planes[0].buffer
                ByteArray(buf.remaining()).also { buf.get(it) }
            }
            val frame = inFlight
            if (frame == null || frame.jpeg != null) return@setOnImageAvailableListener // a stray from an aborted frame
            frame.jpeg = bytes
            tryComplete(frame)
        }, handler)
        raw?.setOnImageAvailableListener({ r ->
            val image = r.acquireNextImage() ?: return@setOnImageAvailableListener
            val frame = inFlight
            if (frame == null || frame.raw != null) {
                image.close()
                return@setOnImageAvailableListener
            }
            frame.raw = image
            tryComplete(frame)
        }, handler)

        val outputs = listOfNotNull(jpeg.surface, raw?.surface).map { OutputConfiguration(it) }
        val executor = Executor { handler.post(it) }
        try {
            camera.createCaptureSession(SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR, outputs, executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        if (stopping) {
                            finishWhenSaved()
                            return
                        }
                        try {
                            request = buildRequest(camera)
                        } catch (e: Exception) {
                            fail(e)
                            return
                        }
                        onEvent(AstroEvent.Started(folder, config))
                        captureNext()
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) =
                        fail(IllegalStateException("The camera refused the RAW/JPEG session"))
                },
            ))
        } catch (e: Exception) {
            fail(e)
        }
    }

    private fun buildRequest(camera: CameraDevice, withIso: Boolean = true): CaptureRequest {
        val manualTemplate = capabilities(chars).manualSensor
        val builder = camera.createCaptureRequest(
            if (manualTemplate) CameraDevice.TEMPLATE_MANUAL else CameraDevice.TEMPLATE_STILL_CAPTURE
        )
        jpegReader?.let { builder.addTarget(it.surface) }
        rawReader?.let { builder.addTarget(it.surface) }

        // 3A: everything fixed. CONTROL_MODE stays AUTO only so that "auto WB" remains possible.
        builder[CaptureRequest.CONTROL_MODE] = CaptureRequest.CONTROL_MODE_AUTO
        builder[CaptureRequest.FLASH_MODE] = CaptureRequest.FLASH_MODE_OFF
        if (capabilities(chars).isExtended(config.shutterNs)) {
            applyExtendedExposure(builder, withIso)
        } else {
            builder[CaptureRequest.CONTROL_AE_MODE] = CaptureRequest.CONTROL_AE_MODE_OFF
            builder[CaptureRequest.SENSOR_SENSITIVITY] = config.iso
            builder[CaptureRequest.SENSOR_EXPOSURE_TIME] = config.shutterNs
            builder[CaptureRequest.SENSOR_FRAME_DURATION] = config.shutterNs
        }
        // No hidden digital gain after RAW (Pixels add it in dark scenes otherwise).
        chars[CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE]?.let {
            builder[CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST] = 100.coerceIn(it.lower, it.upper)
        }

        val minFocus = chars[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f
        if (minFocus > 0f) {
            builder[CaptureRequest.CONTROL_AF_MODE] = CaptureRequest.CONTROL_AF_MODE_OFF
            builder[CaptureRequest.LENS_FOCUS_DISTANCE] = config.focusDiopters.coerceIn(0f, minFocus)
        }
        // On a tripod OIS only adds drift between frames.
        if (chars[CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION]
                ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF) == true
        ) {
            builder[CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE] = CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
        }
        builder[CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE] = CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF

        chars[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE]?.let { range ->
            builder[CaptureRequest.CONTROL_ZOOM_RATIO] = zoomRatio.coerceIn(range.lower, range.upper)
        }

        applyWhiteBalance(builder)

        builder[CaptureRequest.JPEG_ORIENTATION] = rotation
        builder[CaptureRequest.JPEG_QUALITY] = 95.toByte()
        location?.let { builder[CaptureRequest.JPEG_GPS_LOCATION] = it }
        return builder.build()
    }

    /**
     * Exposures beyond SENSOR_INFO_EXPOSURE_TIME_RANGE through Qualcomm's exposure-time priority,
     * as Snapdragon Camera does it: AE stays on, select_priority = 1 (exposure time) and the time
     * in ns goes in use_iso_exp_priority. The camera then chooses the gain (ISO) itself; in a dark
     * sky that settles at a high, steady value within a frame or two.
     */
    private fun applyExtendedExposure(builder: CaptureRequest.Builder, withIso: Boolean) {
        try {
            builder.get(QC_SELECT_PRIORITY)
            builder.get(QC_ISO_EXP)
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException("This camera doesn't accept Qualcomm long exposures", e)
        }
        builder[CaptureRequest.CONTROL_AE_MODE] = CaptureRequest.CONTROL_AE_MODE_ON
        builder[CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION] = 0
        builder[QC_SELECT_PRIORITY] = PRIORITY_EXPOSURE_TIME
        builder[QC_ISO_EXP] = config.shutterNs
        builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, null)
        builder.set(CaptureRequest.SENSOR_FRAME_DURATION, null)
        if (withIso) {
            // Not part of the documented priority modes (they fix one value), but some drivers take
            // the absolute ISO alongside the exposure time. The first frame's result tells.
            builder[CaptureRequest.SENSOR_SENSITIVITY] = config.iso
            try {
                builder.get(QC_USE_ISO_VALUE)
                builder[QC_USE_ISO_VALUE] = config.iso
            } catch (_: IllegalArgumentException) {
            }
        } else {
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, null)
        }
    }

    private fun applyWhiteBalance(builder: CaptureRequest.Builder) {
        val kelvin = config.kelvin
        if (kelvin == null) {
            builder[CaptureRequest.CONTROL_AWB_MODE] = CaptureRequest.CONTROL_AWB_MODE_AUTO
            builder[CaptureRequest.COLOR_CORRECTION_MODE] = CaptureRequest.COLOR_CORRECTION_MODE_FAST
            return
        }
        val exact = if (capabilities(chars).exactWhiteBalance) solveWhiteBalance(kelvin) else null
        if (exact != null) {
            builder[CaptureRequest.CONTROL_AWB_MODE] = CaptureRequest.CONTROL_AWB_MODE_OFF
            builder[CaptureRequest.COLOR_CORRECTION_MODE] = CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
            val g = exact.gains
            builder[CaptureRequest.COLOR_CORRECTION_GAINS] =
                RggbChannelVector(g[0].toFloat(), g[1].toFloat(), g[1].toFloat(), g[2].toFloat())
            builder[CaptureRequest.COLOR_CORRECTION_TRANSFORM] =
                ColorSpaceTransform(KelvinWhiteBalance.toRationals(exact.transform))
        } else {
            // No calibration data or manual color pipeline: the closest preset, still fixed for every frame.
            builder[CaptureRequest.COLOR_CORRECTION_MODE] = CaptureRequest.COLOR_CORRECTION_MODE_FAST
            builder[CaptureRequest.CONTROL_AWB_MODE] = when (AstroStops.presetFor(kelvin)) {
                AstroWbPreset.INCANDESCENT -> CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
                AstroWbPreset.FLUORESCENT -> CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT
                AstroWbPreset.DAYLIGHT -> CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
                AstroWbPreset.CLOUDY_DAYLIGHT -> CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
            }
        }
    }

    private fun solveWhiteBalance(kelvin: Int): KelvinWhiteBalance.Result? = try {
        fun ColorSpaceTransform.toArray() = DoubleArray(9) { i -> getElement(i % 3, i / 3).toDouble() }
        val k1 = chars[CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1]?.let { KelvinWhiteBalance.illuminantKelvin(it) }
        val cm1 = chars[CameraCharacteristics.SENSOR_COLOR_TRANSFORM1]
        if (k1 == null || cm1 == null) {
            null
        } else {
            val cal1 = KelvinWhiteBalance.Calibration(
                k1, cm1.toArray(),
                chars[CameraCharacteristics.SENSOR_FORWARD_MATRIX1]?.toArray(),
                chars[CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1]?.toArray(),
            )
            val k2 = chars[CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2]?.toInt()?.let { KelvinWhiteBalance.illuminantKelvin(it) }
            val cm2 = chars[CameraCharacteristics.SENSOR_COLOR_TRANSFORM2]
            val cal2 = if (k2 != null && cm2 != null) {
                KelvinWhiteBalance.Calibration(
                    k2, cm2.toArray(),
                    chars[CameraCharacteristics.SENSOR_FORWARD_MATRIX2]?.toArray(),
                    chars[CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2]?.toArray(),
                )
            } else null
            KelvinWhiteBalance.solve(kelvin.toDouble(), cal1, cal2)
        }
    } catch (e: Exception) {
        Log.w(TAG, "Kelvin white balance unavailable", e)
        null
    }

    // ---------------------------------------------------------------------

    private fun captureNext() {
        if (stopping || finished) return
        val s = session ?: return
        val req = request ?: return
        // Storage fell behind (short exposures, slow card): let it catch up first.
        if (pendingSaves.get() >= MAX_PENDING_SAVES) {
            waitingForStorage = true
            onEvent(AstroEvent.Waiting(SystemClock.elapsedRealtime()))
            return
        }
        val frame = Frame(++frameIndex)
        inFlight = frame
        try {
            s.capture(req, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(s: CameraCaptureSession, r: CaptureRequest, timestamp: Long, frameNumber: Long) {
                    if (inFlight === frame) onEvent(AstroEvent.Exposing(frame.index, SystemClock.elapsedRealtime()))
                }

                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    if (inFlight !== frame) return
                    frame.result = result
                    tryComplete(frame)
                }

                override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                    if (inFlight !== frame || stopping) return
                    handler.removeCallbacks(frameTimeout)
                    frame.raw?.close()
                    inFlight = null
                    // An occasional dropped frame (e.g. a buffer hiccup) is retried; a broken camera is not.
                    if (++consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                        fail(IllegalStateException("The camera failed $consecutiveFailures frames in a row (reason ${failure.reason})"))
                    } else {
                        frameIndex--
                        handler.postDelayed(nextFrame, RETRY_DELAY_MS)
                    }
                }
            }, handler)
        } catch (e: Exception) {
            fail(e)
            return
        }
        // Exposure + readout + generous slack for slow HALs.
        handler.postDelayed(frameTimeout, config.shutterNs / 1_000_000L + FRAME_TIMEOUT_SLACK_MS)
    }

    private fun tryComplete(frame: Frame) {
        if (frame.result == null || frame.jpeg == null || (rawReader != null && frame.raw == null)) return
        handler.removeCallbacks(frameTimeout)
        inFlight = null
        consecutiveFailures = 0
        save(frame)
        checkExtendedIso(frame)

        val done = config.frames in 1..frame.index
        if (done) {
            stopping = true
            finishWhenSaved()
            return
        }
        if (config.gapMs > 0) {
            onEvent(AstroEvent.Waiting(SystemClock.elapsedRealtime() + config.gapMs))
            handler.postDelayed(nextFrame, config.gapMs)
        } else {
            captureNext()
        }
    }

    /**
     * First long-exposure frame: if sending the ISO made the camera fall back to a short
     * exposure, drop the ISO for the rest of the session (the exposure matters more).
     */
    private fun checkExtendedIso(frame: Frame) {
        if (!extendedWithIso || frame.index != 1 || !capabilities(chars).isExtended(config.shutterNs)) return
        val got = frame.result?.get(android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
        if (got >= config.shutterNs * 9 / 10) return
        Log.w(TAG, "Long exposure with manual ISO gave $got ns; retrying without the ISO")
        extendedWithIso = false
        val camera = device ?: return
        try {
            request = buildRequest(camera, withIso = false)
        } catch (e: Exception) {
            fail(e)
        }
    }

    private fun save(frame: Frame) {
        val jpeg = frame.jpeg ?: return
        val raw = frame.raw
        val result = frame.result ?: return
        pendingSaves.incrementAndGet()
        saver.execute {
            val name = "${filePrefix}_${String.format(Locale.US, "%04d", frame.index)}"
            val uri = try {
                writeJpeg(name, jpeg)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save $name.jpg", e)
                null
            }
            if (raw != null) {
                try {
                    writeDng(name, raw, result)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to save $name.dng", e)
                } finally {
                    raw.close()
                }
            }
            if (uri != null) saved.incrementAndGet()
            pendingSaves.decrementAndGet()
            val exposureNs = result[android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME]
            val iso = result[android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY]
            Log.i(TAG, "Frame ${frame.index}: requested ${config.shutterNs} ns, got $exposureNs ns at ISO $iso")
            handler.post {
                if (uri != null) onEvent(AstroEvent.Saved(frame.index, uri.toString(), exposureNs, iso))
                else if (!stopping) fail(IllegalStateException("Couldn't save frame ${frame.index}. Is the storage full?"))
                if (waitingForStorage && !stopping) {
                    waitingForStorage = false
                    captureNext()
                }
            }
        }
    }

    private fun newValues(name: String, mime: String): ContentValues = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        put(MediaStore.MediaColumns.MIME_TYPE, mime)
        put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
        put(MediaStore.MediaColumns.DATE_TAKEN, System.currentTimeMillis())
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }

    /** The camera's JPEG as is: full field of view, the HAL's EXIF (ISO, exposure) intact. */
    private fun writeJpeg(name: String, bytes: ByteArray): Uri? {
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, newValues("$name.jpg", "image/jpeg"))
            ?: return null
        return try {
            resolver.openOutputStream(uri, "wt")?.use { it.write(bytes) } ?: throw IllegalStateException("No stream")
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    private fun writeDng(name: String, image: Image, result: TotalCaptureResult) {
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, newValues("$name.dng", "image/x-adobe-dng"))
            ?: return
        try {
            DngCreator(chars, result).use { dng ->
                dng.setOrientation(exifOrientation(rotation))
                location?.let { dng.setLocation(it) }
                resolver.openOutputStream(uri, "wt")?.use { dng.writeImage(it, image) }
                    ?: throw IllegalStateException("No stream")
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    // ---------------------------------------------------------------------

    private fun fail(e: Exception) {
        if (finished) return
        Log.e(TAG, "Astro session failed", e)
        if (error == null && !stopping) error = e
        stopping = true
        handler.removeCallbacks(nextFrame)
        handler.removeCallbacks(frameTimeout)
        inFlight?.raw?.close()
        inFlight = null
        finishWhenSaved()
    }

    /**
     * Closes the camera now (nothing more will be captured) and the readers once the queued
     * saves are written (a DNG still needs its RAW image), then reports [AstroEvent.Finished].
     */
    private fun finishWhenSaved() {
        if (finished) return
        finished = true
        handler.removeCallbacks(nextFrame)
        handler.removeCallbacks(frameTimeout)
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
        device?.close()
        device = null
        saver.execute {
            handler.post {
                jpegReader?.close()
                rawReader?.close()
                jpegReader = null
                rawReader = null
                onEvent(AstroEvent.Finished(saved.get(), folder.takeIf { saved.get() > 0 }, error))
            }
        }
        saver.shutdown()
    }

    /**
     * Synchronous teardown when the camera thread is about to quit (app closing): no more
     * events are delivered. Saves still queued finish on their own thread.
     */
    fun abandon() {
        stopping = true
        finished = true
        handler.removeCallbacks(nextFrame)
        handler.removeCallbacks(frameTimeout)
        try {
            session?.close()
        } catch (_: Exception) {
        }
        device?.close()
        saver.shutdown()
    }

    companion object {
        private const val TAG = "AstroCapture"
        const val FOLDER_ROOT = "DCIM/Astro"
        private val FOLDER_DATE = SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.US)
        private val FILE_DATE = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US)
        private const val MAX_JPEG_PIXELS = 16_000_000L
        private const val READER_IMAGES = 3
        /** Frames read out but not yet on disk before the next exposure waits. */
        private const val MAX_PENDING_SAVES = 2
        private const val MAX_CONSECUTIVE_FAILURES = 3
        private const val RETRY_DELAY_MS = 500L
        private const val FRAME_TIMEOUT_SLACK_MS = 20_000L

        // Qualcomm (CodeAurora) ISO / exposure-time priority vendor tags.
        private val QC_EXPOSURE_RANGE = CameraCharacteristics.Key(
            "org.codeaurora.qcamera3.iso_exp_priority.exposure_time_range", LongArray::class.java
        )
        private val QC_SELECT_PRIORITY = CaptureRequest.Key(
            "org.codeaurora.qcamera3.iso_exp_priority.select_priority", Int::class.javaObjectType
        )
        private val QC_ISO_EXP = CaptureRequest.Key(
            "org.codeaurora.qcamera3.iso_exp_priority.use_iso_exp_priority", Long::class.javaObjectType
        )
        private val QC_USE_ISO_VALUE = CaptureRequest.Key(
            "org.codeaurora.qcamera3.iso_exp_priority.use_iso_value", Int::class.javaObjectType
        )
        private const val PRIORITY_EXPOSURE_TIME = 1

        /** Max of the vendor exposure range, or null when the driver doesn't expose one. */
        private fun vendorMaxExposureNs(chars: CameraCharacteristics): Long? = try {
            chars[QC_EXPOSURE_RANGE]?.takeIf { it.size >= 2 }?.get(1)
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun Size.pixels(): Long = width.toLong() * height

        /** EXIF orientation tag value for a clockwise [rotation] (ExifInterface.ORIENTATION_*). */
        private fun exifOrientation(rotation: Int): Int = when (rotation) {
            90 -> 6
            180 -> 3
            270 -> 8
            else -> 1
        }

        /** What [cameraId]'s characteristics allow (also used for the Astro controls before a session). */
        fun capabilities(chars: CameraCharacteristics): AstroCapabilities {
            val caps = chars[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES] ?: IntArray(0)
            val iso = chars[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE]
            val exposure = chars[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE]
            val manualPost = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in caps &&
                chars[CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES]?.contains(CameraMetadata.CONTROL_AWB_MODE_OFF) == true
            val standardMax = exposure?.upper ?: 1_000_000_000L
            val vendorMax = vendorMaxExposureNs(chars)?.takeIf { it > standardMax }
            val calibrated = chars[CameraCharacteristics.SENSOR_COLOR_TRANSFORM1] != null &&
                chars[CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1] != null
            return AstroCapabilities(
                isoRange = (iso?.lower ?: 100)..(iso?.upper ?: 3200),
                exposureRangeNs = (exposure?.lower ?: 100_000L)..standardMax,
                manualSensor = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps,
                raw = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps,
                exactWhiteBalance = manualPost && calibrated,
                maxFocusDiopters = chars[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f,
                focusCalibrated = chars[CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION] !=
                    CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED,
                extendedExposureMaxNs = vendorMax,
            )
        }
    }
}
