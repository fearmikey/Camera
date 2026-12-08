package com.fearmikey.camera.data.engine.processing

import android.graphics.Bitmap
import android.util.Log
import com.fearmikey.camera.domain.model.DocumentQuad
import com.fearmikey.camera.domain.model.ScanFilter

/**
 * Scan mode's image work, on top of the native code (ScanEngine.cpp): finding a
 * document's outline, and flattening it into a page with the chosen look. Safe to call from any
 * background thread; never throws.
 */
object DocumentScanner {
    private const val TAG = "DocumentScanner"

    /** Outline of the document in [bitmap] (DocumentQuad layout), or null if there is none. */
    fun detect(bitmap: Bitmap): FloatArray? = try {
        withArgb(bitmap) { NativeVisionBridge.nativeDetectDocument(it) }
    } catch (e: Throwable) {
        Log.w(TAG, "Detection failed", e)
        null
    }

    /**
     * The page inside [corners] (DocumentQuad layout, normalized to [source]) flattened to a
     * rectangle with [filter]'s look, at most [maxPixels] (previews use fewer). Null on failure.
     */
    fun render(source: Bitmap, corners: FloatArray, filter: ScanFilter, maxPixels: Long = Long.MAX_VALUE): Bitmap? {
        val (w, h) = DocumentQuad.pageSize(corners, source.width, source.height, maxPixels)
        val cornersPx = FloatArray(8) { i -> corners[i] * if (i % 2 == 0) source.width else source.height }
        val out = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "No memory for a ${w}x$h page", e)
            return null
        }
        val ok = try {
            withArgb(source) { NativeVisionBridge.nativeWarpDocument(it, cornersPx, out, filter.nativeMode) }
        } catch (e: Throwable) {
            Log.w(TAG, "Flattening failed", e)
            false
        }
        if (!ok) {
            out.recycle()
            return null
        }
        return out
    }

    /** Runs [block] on an ARGB_8888 version of [bitmap] (the native code needs RGBA). */
    private inline fun <T> withArgb(bitmap: Bitmap, block: (Bitmap) -> T): T {
        if (bitmap.config == Bitmap.Config.ARGB_8888) return block(bitmap)
        val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false)
        try {
            return block(copy)
        } finally {
            copy.recycle()
        }
    }
}
