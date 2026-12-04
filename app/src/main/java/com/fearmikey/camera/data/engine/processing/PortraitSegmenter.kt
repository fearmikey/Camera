package com.fearmikey.camera.data.engine.processing

import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.RectF
import android.util.Log
import java.nio.ByteBuffer
import java.util.Locale

/**
 * Portrait background blur. Two networks: a person segmentation (PP-HumanSeg, OpenCV's DNN
 * module) finds the people, confirmed by the framework face detector, and a depth estimation
 * (Depth Anything V2 Small, ONNX Runtime) grades the blur by distance,
 * so things at the subject's distance stay sharp and far things get the full blur. Without a
 * face (a pet, a thing, a person seen from behind) the depth also says what the subject is:
 * whatever is at the distance in focus, merged with the segmentation's guess when the two
 * mark much the same area. Where neither applies (no usable model) the faces seed an OpenCV
 * GrabCut segmentation instead; without usable depth the blur is uniform. A guided filter
 * snaps the matte to real edges, and the blur is a lens-style disc with highlight bloom and
 * matched grain. See `PortraitSegNet.cpp`, `PortraitDepthNet.cpp` and `PortraitEngine.cpp`.
 *
 * @param loadModel Returns the content of the [MODEL_ASSET] file in a direct buffer. Called
 *   once, before the first live-blur frame or shot.
 * @param loadDepthModel Likewise for [DEPTH_MODEL_ASSET]. Called once, by the first shot or the
 *   viewfinder's first depth run, whichever comes first.
 */
class PortraitSegmenter(
    private val loadModel: () -> ByteBuffer,
    private val loadDepthModel: () -> ByteBuffer,
) {

    /** How the subject mask of a shot was made; [tag] goes into the capture note. */
    enum class Segmentation(val tag: String) {
        /** The person segmentation, confirmed by a face. */
        NETWORK("net"),

        /** No face: the person segmentation's guess merged with what is at the distance in focus. */
        NETWORK_DEPTH("netdepth"),

        /** No face: what is at the distance in focus alone (the segmentation's guess did not fit it). */
        DEPTH("depth"),
        GRABCUT("grabcut"),
        FAILED("none")
    }

    /**
     * [bitmap] is the blurred photo (the unmodified one when [segmentation] is FAILED);
     * [graded] tells whether the blur follows the estimated depth or is uniform.
     */
    class Result(val bitmap: Bitmap, val segmentation: Segmentation, val graded: Boolean)

    private var modelTried = false
    private var depthModelTried = false

    /** Head boxes (normalized, largest first) of the people [applyBokeh] will keep sharp. */
    fun findFaces(source: Bitmap): List<RectF> = FaceLocator.findFaces(source)

    /**
     * Blurs the background of [source] (in place, or in an ARGB_8888 copy of it) around the
     * people in it; [faces] (from [findFaces]) confirm the network's result and seed the
     * GrabCut fallback (none = the subject is found by distance, see [Segmentation]; a
     * centered one is assumed if that is not possible either). [strength] is 1.0 at
     * f/2.8 (see PortraitAperture.blurStrength). [focus] (normalized in [source]) is a held
     * tap: without a face the subject is what is at that spot's distance instead of the
     * middle of the frame's. The image is left unmodified if processing fails.
     */
    fun applyBokeh(source: Bitmap, faces: List<RectF>, strength: Float = 1f, focus: PointF? = null): Result {
        prepare()
        prepareDepth()
        val working = if (source.config == Bitmap.Config.ARGB_8888 && source.isMutable) {
            source
        } else {
            source.copy(Bitmap.Config.ARGB_8888, true)
        }
        val boxes = FloatArray(faces.size * 4)
        faces.forEachIndexed { i, f ->
            boxes[i * 4] = f.left
            boxes[i * 4 + 1] = f.top
            boxes[i * 4 + 2] = f.right
            boxes[i * 4 + 3] = f.bottom
        }
        val flags = NativeVisionBridge.nativePortraitBokeh(
            working, boxes, strength, focus?.x ?: Float.NaN, focus?.y ?: Float.NaN
        )
        val segmentation = when {
            flags == 0 -> Segmentation.FAILED
            flags and FLAG_DEPTH != 0 ->
                if (flags and FLAG_NETWORK != 0) Segmentation.NETWORK_DEPTH else Segmentation.DEPTH
            flags and FLAG_NETWORK != 0 -> Segmentation.NETWORK
            else -> Segmentation.GRABCUT
        }
        if (segmentation == Segmentation.FAILED) Log.w(TAG, "Portrait segmentation failed; saving original image")
        return Result(working, segmentation, graded = flags and FLAG_GRADED != 0)
    }

    /**
     * Hands the segmentation model to native code once (a few MB to read and parse: not on the
     * main thread). Without it every shot uses GrabCut and there is no live blur. Also called by
     * the viewfinder analysis before its first frame.
     */
    @Synchronized
    fun prepare() {
        if (modelTried) return
        modelTried = true
        val loaded = try {
            NativeVisionBridge.nativeLoadPortraitModel(loadModel())
        } catch (e: Exception) {
            Log.w(TAG, "Cannot read the Portrait segmentation model: ${e.message}")
            false
        }
        if (!loaded) Log.w(TAG, "Portrait segmentation model unavailable; using GrabCut")
    }

    /**
     * Hands the depth model (99 MB) to native code once, as both the photo's and the viewfinder's
     * session (not on the main thread): with the first shot, or first the viewfinder's graded
     * live blur ([preparePreviewDepth]).
     */
    @Synchronized
    fun prepareDepth() {
        if (depthModelTried) return
        depthModelTried = true
        val loaded = try {
            NativeVisionBridge.nativeLoadPortraitDepthModel(loadDepthModel())
        } catch (e: Throwable) { // also OutOfMemoryError: the blur is then uniform
            Log.w(TAG, "Cannot read the Portrait depth model: ${e.message}")
            false
        }
        if (!loaded) Log.w(TAG, "Portrait depth model unavailable; the blur will be uniform")
    }

    /** The viewfinder's graded live blur uses the same model ([prepareDepth]). */
    fun preparePreviewDepth() = prepareDepth()

    companion object {
        private const val TAG = "PortraitSegmenter"
        private const val FLAG_NETWORK = 2
        private const val FLAG_GRADED = 4
        private const val FLAG_DEPTH = 8

        /** PP-HumanSeg from the OpenCV Zoo (Apache-2.0), under app/src/main/assets. */
        const val MODEL_ASSET = "models/human_segmentation_pphumanseg_2023mar.onnx"

        /**
         * Depth Anything V2 Small (Apache-2.0), the upstream ONNX file unchanged, under
         * app/src/main/assets. Run at 518 x 518 for photos and 266 x 266 for the viewfinder.
         */
        const val DEPTH_MODEL_ASSET = "models/depth_anything_v2_small.onnx"

        /**
         * What a Portrait shot was made from, stored in the photo's EXIF user comment:
         * `portrait:v1;strength=1.000;faces=l,t,r,b|l,t,r,b` (normalized head boxes, empty when
         * no face was found), `;focus=x,y` when a tap was held (normalized), plus `;seg=` (how
         * the mask was made), `;blur=` (graded by depth
         * or uniform), `;ms=` (processing time) and `;live=` ([liveBlurTiming]: the viewfinder's
         * live blur before the shot, PortraitFaceAnalyzer.timingNote) on the blurred photo.
         * With it the kept original can be re-run through the same pipeline off the device
         * (tools/portrait-harness reads it), and a result shows which faces it was built on.
         */
        fun captureNote(
            faces: List<RectF>,
            strength: Float,
            elapsedMs: Long? = null,
            result: Result? = null,
            liveBlurTiming: String? = null,
            focus: PointF? = null,
        ): String {
            val boxes = faces.joinToString("|") { f ->
                String.format(Locale.US, "%.4f,%.4f,%.4f,%.4f", f.left, f.top, f.right, f.bottom)
            }
            val note = StringBuilder(String.format(Locale.US, "portrait:v1;strength=%.3f;faces=%s", strength, boxes))
            if (focus != null) note.append(String.format(Locale.US, ";focus=%.4f,%.4f", focus.x, focus.y))
            if (result != null) {
                note.append(";seg=").append(result.segmentation.tag)
                note.append(";blur=").append(if (result.graded) "graded" else "uniform")
            }
            if (elapsedMs != null) note.append(";ms=").append(elapsedMs)
            if (liveBlurTiming != null) note.append(";live=").append(liveBlurTiming)
            return note.toString()
        }
    }
}
