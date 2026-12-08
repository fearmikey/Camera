package com.fearmikey.camera.data.engine.processing

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.Image
import android.util.Log
import com.fearmikey.camera.domain.model.FrameGeometry
import com.fearmikey.camera.domain.model.ZoomBurstPlan

/**
 * Zoom Enhance's burst: streams the YUV_420_888 frames of a burst taken far past a lens into
 * the native multi-frame super-resolution merge (ZoomBurst.cpp), one frame at a time, so only
 * one camera buffer is held. Each frame is reduced to the merge grid as it arrives.
 * Not thread-safe: feed frames and [finish] from one thread at a time.
 *
 * @param plan the burst (grid and crop, sensor orientation).
 * @param photoWidth the saved photo's size before rotation (what Camera2 would save at 12 MP).
 * @param rotationDegrees clockwise turn that makes the frames upright.
 * @param aspect the viewfinder's shape (long/short) the photo is center-cropped to; null = none.
 */
class ZoomBurstMerger(
    val plan: ZoomBurstPlan,
    val photoWidth: Int,
    val photoHeight: Int,
    val rotationDegrees: Int,
    val aspect: Float?,
) {
    private var ptr: Long = NativeVisionBridge.nativeZoomBurstCreate(plan.gridWidth, plan.gridHeight, plan.crop)

    val isValid: Boolean get() = ptr != 0L

    /** Adds [image] to the merge and closes it. False when it was not usable. */
    fun addFrame(image: Image): Boolean {
        image.use {
            if (ptr == 0L || it.format != ImageFormat.YUV_420_888) return false
            val y = it.planes[0]
            val u = it.planes[1]
            val v = it.planes[2]
            return NativeVisionBridge.nativeZoomBurstAddFrame(
                ptr, y.buffer, u.buffer, v.buffer, it.width, it.height, y.rowStride, u.rowStride, u.pixelStride
            )
        }
    }

    /**
     * The merged burst, upright and cropped to the viewfinder: [grid] at the merge's own size
     * (what Zoom Enhance upscales) and [photo] stretched to the photo's size (saved as the
     * photo without AI). Null when no frame arrived or memory ran out. Releases the merge.
     */
    fun finish(): Result? {
        if (ptr == 0L) return null
        val swap = rotationDegrees % 180 != 0
        var grid: Bitmap? = null
        var photo: Bitmap? = null
        try {
            grid = Bitmap.createBitmap(
                if (swap) plan.gridHeight else plan.gridWidth, if (swap) plan.gridWidth else plan.gridHeight, Bitmap.Config.ARGB_8888,
            )
            photo = Bitmap.createBitmap(
                if (swap) photoHeight else photoWidth, if (swap) photoWidth else photoHeight, Bitmap.Config.ARGB_8888,
            )
            val counts = IntArray(3)
            if (!NativeVisionBridge.nativeZoomBurstFinish(ptr, rotationDegrees, grid, photo, counts)) {
                grid.recycle()
                photo.recycle()
                return null
            }
            return Result(cropToView(grid), cropToView(photo), received = counts[0], merged = counts[1])
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "No memory for the merged burst", e)
            grid?.recycle()
            photo?.recycle()
            return null
        } finally {
            release()
        }
    }

    /** Center crop to the viewfinder's shape (the stream was picked with it, so this is small). */
    private fun cropToView(bitmap: Bitmap): Bitmap {
        val shape = aspect ?: return bitmap
        val box = FrameGeometry.centerCrop(bitmap.width, bitmap.height, shape)
        if (box.width == bitmap.width && box.height == bitmap.height) return bitmap
        return Bitmap.createBitmap(bitmap, box.left, box.top, box.width, box.height).also {
            if (it !== bitmap) bitmap.recycle()
        }
    }

    fun release() {
        if (ptr != 0L) {
            NativeVisionBridge.nativeZoomBurstRelease(ptr)
            ptr = 0L
        }
    }

    class Result(val grid: Bitmap, val photo: Bitmap, val received: Int, val merged: Int)

    private companion object {
        const val TAG = "ZoomBurstMerger"
    }
}
