package com.fearmikey.camera.domain.model

import kotlin.math.roundToInt

/**
 * Exact manual white balance for Camera2 from the sensor's own color calibration (the same
 * data a DNG carries), so "4000 K" means 4000 K on every phone instead of the nearest AWB preset.
 *
 * For a color temperature T it computes
 *  - [Result.gains]: per-channel gains (R, G, B; G = 1) that turn a T-colored light neutral,
 *    for COLOR_CORRECTION_GAINS, and
 *  - [Result.transform]: the 3x3 matrix (row-major) from white-balanced camera RGB to linear
 *    sRGB, for COLOR_CORRECTION_TRANSFORM.
 *
 * Follows the DNG specification (chapter 6, without the analog-balance and Hue/Sat parts):
 * the color and forward matrices are interpolated in inverse temperature between the two
 * reference illuminants. Pure Kotlin so it is unit tested on the JVM.
 */
object KelvinWhiteBalance {

    /** One reference illuminant's calibration (row-major 3x3 matrices). */
    class Calibration(
        /** Temperature of the reference illuminant, Kelvin. */
        val kelvin: Double,
        /** SENSOR_COLOR_TRANSFORM: XYZ -> reference camera space. */
        val colorMatrix: DoubleArray,
        /** SENSOR_FORWARD_MATRIX: white-balanced reference camera -> XYZ (D50); null if absent. */
        val forwardMatrix: DoubleArray?,
        /** SENSOR_CALIBRATION_TRANSFORM: reference -> this unit's camera space; null = identity. */
        val calibration: DoubleArray?,
    )

    class Result(val gains: DoubleArray, val transform: DoubleArray)

    /**
     * Gains and transform for [kelvin], or null when the calibration is unusable (singular
     * matrices, non-positive channel response).
     */
    fun solve(kelvin: Double, cal1: Calibration, cal2: Calibration?): Result? {
        val (xyzWhite, w1) = run {
            val (x, y) = chromaticity(kelvin)
            xyToXyz(x, y) to (if (cal2 == null) 1.0 else weight1(kelvin, cal1.kelvin, cal2.kelvin))
        }
        fun mix(a: DoubleArray?, b: DoubleArray?): DoubleArray? = when {
            a == null && b == null -> null
            b == null || cal2 == null -> a
            a == null -> b
            else -> DoubleArray(9) { w1 * a[it] + (1 - w1) * b[it] }
        }
        val cm = mix(cal1.colorMatrix, cal2?.colorMatrix) ?: return null
        val cc = mix(cal1.calibration, cal2?.calibration) ?: IDENTITY
        val fm = mix(cal1.forwardMatrix, cal2?.forwardMatrix)

        // Camera response to the white light: CC * CM * XYZ(T).
        val ccCm = mul(cc, cm)
        val neutral = mulVec(ccCm, xyzWhite)
        if (neutral.any { it <= 1e-9 }) return null
        // Gains bring the neutral to (1,1,1) * scale; normalize so green is 1 (Camera2 convention).
        val raw = DoubleArray(3) { 1.0 / neutral[it] }
        val gains = DoubleArray(3) { raw[it] / raw[1] }
        val gainsInv = diag(DoubleArray(3) { 1.0 / gains[it] })

        val transform = if (fm != null) {
            // XYZ_D50 = FM * D * inv(CC) * cameraRGB, D = invertDiagonal(inv(CC) * neutral).
            val ccInv = inv(cc) ?: return null
            val refNeutral = mulVec(ccInv, neutral)
            if (refNeutral.any { it <= 1e-9 }) return null
            val d = diag(DoubleArray(3) { 1.0 / refNeutral[it] })
            mul(mul(mul(mul(XYZ_D50_TO_SRGB, fm), d), ccInv), gainsInv)
        } else {
            // No forward matrix: invert the color matrix and adapt T's white to D65 (Bradford).
            val camToXyz = inv(ccCm) ?: return null
            mul(mul(mul(XYZ_D65_TO_SRGB, bradford(xyzWhite, D65)), camToXyz), gainsInv)
        }
        if (transform.any { it.isNaN() || it.isInfinite() }) return null
        return Result(gains, transform)
    }

    /**
     * CIE xy of a light at [kelvin]: the Planckian locus below 4000 K (incandescent, sodium),
     * the CIE daylight locus above (what "5500 K" means on cameras). Kim et al. and CIE fits.
     */
    fun chromaticity(kelvin: Double): Pair<Double, Double> {
        val t = kelvin.coerceIn(1667.0, 25000.0)
        if (t < 4000.0) {
            val x = -0.2661239e9 / (t * t * t) - 0.2343589e6 / (t * t) + 0.8776956e3 / t + 0.179910
            val y = if (t < 2222.0) {
                -1.1063814 * x * x * x - 1.34811020 * x * x + 2.18555832 * x - 0.20219683
            } else {
                -0.9549476 * x * x * x - 1.37418593 * x * x + 2.09137015 * x - 0.16748867
            }
            return x to y
        }
        val x = if (t <= 7000.0) {
            -4.6070e9 / (t * t * t) + 2.9678e6 / (t * t) + 0.09911e3 / t + 0.244063
        } else {
            -2.0064e9 / (t * t * t) + 1.9018e6 / (t * t) + 0.24748e3 / t + 0.237040
        }
        return x to (-3.0 * x * x + 2.870 * x - 0.275)
    }

    /** Weight of the first illuminant's matrices (DNG: linear in 1/T, clamped). */
    fun weight1(kelvin: Double, k1: Double, k2: Double): Double {
        if (k1 == k2) return 1.0
        val inv = 1.0 / kelvin
        val w = (inv - 1.0 / k2) / (1.0 / k1 - 1.0 / k2)
        return w.coerceIn(0.0, 1.0)
    }

    /**
     * Temperature of an EXIF LightSource code (SENSOR_REFERENCE_ILLUMINANT1/2), or null for
     * codes without a defined temperature.
     */
    fun illuminantKelvin(code: Int): Double? = when (code) {
        1, 4, 9 -> 5500.0          // daylight, flash, fine weather
        2, 14 -> 4150.0            // fluorescent, cool white fluorescent
        3 -> 2850.0                // tungsten
        10 -> 6500.0               // cloudy
        11 -> 7500.0               // shade
        12 -> 6430.0               // daylight fluorescent
        13 -> 5000.0               // day white fluorescent
        15 -> 3450.0               // white fluorescent
        17 -> 2856.0               // standard A
        18 -> 4874.0               // standard B
        19 -> 6774.0               // standard C
        20 -> 5503.0               // D55
        21 -> 6504.0               // D65
        22 -> 7504.0               // D75
        23 -> 5003.0               // D50
        24 -> 3200.0               // ISO studio tungsten
        else -> null
    }

    /** Denominator of the rationals in [toRationals] (4 decimal places). */
    const val RATIONAL_DENOMINATOR = 10_000

    /**
     * A row-major 3x3 matrix as the 18 ints (numerator, denominator pairs) that
     * android.hardware.camera2.params.ColorSpaceTransform takes.
     */
    fun toRationals(m: DoubleArray): IntArray = IntArray(18) { i ->
        if (i % 2 == 0) (m[i / 2] * RATIONAL_DENOMINATOR).roundToInt() else RATIONAL_DENOMINATOR
    }

    // --- 3x3 helpers (row-major DoubleArray(9)) -------------------------------------------

    val IDENTITY = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)

    private val D65 = doubleArrayOf(0.95047, 1.0, 1.08883)

    private val XYZ_D65_TO_SRGB = doubleArrayOf(
        3.2404542, -1.5371385, -0.4985314,
        -0.9692660, 1.8760108, 0.0415560,
        0.0556434, -0.2040259, 1.0572252,
    )

    /** XYZ (D50) -> linear sRGB with Bradford adaptation to D65 built in (Lindbloom). */
    private val XYZ_D50_TO_SRGB = doubleArrayOf(
        3.1338561, -1.6168667, -0.4906146,
        -0.9787684, 1.9161415, 0.0334540,
        0.0719453, -0.2289914, 1.4052427,
    )

    private val BRADFORD = doubleArrayOf(
        0.8951, 0.2664, -0.1614,
        -0.7502, 1.7135, 0.0367,
        0.0389, -0.0685, 1.0296,
    )

    fun xyToXyz(x: Double, y: Double): DoubleArray = doubleArrayOf(x / y, 1.0, (1 - x - y) / y)

    private fun bradford(srcWhite: DoubleArray, dstWhite: DoubleArray): DoubleArray {
        val s = mulVec(BRADFORD, srcWhite)
        val d = mulVec(BRADFORD, dstWhite)
        val scale = diag(DoubleArray(3) { d[it] / s[it] })
        return mul(mul(inv(BRADFORD)!!, scale), BRADFORD)
    }

    fun mul(a: DoubleArray, b: DoubleArray): DoubleArray = DoubleArray(9) { i ->
        val r = i / 3
        val c = i % 3
        a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c]
    }

    fun mulVec(a: DoubleArray, v: DoubleArray): DoubleArray = DoubleArray(3) { r ->
        a[r * 3] * v[0] + a[r * 3 + 1] * v[1] + a[r * 3 + 2] * v[2]
    }

    fun diag(v: DoubleArray): DoubleArray = doubleArrayOf(v[0], 0.0, 0.0, 0.0, v[1], 0.0, 0.0, 0.0, v[2])

    fun inv(m: DoubleArray): DoubleArray? {
        val det = m[0] * (m[4] * m[8] - m[5] * m[7]) -
            m[1] * (m[3] * m[8] - m[5] * m[6]) +
            m[2] * (m[3] * m[7] - m[4] * m[6])
        if (kotlin.math.abs(det) < 1e-12) return null
        val d = 1.0 / det
        return doubleArrayOf(
            (m[4] * m[8] - m[5] * m[7]) * d, (m[2] * m[7] - m[1] * m[8]) * d, (m[1] * m[5] - m[2] * m[4]) * d,
            (m[5] * m[6] - m[3] * m[8]) * d, (m[0] * m[8] - m[2] * m[6]) * d, (m[2] * m[3] - m[0] * m[5]) * d,
            (m[3] * m[7] - m[4] * m[6]) * d, (m[1] * m[6] - m[0] * m[7]) * d, (m[0] * m[4] - m[1] * m[3]) * d,
        )
    }
}
