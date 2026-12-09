package com.fearmikey.camera.data.engine

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.util.Log
import com.fearmikey.camera.data.engine.processing.ImageProcessor
import com.fearmikey.camera.data.engine.processing.ZoomEnhancer
import com.fearmikey.camera.domain.model.CameraFacts
import com.fearmikey.camera.domain.model.DeviceCheck
import com.fearmikey.camera.domain.model.DeviceCheckStep
import com.fearmikey.camera.domain.model.DeviceReport
import com.fearmikey.camera.domain.model.HighSpeedConfig
import com.fearmikey.camera.domain.model.SlowMotion
import com.fearmikey.camera.domain.model.ZoomEnhance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The first-launch setup's device check: reads what the rear camera offers and runs Zoom
 * Enhance's network once (which also settles its backend, see [ZoomEnhancer.check]). The
 * verdicts come from [DeviceCheck]. Needs no camera permission and opens no camera.
 */
class DeviceChecker(private val context: Context, private val processor: ImageProcessor) {

    /** Runs the check off the main thread; [onStep] is told what is being checked (any thread). */
    suspend fun run(onStep: (DeviceCheckStep) -> Unit): DeviceReport = withContext(Dispatchers.Default) {
        onStep(DeviceCheckStep.CAMERA)
        val camera = cameraFacts()
        onStep(DeviceCheckStep.ZOOM_ENHANCE)
        val check = try {
            processor.checkZoomEnhance()
        } catch (e: Throwable) { // also a missing native library or no memory: the feature is off
            Log.w(TAG, "Zoom Enhance check failed", e)
            null
        }
        val autoDetail = ZoomEnhance.autoDetail(ZoomEnhancer.deviceSpecs(context))
        val zoomEnhance = DeviceCheck.zoomEnhance(check?.probeMs, check?.backend, autoDetail)
        Log.i(TAG, "Device check: camera $camera, Zoom Enhance $zoomEnhance (probe ${check?.probeMs} ms)")
        DeviceReport(zoomEnhance, camera)
    }

    /**
     * The main rear camera's manual exposure and RAW (the first rear camera, the one CameraX
     * binds by default) and the fastest slow-motion rate of any rear camera, as Camera2Provider
     * looks for one.
     */
    private fun cameraFacts(): CameraFacts? = try {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val rear = manager.cameraIdList.map { manager.getCameraCharacteristics(it) }
            .filter { it[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_BACK }
        rear.firstOrNull()?.let { main ->
            val abilities = main[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES] ?: IntArray(0)
            CameraFacts(
                manualExposure = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in abilities,
                raw = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in abilities,
                slowMotionFps = rear.maxOf { slowMotionFps(it) },
            )
        }
    } catch (e: Exception) {
        Log.w(TAG, "Camera characteristics unreadable", e)
        null
    }

    private fun slowMotionFps(chars: CameraCharacteristics): Int {
        val highSpeed = chars[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES]
            ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO) == true
        val map = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
        if (!highSpeed || map == null) return 0
        val configs = runCatching {
            map.highSpeedVideoSizes.flatMap { size ->
                map.getHighSpeedVideoFpsRangesFor(size)
                    .filter { it.lower == it.upper }
                    .map { HighSpeedConfig(size.width, size.height, it.upper) }
            }
        }.getOrDefault(emptyList())
        return SlowMotion.rates(configs).maxOrNull() ?: 0
    }

    private companion object {
        const val TAG = "DeviceChecker"
    }
}
