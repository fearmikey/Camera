package com.fearmikey.camera.domain.model

/**
 * When the viewfinder counts as stuck, and what the app does about it (CameraPreview in
 * MainActivity, CameraViewModel.restartViewfinder).
 *
 * Coming back from the gallery (or any other app) CameraX reopens the camera on its own, and
 * the viewfinder streams again within a second on a phone. When it doesn't, the camera is bound
 * but no frame ever reaches the viewfinder, and before this the only way out was to leave the
 * camera and open it again. The app now does that itself: once CameraX should be streaming
 * (the activity is resumed and no Camera2 capture or recording holds the camera) but nothing
 * has streamed for [STALL_MS], the camera is unbound and bound again, at most [MAX_RESTARTS]
 * times until it streams.
 *
 * This is the safety net. The likely trigger is fixed at the source: the viewfinder uses a
 * TextureView now, whose surface survives the trip to the gallery, where a SurfaceView's was
 * destroyed and every return began with a capture session on a closed surface.
 */
object ViewfinderWatchdog {
    /** A slow camera open (front/back switch, a cold start) stays well under this. */
    const val STALL_MS = 4_000L

    /** Restarts in a row without a frame in between; a camera that never opens is left alone. */
    const val MAX_RESTARTS = 2

    /**
     * Whether CameraX should be streaming now: the screen is resumed and no Camera2 capture
     * (Night, HDR, RAW, long exposure) or Camera2 recording (slow motion, time lapse) has taken
     * the camera away from CameraX.
     */
    fun cameraXExpected(resumed: Boolean, camera2HoldsCamera: Boolean): Boolean = resumed && !camera2HoldsCamera

    /**
     * Whether Camera2 has the camera: a capture on a Camera2 pipeline is running, or a Camera2
     * video mode (slow motion, time lapse) is recording.
     */
    fun camera2HoldsCamera(processing: Boolean, pipelineUsesCamera2: Boolean, recording: Boolean, camera2VideoMode: Boolean): Boolean =
        (processing && pipelineUsesCamera2) || (recording && camera2VideoMode)

    /** Restart now? [stalledMs]: how long CameraX has been expected without streaming. */
    fun shouldRestart(streaming: Boolean, expected: Boolean, stalledMs: Long, restartsSoFar: Int): Boolean =
        expected && !streaming && stalledMs >= STALL_MS && restartsSoFar < MAX_RESTARTS
}
