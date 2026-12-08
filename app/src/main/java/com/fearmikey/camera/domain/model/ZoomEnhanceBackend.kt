package com.fearmikey.camera.domain.model

/**
 * Where Zoom Enhance's network runs (ZoomEnhanceNet.cpp's zoom::Backend; [id] is that enum's
 * value and is persisted: never renumber).
 */
enum class ZoomEnhanceBackend(val id: Int, val label: String) {
    CPU(0, "CPU"),
    XNNPACK(1, "XNNPACK"),
    NNAPI(2, "NNAPI"),
    GPU(3, "GPU");

    companion object {
        fun fromId(id: Int): ZoomEnhanceBackend? = entries.firstOrNull { it.id == id }
    }
}

/** One zoom::probeBackend result: [backend] and the CPU on the same test tile. */
data class BackendProbe(
    val backend: ZoomEnhanceBackend,
    val ok: Boolean,
    val ms: Double,
    val cpuMs: Double,
    val maxDiff: Float,
    val meanDiff: Float,
)

/**
 * What the phone remembers about its backends ([key] = the build and app version it was
 * measured on). [pending] is the backend that was running native code when this was last
 * saved: still set at the next start means that run never returned (the driver crashed the
 * app), so the backend is never tried again on this build.
 */
data class BackendState(
    val key: String,
    val chosen: ZoomEnhanceBackend? = null,
    val pending: ZoomEnhanceBackend? = null,
    val excluded: Set<ZoomEnhanceBackend> = emptySet(),
)

/**
 * Picks Zoom Enhance's backend on the phone itself: the hardware paths in ONNX Runtime's AAR
 * (NNAPI drivers, WebGPU on Vulkan, XNNPACK) differ per phone and can't be measured here, so
 * the first enhanced photo probes each one against the CPU and the fastest that gives the same
 * picture wins. Pure Kotlin so ZoomEnhanceBackendTest runs on the JVM; ZoomEnhancer does the I/O.
 */
object ZoomEnhanceBackends {
    /** Probed in this order (the GPU first: the likeliest big win). The CPU is the baseline. */
    val CANDIDATES = listOf(ZoomEnhanceBackend.GPU, ZoomEnhanceBackend.NNAPI, ZoomEnhanceBackend.XNNPACK)

    /** Same picture: float16 hardware paths differ from the CPU by well under one 8-bit step on average. */
    const val MAX_MEAN_DIFF = 1f / 255f
    /** ...and by no more than a few steps anywhere. */
    const val MAX_DIFF = 12f / 255f
    /** A less-tested path must beat the CPU clearly to be worth it. */
    const val MIN_SPEEDUP = 1.25

    fun accepts(probe: BackendProbe): Boolean =
        probe.backend != ZoomEnhanceBackend.CPU && probe.ok && probe.ms > 0 && probe.cpuMs > 0 &&
            probe.meanDiff.isFinite() && probe.maxDiff.isFinite() &&
            probe.meanDiff <= MAX_MEAN_DIFF && probe.maxDiff <= MAX_DIFF &&
            probe.cpuMs / probe.ms >= MIN_SPEEDUP

    /** The fastest accepted backend, else the CPU. */
    fun choose(probes: List<BackendProbe>): ZoomEnhanceBackend =
        probes.filter(::accepts).minByOrNull { it.ms }?.backend ?: ZoomEnhanceBackend.CPU

    /**
     * The state to work from at start-up: a fresh one when [key] changed (new Android build or
     * app version: probe again), with a backend left [BackendState.pending] excluded and the
     * choice dropped if it was that one.
     */
    fun resume(saved: BackendState?, key: String): BackendState {
        if (saved == null || saved.key != key) return BackendState(key)
        val crashed = saved.pending ?: return saved
        return BackendState(
            key = key,
            chosen = saved.chosen.takeIf { it != crashed },
            pending = null,
            excluded = saved.excluded + crashed,
        )
    }

    /** The backends still to probe (none once a choice is made). */
    fun toProbe(state: BackendState): List<ZoomEnhanceBackend> =
        if (state.chosen != null) emptyList() else CANDIDATES.filter { it !in state.excluded }

    /** After a photo on [state]'s choice fell back to the CPU: use the CPU from now on. */
    fun failed(state: BackendState, backend: ZoomEnhanceBackend): BackendState =
        if (backend == ZoomEnhanceBackend.CPU) state
        else state.copy(chosen = ZoomEnhanceBackend.CPU, pending = null, excluded = state.excluded + backend)

    // "key|chosen|pending|excluded ids" (ids comma-separated, "-" for none); the key is
    // whatever the caller gives (no '|').
    fun encode(state: BackendState): String = listOf(
        state.key.replace('|', '/'),
        state.chosen?.id?.toString() ?: "-",
        state.pending?.id?.toString() ?: "-",
        state.excluded.map { it.id }.sorted().joinToString(",").ifEmpty { "-" },
    ).joinToString("|")

    fun decode(text: String?): BackendState? {
        val parts = text?.split('|') ?: return null
        if (parts.size != 4) return null
        fun backend(s: String) = s.toIntOrNull()?.let { ZoomEnhanceBackend.fromId(it) }
        return BackendState(
            key = parts[0],
            chosen = backend(parts[1]),
            pending = backend(parts[2]),
            excluded = parts[3].split(',').mapNotNull(::backend).toSet(),
        )
    }
}
