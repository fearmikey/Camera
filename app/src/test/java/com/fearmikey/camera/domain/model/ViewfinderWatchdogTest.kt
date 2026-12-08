package com.fearmikey.camera.domain.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewfinderWatchdogTest {
    private val stall = ViewfinderWatchdog.STALL_MS

    @Test
    fun restartsAStuckViewfinderAfterTheStallTime() {
        assertFalse(ViewfinderWatchdog.shouldRestart(streaming = false, expected = true, stalledMs = stall - 1, restartsSoFar = 0))
        assertTrue(ViewfinderWatchdog.shouldRestart(streaming = false, expected = true, stalledMs = stall, restartsSoFar = 0))
    }

    @Test
    fun neverRestartsAStreamingOrUnexpectedViewfinder() {
        assertFalse(ViewfinderWatchdog.shouldRestart(streaming = true, expected = true, stalledMs = 60_000, restartsSoFar = 0))
        assertFalse(ViewfinderWatchdog.shouldRestart(streaming = false, expected = false, stalledMs = 60_000, restartsSoFar = 0))
    }

    @Test
    fun givesUpAfterTheRestartBudget() {
        // A camera that never opens (another app holds it) isn't restarted forever.
        assertTrue(ViewfinderWatchdog.shouldRestart(false, true, stall, ViewfinderWatchdog.MAX_RESTARTS - 1))
        assertFalse(ViewfinderWatchdog.shouldRestart(false, true, stall, ViewfinderWatchdog.MAX_RESTARTS))
    }

    @Test
    fun camera2CapturesAndRecordingsHoldTheCamera() {
        // Night/HDR/RAW captures and slow-motion/time-lapse recordings release CameraX on purpose.
        assertTrue(ViewfinderWatchdog.camera2HoldsCamera(processing = true, pipelineUsesCamera2 = true, recording = false, camera2VideoMode = false))
        assertTrue(ViewfinderWatchdog.camera2HoldsCamera(processing = false, pipelineUsesCamera2 = false, recording = true, camera2VideoMode = true))
        // A Portrait or Photo capture, or a normal video, keeps CameraX streaming.
        assertFalse(ViewfinderWatchdog.camera2HoldsCamera(processing = true, pipelineUsesCamera2 = false, recording = false, camera2VideoMode = false))
        assertFalse(ViewfinderWatchdog.camera2HoldsCamera(processing = false, pipelineUsesCamera2 = false, recording = true, camera2VideoMode = false))
    }

    @Test
    fun onlyExpectedWhileResumedAndCameraXHasTheCamera() {
        assertTrue(ViewfinderWatchdog.cameraXExpected(resumed = true, camera2HoldsCamera = false))
        assertFalse(ViewfinderWatchdog.cameraXExpected(resumed = false, camera2HoldsCamera = false))
        assertFalse(ViewfinderWatchdog.cameraXExpected(resumed = true, camera2HoldsCamera = true))
    }
}
