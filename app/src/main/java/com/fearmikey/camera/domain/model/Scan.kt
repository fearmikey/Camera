package com.fearmikey.camera.domain.model

import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** The look of a saved scan. [nativeMode] matches doc::Mode in ScanEngine.hpp (scan::Mode). */
enum class ScanFilter(val label: String, val nativeMode: Int) {
    /** Evenly white paper, true colors, deeper ink: the default "scanned" look. */
    AUTO("Auto", 1),
    GRAYSCALE("Grayscale", 2),
    /** Crisp ink on white, like a photocopy. */
    BLACK_WHITE("B&W", 3),
    /** Flattened only, colors and lighting as photographed. */
    ORIGINAL("Original", 0),
}

/**
 * Document outlines as 8 floats: x,y of the top-left, top-right, bottom-right and bottom-left
 * corners, normalized (0..1) to the image. Pure Kotlin so it is unit tested on the JVM.
 */
object DocumentQuad {
    /** Default outline when nothing was detected: the image with a small margin. */
    val DEFAULT = floatArrayOf(0.08f, 0.08f, 0.92f, 0.08f, 0.92f, 0.92f, 0.08f, 0.92f)

    /**
     * Size of the flattened page for [corners] on a [width] x [height] image: the longer of each
     * pair of opposite edges (so no side loses resolution), shrunk to at most [maxPixels].
     */
    fun pageSize(corners: FloatArray, width: Int, height: Int, maxPixels: Long = Long.MAX_VALUE): Pair<Int, Int> {
        fun len(a: Int, b: Int) = hypot(
            ((corners[2 * a] - corners[2 * b]) * width).toDouble(),
            ((corners[2 * a + 1] - corners[2 * b + 1]) * height).toDouble(),
        )
        val w = maxOf(len(0, 1), len(3, 2))
        val h = maxOf(len(0, 3), len(1, 2))
        if (w * h <= maxPixels) return w.roundToInt().coerceAtLeast(MIN_SIDE) to h.roundToInt().coerceAtLeast(MIN_SIDE)
        // Rounded down so the budget holds.
        val s = sqrt(maxPixels / (w * h))
        return (w * s).toInt().coerceAtLeast(MIN_SIDE) to (h * s).toInt().coerceAtLeast(MIN_SIDE)
    }

    /**
     * The corners still make a usable page outline: convex (every turn the same way) and not
     * collapsed. Used to refuse a corner drag that would fold the page over itself.
     */
    fun isValid(corners: FloatArray, width: Int = 1, height: Int = 1): Boolean {
        var sign = 0
        for (i in 0 until 4) {
            val (ax, ay) = corners[2 * i] * width to corners[2 * i + 1] * height
            val j = (i + 1) % 4
            val k = (i + 2) % 4
            val (bx, by) = corners[2 * j] * width to corners[2 * j + 1] * height
            val (cx, cy) = corners[2 * k] * width to corners[2 * k + 1] * height
            val cross = (bx - ax) * (cy - by) - (by - ay) * (cx - bx)
            if (kotlin.math.abs(cross) < 1e-6f) return false
            val s = if (cross > 0) 1 else -1
            if (sign == 0) sign = s else if (s != sign) return false
        }
        return area(corners, width, height) > MIN_AREA_FRACTION * width * height
    }

    /** Area of the outline (shoelace), in pixels of a [width] x [height] image. */
    fun area(corners: FloatArray, width: Int = 1, height: Int = 1): Float {
        var a = 0f
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            a += corners[2 * i] * width * corners[2 * j + 1] * height - corners[2 * j] * width * corners[2 * i + 1] * height
        }
        return kotlin.math.abs(a) / 2f
    }

    private const val MIN_SIDE = 16
    private const val MIN_AREA_FRACTION = 0.01f
}
