package com.fearmikey.camera.data.engine.processing

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.fearmikey.camera.BuildConfig
import com.fearmikey.camera.domain.model.BackendProbe
import com.fearmikey.camera.domain.model.BackendState
import com.fearmikey.camera.domain.model.DeviceSpecs
import com.fearmikey.camera.domain.model.ZoomEnhanceBackend
import com.fearmikey.camera.domain.model.ZoomEnhanceBackends
import com.fearmikey.camera.domain.model.ZoomEnhancePlan
import java.nio.ByteBuffer
import java.util.Locale

/**
 * Zoom Enhance: upscales a photo taken far past a lens with Real-ESRGAN general x4v3 (both its
 * weak- and strong-denoise weights in one ONNX file, blended per photo; run with ONNX Runtime
 * in `ZoomEnhanceNet.cpp`). When and how much is decided by
 * [com.fearmikey.camera.domain.model.ZoomEnhance.plan].
 *
 * Where the network runs (CPU, GPU, NNAPI, XNNPACK) is measured on the phone by the
 * first-launch setup ([check]) or else the first enhanced photo, and remembered per Android
 * build and app version ([ZoomEnhanceBackends]).
 *
 * @param loadModel Returns the content of [MODEL_ASSET] in a direct buffer. Called once, by
 *   the first enhanced photo.
 * @param backendStore Where the backend choice is kept; null = always the CPU.
 */
class ZoomEnhancer(
    private val loadModel: () -> ByteBuffer,
    private val backendStore: BackendStore? = null,
) {

    private var modelTried = false
    private var modelLoaded = false
    private var backendState: BackendState? = null
    /** This run's probes (none for a choice remembered from an earlier run). */
    private val probes = mutableMapOf<ZoomEnhanceBackend, BackendProbe>()

    /**
     * The enhanced copy of [source] (ARGB_8888, [outWidth] x [outHeight]: by default the same
     * size; a merged Zoom Enhance burst is upscaled from its grid to the photo's size), or null
     * when it fails.
     */
    @Synchronized
    fun enhance(source: Bitmap, plan: ZoomEnhancePlan, outWidth: Int = source.width, outHeight: Int = source.height): Result? {
        if (!prepare()) return null
        val input = if (source.config == Bitmap.Config.ARGB_8888) source else source.copy(Bitmap.Config.ARGB_8888, false)
        val out = try {
            Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "No memory for the enhanced photo", e)
            if (input !== source) input.recycle()
            return null
        }
        val started = SystemClock.elapsedRealtime()
        val backend = backendState?.chosen ?: ZoomEnhanceBackend.CPU
        // A hardware backend's driver can take the whole app down: mark the run first.
        if (backend != ZoomEnhanceBackend.CPU) saveBackendState(backendState?.copy(pending = backend))
        val ok = NativeVisionBridge.nativeZoomEnhance(input, plan.inputWidth, plan.inputHeight, plan.denoise, out)
        val elapsed = SystemClock.elapsedRealtime() - started
        if (backend != ZoomEnhanceBackend.CPU) afterHardwareRun(backend)
        if (input !== source) input.recycle()
        if (!ok) {
            out.recycle()
            return null
        }
        return Result(out, elapsed)
    }

    class Result(val bitmap: Bitmap, val elapsedMs: Long)

    /** [check]'s answer: where photos will be enhanced and that backend's time for the probe tile. */
    class Check(val backend: ZoomEnhanceBackend, val probeMs: Double)

    /**
     * The first-launch setup's test: loads the model and settles the backend now (as the first
     * enhanced photo otherwise would), then reports the chosen backend's time for the probe
     * tile (DeviceCheck turns it into a verdict). Null when the model cannot be loaded or even
     * the CPU cannot run it. Slow (seconds): call it off the main thread.
     */
    @Synchronized
    fun check(): Check? {
        if (!prepare()) return null
        val chosen = backendState?.chosen ?: ZoomEnhanceBackend.CPU
        var result = probes[chosen]
        if (result == null && chosen != ZoomEnhanceBackend.CPU) {
            // Remembered from an earlier run: time it again, marked like any hardware run.
            saveBackendState(backendState?.copy(pending = chosen))
            result = probe(chosen)
            saveBackendState(backendState?.copy(pending = null))
        }
        if (result == null || !result.ok || result.ms <= 0) {
            // The CPU's time (measured once per run, then reused): what a failing backend falls back to.
            val cpu = probe(ZoomEnhanceBackend.CPU)
            return if (cpu.ok && cpu.ms > 0) Check(ZoomEnhanceBackend.CPU, cpu.ms) else null
        }
        return Check(chosen, result.ms)
    }

    private fun probe(backend: ZoomEnhanceBackend): BackendProbe {
        val r = NativeVisionBridge.nativeZoomEnhanceProbe(backend.id)
        val probe = BackendProbe(backend, r[0] > 0f, r[1].toDouble(), r[2].toDouble(), r[3], r[4])
        probes[backend] = probe
        return probe
    }

    private fun prepare(): Boolean {
        if (modelTried) return modelLoaded
        modelTried = true
        modelLoaded = try {
            NativeVisionBridge.nativeLoadZoomEnhanceModel(loadModel())
        } catch (e: Exception) {
            Log.e(TAG, "Zoom Enhance model unavailable", e)
            false
        }
        if (modelLoaded) selectBackend()
        return modelLoaded
    }

    /** Picks the backend: the saved choice, or probes each candidate once against the CPU. */
    private fun selectBackend() {
        val store = backendStore ?: return
        var state = ZoomEnhanceBackends.resume(ZoomEnhanceBackends.decode(store.load()), store.key)
        val candidates = ZoomEnhanceBackends.toProbe(state)
        if (candidates.isNotEmpty()) {
            val results = mutableListOf<BackendProbe>()
            for (backend in candidates) {
                saveBackendState(state.copy(pending = backend))
                val probe = probe(backend)
                results += probe
                Log.i(TAG, "Probe ${backend.label}: $probe, accepted ${ZoomEnhanceBackends.accepts(probe)}")
            }
            state = state.copy(chosen = ZoomEnhanceBackends.choose(results), pending = null)
        }
        saveBackendState(state)
        val chosen = state.chosen ?: ZoomEnhanceBackend.CPU
        NativeVisionBridge.nativeZoomEnhanceSetBackend(chosen.id)
        Log.i(TAG, "Zoom Enhance runs on ${chosen.label} (excluded: ${state.excluded.joinToString { it.label }})")
    }

    private fun afterHardwareRun(backend: ZoomEnhanceBackend) {
        val state = backendState ?: return
        val run = NativeVisionBridge.nativeZoomEnhanceLastRun()
        if (run.size >= 2 && run[1] != 0) {
            Log.w(TAG, "${backend.label} failed; Zoom Enhance uses the CPU from now on")
            NativeVisionBridge.nativeZoomEnhanceSetBackend(ZoomEnhanceBackend.CPU.id)
            saveBackendState(ZoomEnhanceBackends.failed(state, backend))
        } else {
            saveBackendState(state.copy(pending = null))
        }
    }

    private fun saveBackendState(state: BackendState?) {
        state ?: return
        backendState = state
        backendStore?.save(ZoomEnhanceBackends.encode(state))
    }

    /** Keeps [ZoomEnhanceBackends]' state; [key] identifies the build it was measured on. */
    interface BackendStore {
        val key: String
        fun load(): String?
        /** Must reach storage before returning: it marks a native run that may crash the app. */
        fun save(value: String)
    }

    companion object {
        private const val TAG = "ZoomEnhancer"
        const val MODEL_ASSET = "models/realesr_general_x4v3_dni.onnx"

        /** EXIF user comment of an enhanced photo, so it can be compared with its original. */
        fun captureNote(plan: ZoomEnhancePlan, zoomRatio: Float, elapsedMs: Long): String = String.format(
            Locale.US,
            "Zoom Enhance: Real-ESRGAN general x4v3, %.1fx (%.1fx digital), input %dx%d, denoise %.2f, detail %s, %d ms",
            zoomRatio, plan.digitalZoom, plan.inputWidth, plan.inputHeight, plan.denoise, plan.detail.name, elapsedMs,
        )

        /** The backend choice in the app's preferences, measured again after an OS or app update. */
        fun preferencesStore(context: Context): BackendStore {
            val prefs = context.getSharedPreferences("zoom_enhance", Context.MODE_PRIVATE)
            return object : BackendStore {
                override val key = "${Build.FINGERPRINT}:${BuildConfig.VERSION_CODE}"
                override fun load(): String? = prefs.getString(BACKEND_KEY, null)
                override fun save(value: String) {
                    if (!prefs.edit().putString(BACKEND_KEY, value).commit()) Log.w(TAG, "Backend state not saved")
                }
            }
        }

        private const val BACKEND_KEY = "backend_state"

        /** What [com.fearmikey.camera.domain.model.ZoomEnhance.autoDetail] decides on. */
        fun deviceSpecs(context: Context): DeviceSpecs {
            val activityManager = context.getSystemService(ActivityManager::class.java)
            val memory = ActivityManager.MemoryInfo().also { activityManager?.getMemoryInfo(it) }
            return DeviceSpecs(
                totalRamBytes = memory.totalMem,
                cpuCores = Runtime.getRuntime().availableProcessors(),
                mediaPerformanceClass = Build.VERSION.MEDIA_PERFORMANCE_CLASS,
                isLowRamDevice = activityManager?.isLowRamDevice ?: false,
            )
        }
    }
}
