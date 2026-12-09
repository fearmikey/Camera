package com.fearmikey.camera.data.engine.processing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.RectF
import android.util.Log
import androidx.camera.core.ImageProxy
import com.fearmikey.camera.domain.model.ZoomEnhancePlan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStreamReader
import java.nio.ByteBuffer

/**
 * An asset's content in native memory (a direct buffer): Portrait's models are too large to pass
 * through the Java heap. Needs the asset stored uncompressed (androidResources.noCompress).
 */
private fun readAssetDirect(context: Context, path: String): ByteBuffer =
    context.assets.openFd(path).use { fd ->
        val buffer = ByteBuffer.allocateDirect(fd.length.toInt())
        fd.createInputStream().use { input ->
            val chunk = ByteArray(1 shl 16)
            while (buffer.hasRemaining()) {
                val n = input.read(chunk, 0, minOf(chunk.size, buffer.remaining()))
                if (n < 0) break
                buffer.put(chunk, 0, n)
            }
        }
        if (buffer.hasRemaining()) throw IOException("Asset $path is truncated")
        buffer
    }

/**
 * Facade over the image processing pipelines:
 *  - GPU pixel binning (GLSL, [GpuImageProcessor])
 *  - Night mode stacking ([NightStacker], OpenCV)
 *  - HDR exposure fusion (OpenCV Mertens)
 *  - Portrait background blur ([PortraitSegmenter]: OpenCV DNN person segmentation or GrabCut,
 *    lens bokeh graded by an ONNX Runtime depth estimate)
 *  - Zoom Enhance ([ZoomEnhancer]: Real-ESRGAN upscaling with ONNX Runtime)
 */
class ImageProcessor(
    private val context: Context,
    private val portraitSegmenter: PortraitSegmenter = PortraitSegmenter(
        loadModel = { readAssetDirect(context, PortraitSegmenter.MODEL_ASSET) },
        loadDepthModel = { readAssetDirect(context, PortraitSegmenter.DEPTH_MODEL_ASSET) },
    ),
    private val gpuProcessor: GpuImageProcessor = GpuImageProcessor(),
    private val zoomEnhancer: ZoomEnhancer = ZoomEnhancer(
        loadModel = { readAssetDirect(context, ZoomEnhancer.MODEL_ASSET) },
        backendStore = ZoomEnhancer.preferencesStore(context),
    ),
) {

    init {
        loadShaders()
    }

    private fun loadShaders() {
        val vertexShader = readAsset("shaders/passthrough.glsl")
        val binningOESShader = readAsset("shaders/pixel_binning.glsl")
        val binning2DShader = readAsset("shaders/pixel_binning_2d.glsl")
        gpuProcessor.loadBinningShader(vertexShader, binningOESShader, binning2DShader)
    }

    private fun readAsset(path: String): String {
        return context.assets.open(path).use { inputStream ->
            InputStreamReader(inputStream).readText()
        }
    }

    /** GPU-based pixel binning for a high-SNR ~12MP output. */
    suspend fun processPixelBinning(imageProxy: ImageProxy): Bitmap? = withContext(Dispatchers.Default) {
        gpuProcessor.performPixelBinning(imageProxy, imageProxy.imageInfo.rotationDegrees)
    }

    fun createNightStacker(width: Int, height: Int, longExposure: Boolean = false): NightStacker =
        NightStacker(width, height, longExposure)

    /**
     * Aligns and fuses an exposure bracket (any order) into a single image using
     * Mertens exposure fusion. Returns null on failure.
     */
    fun fuseHdrFrames(frames: List<Bitmap>): Bitmap? {
        if (frames.size < 2) return frames.firstOrNull()
        val inputs = frames.map {
            if (it.config == Bitmap.Config.ARGB_8888) it else it.copy(Bitmap.Config.ARGB_8888, false)
        }
        val out = Bitmap.createBitmap(inputs[0].width, inputs[0].height, Bitmap.Config.ARGB_8888)
        val ok = NativeVisionBridge.nativeFuseExposures(inputs.toTypedArray(), out)
        inputs.forEachIndexed { i, b -> if (b !== frames[i]) b.recycle() }
        if (!ok) {
            Log.e(TAG, "HDR fusion failed")
            out.recycle()
            return null
        }
        return out
    }

    /** Loads Portrait's segmentation model if it isn't yet (off the main thread). */
    fun preparePortrait() = portraitSegmenter.prepare()

    /** Likewise for the live blur's smaller depth model (its grading; shots load their own). */
    fun preparePortraitDepth() = portraitSegmenter.preparePreviewDepth()

    /** Head boxes (normalized, largest first) of the people Portrait keeps sharp in [bitmap]. */
    fun findPortraitFaces(bitmap: Bitmap): List<RectF> = portraitSegmenter.findFaces(bitmap)

    /**
     * Applies portrait background blur around [faces] (from [findPortraitFaces]) at [strength]
     * (1.0 ~ f/2.8, see PortraitAperture); [focus] is a held tap (normalized in [baseBitmap]),
     * which picks the subject when there is no face. The result's bitmap may be [baseBitmap]
     * itself (modified in place).
     */
    fun processPortrait(
        baseBitmap: Bitmap,
        faces: List<RectF>,
        strength: Float = 1f,
        focus: PointF? = null,
    ): PortraitSegmenter.Result = portraitSegmenter.applyBokeh(baseBitmap, faces, strength, focus)

    /**
     * Zoom Enhance: an upscaled copy of [photo] ([outWidth] x [outHeight], by default the same
     * size) following [plan], or null when it fails. Slow (seconds): call it off the main thread, one photo at a time.
     */
    fun enhanceZoom(
        photo: Bitmap,
        plan: ZoomEnhancePlan,
        outWidth: Int = photo.width,
        outHeight: Int = photo.height,
    ): ZoomEnhancer.Result? = zoomEnhancer.enhance(photo, plan, outWidth, outHeight)

    /** The first-launch setup's Zoom Enhance test ([ZoomEnhancer.check]); slow, off the main thread. */
    fun checkZoomEnhance(): ZoomEnhancer.Check? = zoomEnhancer.check()

    private companion object {
        const val TAG = "ImageProcessor"
    }
}
