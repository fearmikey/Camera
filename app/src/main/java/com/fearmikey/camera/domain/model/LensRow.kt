package com.fearmikey.camera.domain.model

import androidx.compose.runtime.Immutable
import kotlin.math.abs
import kotlin.math.ln

/**
 * A rear lens that photo and video can switch to although the default back camera can't reach
 * it by zooming: a separate camera id in CameraManager.cameraIdList (some Xiaomi, Redmi, Poco,
 * Motorola and older Samsung phones list their ultra wide or telephoto that way, outside the
 * logical multi-camera the default camera is). [zoom] is its field of view relative to the main
 * lens (0.6 = ultra wide, 3.2 = telephoto), from focal length and sensor size.
 */
@Immutable
data class RearLens(
    val id: String,
    val zoom: Float,
    val megapixels: Float,
) {
    init {
        require(zoom > 0f) { "zoom must be positive" }
    }
}

/**
 * Lens switching (issue #19): which rear lenses get their own button, and the combined
 * lens/zoom row (extra lenses + the main camera's zoom presets). Pure Kotlin so LensRowTest runs
 * on the JVM; the camera characteristics are read in data/engine/LensCatalog.kt.
 */
object LensRow {
    /** One camera id as LensCatalog reads it from its CameraCharacteristics. */
    data class LensInfo(
        val id: String,
        /** In CameraManager.cameraIdList: CameraX (photo, video, preview) can open it. */
        val listed: Boolean,
        /** REQUEST_AVAILABLE_CAPABILITIES has BACKWARD_COMPATIBLE (a normal color camera). */
        val backwardCompatible: Boolean,
        /** REQUEST_AVAILABLE_CAPABILITIES has LOGICAL_MULTI_CAMERA. */
        val logicalMultiCamera: Boolean,
        /** Physical camera ids behind a logical multi-camera (empty otherwise). */
        val physicalIds: Set<String> = emptySet(),
        /** 35 mm-equivalent focal length (diagonal), null without focal length / sensor size. */
        val equivalentFocal: Float?,
        /** Largest JPEG output in megapixels. */
        val megapixels: Float,
        /** LENS_INFO_MINIMUM_FOCUS_DISTANCE == 0. */
        val fixedFocus: Boolean,
    )

    /** Same field of view within this fraction: one lens. */
    private const val SAME_VIEW = 0.07f

    /** Fixed-focus lenses under this many megapixels are macro or depth helpers: no button. */
    private const val HELPER_MAX_MEGAPIXELS = 5f

    /**
     * Rear lenses to offer besides the default camera [main] (all facing the same way).
     * [physical] are the characteristics of [main]'s physical cameras (for a logical
     * multi-camera; ids that are listed too may appear in both lists), [mainMinZoom] its lowest
     * zoom ratio (CONTROL_ZOOM_RATIO_RANGE). A lens gets a button when CameraX can open it, it is
     * an ordinary color camera of its own (not another logical camera, not a fixed-focus macro or
     * depth helper), and the default camera can't already reach that view by zooming (it is one
     * of the default camera's physical lenses, or has the same view as one, within its zoom
     * range). Lenses with the same view are offered once (the higher resolution). Sorted by
     * [RearLens.zoom]. Empty on phones where every lens is reachable through the default camera
     * (Pixel, current Samsung): their zoom row stays as it was.
     */
    fun extraLenses(
        main: LensInfo,
        candidates: List<LensInfo>,
        physical: List<LensInfo>,
        mainMinZoom: Float,
    ): List<RearLens> {
        val mainEq = main.equivalentFocal ?: return emptyList()
        val reachableViews = physical.mapNotNull { p -> p.equivalentFocal?.let { it / mainEq } }
            .filter { it >= mainMinZoom * (1f - SAME_VIEW) }
        val offered = candidates.mapNotNull { c ->
            if (c.id == main.id || !c.listed || !c.backwardCompatible || c.logicalMultiCamera) return@mapNotNull null
            val eq = c.equivalentFocal ?: return@mapNotNull null
            if (c.fixedFocus && c.megapixels < HELPER_MAX_MEGAPIXELS) return@mapNotNull null
            val zoom = eq / mainEq
            val behindMain = c.id in main.physicalIds && zoom >= mainMinZoom * (1f - SAME_VIEW)
            val sameAsReachable = reachableViews.any { sameView(it, zoom) }
            if (behindMain || sameAsReachable || sameView(zoom, 1f)) return@mapNotNull null
            RearLens(c.id, zoom, c.megapixels)
        }
        val unique = mutableListOf<RearLens>()
        offered.sortedByDescending { it.megapixels }.forEach { lens ->
            if (unique.none { sameView(it.zoom, lens.zoom) }) unique += lens
        }
        return unique.sortedBy { it.zoom }
    }

    private fun sameView(a: Float, b: Float): Boolean = abs(a - b) / maxOf(a, b) < SAME_VIEW

    /**
     * One button of the lens/zoom row: [lensId] null = the default camera at zoom [ratio], else
     * that extra lens at [ratio] (its full view, 1x of that camera). [label] is the field of view
     * relative to the main lens (what the button reads, "0.6", "1", "2").
     */
    @Immutable
    data class Entry(val lensId: String?, val ratio: Float, val label: Float)

    /**
     * The row: one button per extra lens plus the default camera's [mainPresets] (zoom ratios,
     * shown times [mainLabelScale]: ZoomPolicy.rearPresets, so they end at twice the default
     * camera's longest lens, [mainLongestLens]), sorted by field of view. A main preset with the
     * same view as an extra lens gives way to it (the lens is sharper than a crop). When an extra
     * telephoto is the phone's longest lens, the row ends at twice that lens instead (a second
     * button for it, at 2x of that camera), and the default camera's presets past it (deeper
     * crops of a shorter lens) are left out.
     */
    fun entries(
        extras: List<RearLens>,
        mainPresets: List<Float>,
        mainLabelScale: Float,
        mainLongestLens: Float,
    ): List<Entry> {
        val lensEntries = extras.map { Entry(it.id, 1f, it.zoom) }
        val longest = extras.maxByOrNull { it.zoom }?.takeIf {
            it.zoom >= ZoomPolicy.MIN_TELEPHOTO && it.zoom > mainLongestLens * mainLabelScale * (1f - SAME_VIEW)
        }
        val top = longest?.let { Entry(it.id, ZoomPolicy.TOP_PRESET_PER_LENS, it.zoom * ZoomPolicy.TOP_PRESET_PER_LENS) }
        val presetEntries = mainPresets.map { Entry(null, it, it * mainLabelScale) }
            .filter { p -> lensEntries.none { sameView(it.label, p.label) } }
            .filter { p -> longest == null || p.label <= longest.zoom }
        return (lensEntries + presetEntries + listOfNotNull(top)).sortedBy { it.label }
    }

    /**
     * Index of the highlighted button, or -1: among the open camera's buttons (an extra lens has
     * one, or two when the row ends at twice that lens) the one being glided to ([targetRatio])
     * or else the largest at or below [currentRatio] (the lowest one below all of them).
     */
    fun highlightedIndex(entries: List<Entry>, activeLensId: String?, currentRatio: Float, targetRatio: Float?): Int {
        val own = entries.withIndex().filter { it.value.lensId == activeLensId }
        if (own.isEmpty()) return -1
        if (targetRatio != null && targetRatio > 0f) {
            return own.minBy { abs(ln(it.value.ratio / targetRatio)) }.index
        }
        return (own.lastOrNull { it.value.ratio <= currentRatio + 0.05f } ?: own.first()).index
    }

    /** What the highlighted [entry] reads while the camera is at [currentRatio] ("2.7" between presets). */
    fun liveLabel(entry: Entry, currentRatio: Float): Float =
        if (entry.ratio > 0f) entry.label * currentRatio / entry.ratio else entry.label
}
