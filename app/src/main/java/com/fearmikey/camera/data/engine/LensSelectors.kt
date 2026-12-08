package com.fearmikey.camera.data.engine

import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import java.util.concurrent.ConcurrentHashMap

/**
 * CameraX selectors for one specific rear lens outside the default camera (issue #19; adapted
 * from @theogatsios's fork, commit 71d78c2b), so photo and video can shoot with every lens
 * LensCatalog offers, not only CameraSelector.DEFAULT_BACK_CAMERA.
 *
 * Selectors are cached per Camera2 id, so the same lens always gives the same (equal) selector,
 * which CameraXProvider relies on to tell "same camera" from "camera changed". Camera2Provider
 * maps a selector back to its id ([idOf]) so its pipelines (Night, HDR, RAW, time lapse, lens
 * video) open the same lens. Everything that compares against
 * CameraSelector.DEFAULT_FRONT_CAMERA keeps working: these are all back-facing.
 */
object LensSelectors {
    private val byId = ConcurrentHashMap<String, CameraSelector>()
    private val ids = ConcurrentHashMap<CameraSelector, String>()
    private val labelScales = ConcurrentHashMap<String, Float>()

    /**
     * Selector for lens [id]. [labelScale] is its field of view relative to the main lens
     * (0.6 for an ultra wide), so its zoom reads "0.6x" instead of "1x".
     */
    @OptIn(ExperimentalCamera2Interop::class)
    fun forId(id: String, labelScale: Float): CameraSelector {
        labelScales[id] = labelScale
        return byId.getOrPut(id) {
            CameraSelector.Builder()
                .requireLensFacing(CameraSelector.LENS_FACING_BACK)
                .addCameraFilter { infos -> infos.filter { Camera2CameraInfo.from(it).cameraId == id } }
                .build()
                .also { ids[it] = id }
        }
    }

    /** The Camera2 id behind a selector made by [forId]; null for the default selectors. */
    fun idOf(selector: CameraSelector?): String? = selector?.let { ids[it] }

    /** Zoom label scale of a lens selected with [forId]; null for the default selectors. */
    fun labelScaleOf(selector: CameraSelector?): Float? = idOf(selector)?.let { labelScales[it] }
}
