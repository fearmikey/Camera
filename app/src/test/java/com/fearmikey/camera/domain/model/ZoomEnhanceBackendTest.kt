package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomEnhanceBackendTest {

    private fun probe(backend: ZoomEnhanceBackend, ms: Double, cpuMs: Double = 1000.0, maxDiff: Float = 0.004f,
                      meanDiff: Float = 0.0005f, ok: Boolean = true) =
        BackendProbe(backend, ok, ms, cpuMs, maxDiff, meanDiff)

    @Test
    fun picksTheFastestBackendThatMatchesTheCpu() {
        val probes = listOf(
            probe(ZoomEnhanceBackend.GPU, 300.0),
            probe(ZoomEnhanceBackend.NNAPI, 200.0, meanDiff = 0.02f),  // faster but a different picture
            probe(ZoomEnhanceBackend.XNNPACK, 700.0),
        )
        assertEquals(ZoomEnhanceBackend.GPU, ZoomEnhanceBackends.choose(probes))
    }

    @Test
    fun staysOnTheCpuUnlessClearlyFaster() {
        assertEquals(ZoomEnhanceBackend.CPU, ZoomEnhanceBackends.choose(listOf(probe(ZoomEnhanceBackend.GPU, 900.0))))
        assertEquals(ZoomEnhanceBackend.CPU, ZoomEnhanceBackends.choose(listOf(probe(ZoomEnhanceBackend.GPU, 100.0, ok = false))))
        assertEquals(ZoomEnhanceBackend.CPU, ZoomEnhanceBackends.choose(listOf(probe(ZoomEnhanceBackend.GPU, 100.0, maxDiff = 0.2f))))
        assertEquals(ZoomEnhanceBackend.CPU, ZoomEnhanceBackends.choose(listOf(probe(ZoomEnhanceBackend.GPU, 100.0, meanDiff = Float.NaN))))
        assertEquals(ZoomEnhanceBackend.CPU, ZoomEnhanceBackends.choose(emptyList()))
        assertTrue(ZoomEnhanceBackends.accepts(probe(ZoomEnhanceBackend.NNAPI, 790.0)))
    }

    @Test
    fun newBuildProbesAgain() {
        val saved = BackendState("build-1", chosen = ZoomEnhanceBackend.GPU, excluded = setOf(ZoomEnhanceBackend.NNAPI))
        assertEquals(saved, ZoomEnhanceBackends.resume(saved, "build-1"))
        val fresh = ZoomEnhanceBackends.resume(saved, "build-2")
        assertNull(fresh.chosen)
        assertEquals(ZoomEnhanceBackends.CANDIDATES, ZoomEnhanceBackends.toProbe(fresh))
        assertTrue(ZoomEnhanceBackends.toProbe(saved).isEmpty())
    }

    @Test
    fun backendThatCrashedIsNeverTriedAgain() {
        // Probing the GPU never returned.
        val probing = BackendState("b", pending = ZoomEnhanceBackend.GPU)
        val resumed = ZoomEnhanceBackends.resume(probing, "b")
        assertNull(resumed.pending)
        assertEquals(listOf(ZoomEnhanceBackend.NNAPI, ZoomEnhanceBackend.XNNPACK), ZoomEnhanceBackends.toProbe(resumed))
        // A photo on the chosen NNAPI never returned: back to probing what is left.
        val running = BackendState("b", chosen = ZoomEnhanceBackend.NNAPI, pending = ZoomEnhanceBackend.NNAPI,
            excluded = setOf(ZoomEnhanceBackend.GPU))
        val after = ZoomEnhanceBackends.resume(running, "b")
        assertNull(after.chosen)
        assertEquals(listOf(ZoomEnhanceBackend.XNNPACK), ZoomEnhanceBackends.toProbe(after))
    }

    @Test
    fun runtimeFailureSwitchesToTheCpu() {
        val state = BackendState("b", chosen = ZoomEnhanceBackend.GPU)
        val failed = ZoomEnhanceBackends.failed(state, ZoomEnhanceBackend.GPU)
        assertEquals(ZoomEnhanceBackend.CPU, failed.chosen)
        assertTrue(ZoomEnhanceBackend.GPU in failed.excluded)
        assertEquals(state, ZoomEnhanceBackends.failed(state, ZoomEnhanceBackend.CPU))
    }

    @Test
    fun stateRoundTrips() {
        val state = BackendState("google/frankel/10:16/BP2A|x", chosen = ZoomEnhanceBackend.NNAPI,
            pending = ZoomEnhanceBackend.GPU, excluded = setOf(ZoomEnhanceBackend.XNNPACK, ZoomEnhanceBackend.GPU))
        val decoded = ZoomEnhanceBackends.decode(ZoomEnhanceBackends.encode(state))!!
        assertEquals(state.copy(key = "google/frankel/10:16/BP2A/x"), decoded)
        assertEquals(BackendState("k"), ZoomEnhanceBackends.decode(ZoomEnhanceBackends.encode(BackendState("k"))))
        assertNull(ZoomEnhanceBackends.decode(null))
        assertNull(ZoomEnhanceBackends.decode("garbage"))
        assertFalse(ZoomEnhanceBackends.decode("k|9|-|-")!!.chosen != null)
    }
}
