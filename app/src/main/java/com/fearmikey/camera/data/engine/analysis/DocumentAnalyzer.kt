package com.fearmikey.camera.data.engine.analysis

import androidx.camera.core.ImageProxy
import androidx.camera.view.TransformExperimental
import androidx.camera.view.transform.ImageProxyTransformFactory
import androidx.camera.view.transform.OutputTransform
import com.fearmikey.camera.data.engine.processing.DocumentScanner

/**
 * One live Scan-mode update.
 *
 * @param corners The document outline (DocumentQuad layout) normalized to the upright analysis
 *   frame, or null when no document is in view.
 * @param transform Maps the upright analysis frame to sensor space; combine it with
 *   PreviewView.outputTransform in a CoordinateTransform to draw on the preview.
 */
@androidx.annotation.OptIn(TransformExperimental::class)
class DocumentFrame(
    val corners: FloatArray?,
    val transform: OutputTransform?,
    val frameWidth: Int,
    val frameHeight: Int,
) {
    companion object {
        val EMPTY = DocumentFrame(null, null, 0, 0)
    }
}

/**
 * Scan mode's live document outline: runs DocumentScanner.detect on every [FRAME_SKIP]th
 * analysis frame. The outline glides (a small move is averaged with the last one, a big one
 * jumps) and survives a few missed detections, so it doesn't flicker.
 */
@androidx.annotation.OptIn(TransformExperimental::class)
class DocumentAnalyzer(private val onUpdate: (DocumentFrame) -> Unit) {
    private var frameCounter = 0
    private var current: FloatArray? = null
    private var misses = 0
    private var reportedEmpty = false

    private val transformFactory = ImageProxyTransformFactory().apply {
        isUsingCropRect = false // ImageProxy.toBitmap() returns the full buffer
        isUsingRotationDegrees = true // corners are relative to the upright frame
    }
    private var cachedTransform: OutputTransform? = null
    private var cachedKey = 0L

    fun processFrame(image: ImageProxy) {
        if (frameCounter++ % FRAME_SKIP != 0) return
        val bitmap = try {
            image.toUprightBitmap(MAX_SIDE)
        } catch (e: Exception) {
            return
        }
        val found = try {
            DocumentScanner.detect(bitmap)
        } finally {
            bitmap.recycle()
        }
        val previous = current
        current = when {
            found == null -> if (++misses > KEEP_MISSES) null else previous
            previous == null -> found.also { misses = 0 }
            else -> {
                misses = 0
                val moved = (0 until 8).maxOf { kotlin.math.abs(found[it] - previous[it]) }
                if (moved > JUMP) found else FloatArray(8) { previous[it] + (found[it] - previous[it]) * SMOOTHING }
            }
        }
        val corners = current
        if (corners == null && reportedEmpty) return
        reportedEmpty = corners == null

        val rotation = image.imageInfo.rotationDegrees
        val rotated = rotation % 180 != 0
        onUpdate(
            DocumentFrame(
                corners = corners,
                transform = transformFor(image, rotation),
                frameWidth = if (rotated) image.height else image.width,
                frameHeight = if (rotated) image.width else image.height,
            )
        )
    }

    private fun transformFor(image: ImageProxy, rotation: Int): OutputTransform? {
        val key = (image.width.toLong() shl 32) or (image.height.toLong() shl 16) or rotation.toLong()
        if (cachedTransform == null || key != cachedKey) {
            cachedTransform = try {
                transformFactory.getOutputTransform(image)
            } catch (e: Exception) {
                null
            }
            cachedKey = key
        }
        return cachedTransform
    }

    private companion object {
        const val FRAME_SKIP = 2
        const val MAX_SIDE = 640
        /** Missed detections before the outline disappears. */
        const val KEEP_MISSES = 3
        /** A corner moving more than this (fraction of the frame) jumps instead of gliding. */
        const val JUMP = 0.08f
        const val SMOOTHING = 0.5f
    }
}
