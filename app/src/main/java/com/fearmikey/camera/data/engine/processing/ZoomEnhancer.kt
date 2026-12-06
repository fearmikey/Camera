package com.fearmikey.camera.data.engine.processing

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.fearmikey.camera.domain.model.DeviceSpecs
import com.fearmikey.camera.domain.model.ZoomEnhancePlan
import java.nio.ByteBuffer
import java.util.Locale

/**
 * Zoom Enhance: upscales a photo taken far past a lens with Real-ESRGAN general x4v3 (both its
 * weak- and strong-denoise weights in one ONNX file, blended per photo; run with ONNX Runtime
 * in `ZoomEnhanceNet.cpp`). When and how much is decided by
 * [com.fearmikey.camera.domain.model.ZoomEnhance.plan].
 *
 * @param loadModel Returns the content of [MODEL_ASSET] in a direct buffer. Called once, by
 *   the first enhanced photo.
 */
class ZoomEnhancer(private val loadModel: () -> ByteBuffer) {

    private var modelTried = false
    private var modelLoaded = false

    /** The enhanced copy of [source] (same size, ARGB_8888), or null when it fails. */
    @Synchronized
    fun enhance(source: Bitmap, plan: ZoomEnhancePlan): Result? {
        if (!prepare()) return null
        val input = if (source.config == Bitmap.Config.ARGB_8888) source else source.copy(Bitmap.Config.ARGB_8888, false)
        val out = try {
            Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "No memory for the enhanced photo", e)
            if (input !== source) input.recycle()
            return null
        }
        val started = SystemClock.elapsedRealtime()
        val ok = NativeVisionBridge.nativeZoomEnhance(input, plan.inputWidth, plan.inputHeight, plan.denoise, out)
        val elapsed = SystemClock.elapsedRealtime() - started
        if (input !== source) input.recycle()
        if (!ok) {
            out.recycle()
            return null
        }
        return Result(out, elapsed)
    }

    class Result(val bitmap: Bitmap, val elapsedMs: Long)

    private fun prepare(): Boolean {
        if (modelTried) return modelLoaded
        modelTried = true
        modelLoaded = try {
            NativeVisionBridge.nativeLoadZoomEnhanceModel(loadModel())
        } catch (e: Exception) {
            Log.e(TAG, "Zoom Enhance model unavailable", e)
            false
        }
        return modelLoaded
    }

    companion object {
        private const val TAG = "ZoomEnhancer"
        const val MODEL_ASSET = "models/realesr_general_x4v3_dni.onnx"

        /** EXIF user comment of an enhanced photo, so it can be compared with its original. */
        fun captureNote(plan: ZoomEnhancePlan, zoomRatio: Float, elapsedMs: Long): String = String.format(
            Locale.US,
            "Zoom Enhance: Real-ESRGAN general x4v3, %.1fx (%.1fx digital), input %dx%d, denoise %.2f, detail %s, %d ms",
            zoomRatio, plan.digitalZoom, plan.inputWidth, plan.inputHeight, plan.denoise, plan.detail.name, elapsedMs,
        )

        /** What [com.fearmikey.camera.domain.model.ZoomEnhance.autoDetail] decides on. */
        fun deviceSpecs(context: Context): DeviceSpecs {
            val activityManager = context.getSystemService(ActivityManager::class.java)
            val memory = ActivityManager.MemoryInfo().also { activityManager?.getMemoryInfo(it) }
            return DeviceSpecs(
                totalRamBytes = memory.totalMem,
                cpuCores = Runtime.getRuntime().availableProcessors(),
                mediaPerformanceClass = Build.VERSION.MEDIA_PERFORMANCE_CLASS,
                isLowRamDevice = activityManager?.isLowRamDevice ?: false,
            )
        }
    }
}
