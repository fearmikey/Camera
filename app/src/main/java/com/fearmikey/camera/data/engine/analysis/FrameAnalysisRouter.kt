package com.fearmikey.camera.data.engine.analysis

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.fearmikey.camera.data.engine.gesture.GestureAnalyzer

/**
 * CameraX allows one analyzer per ImageAnalysis, so this fans each frame out to
 * the enabled sub-analyzers (palm timer, QR/barcode scanner, Portrait face tracking,
 * Scan-mode document outline) and closes it afterwards.
 */
class FrameAnalysisRouter(
    private val gesture: GestureAnalyzer?,
    private val codes: CodeScanAnalyzer?,
    private val portraitFaces: PortraitFaceAnalyzer? = null,
    private val documents: DocumentAnalyzer? = null,
) : ImageAnalysis.Analyzer {
    override fun analyze(image: ImageProxy) {
        try {
            // Portrait first: it only hands the frame to its own threads, and its live blur
            // should not wait for the slower analyzers.
            portraitFaces?.processFrame(image)
            codes?.processFrame(image)
            documents?.processFrame(image)
            gesture?.processFrame(image)
        } finally {
            image.close()
        }
    }
}

/**
 * ARGB_8888 copy of the frame no larger than [maxSide], upright for the portrait-locked UI and
 * turned a further [extraRotation] degrees clockwise (a multiple of 90: the device rotation,
 * for detectors that need people upright when the phone is held sideways).
 */
fun ImageProxy.toUprightBitmap(maxSide: Int, extraRotation: Int = 0): Bitmap {
    val raw = toBitmap()
    return try {
        raw.uprightCopy(maxSide, imageInfo.rotationDegrees + extraRotation)
    } finally {
        raw.recycle()
    }
}

/**
 * A new ARGB_8888 bitmap (never the receiver, which stays the caller's to recycle): this one
 * scaled down to at most [maxSide] and turned [rotation] degrees clockwise (a multiple of 90).
 * Lets one [ImageProxy.toBitmap] feed several analyzers that each want their own size.
 */
fun Bitmap.uprightCopy(maxSide: Int, rotation: Int): Bitmap {
    val scale = (maxSide.toFloat() / maxOf(width, height)).coerceAtMost(1f)
    val degrees = normalizeDegrees(rotation)
    if (degrees == 0 && scale == 1f) return copy(Bitmap.Config.ARGB_8888, false)
    val m = Matrix().apply {
        postScale(scale, scale)
        postRotate(degrees.toFloat())
    }
    val out = Bitmap.createBitmap(this, 0, 0, width, height, m, true)
    return if (out.config == Bitmap.Config.ARGB_8888) out else out.copy(Bitmap.Config.ARGB_8888, false).also { out.recycle() }
}

fun normalizeDegrees(d: Int) = ((d % 360) + 360) % 360

/** Rotates a normalized rect clockwise by a multiple of 90 degrees within the unit square. */
fun rotateNormalized(r: RectF, degreesCw: Int): RectF = when (normalizeDegrees(degreesCw)) {
    90 -> RectF(1f - r.bottom, r.left, 1f - r.top, r.right)
    180 -> RectF(1f - r.right, 1f - r.bottom, 1f - r.left, 1f - r.top)
    270 -> RectF(r.top, 1f - r.right, r.bottom, 1f - r.left)
    else -> RectF(r)
}
