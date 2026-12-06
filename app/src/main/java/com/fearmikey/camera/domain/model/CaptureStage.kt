package com.fearmikey.camera.domain.model

/** What a running multi-frame capture is doing (CaptureEngine.setOnCaptureStageListener). */
enum class CapturePhase {
    /** The camera is opening and metering; the burst is not planned yet. */
    METERING,
    /** Frames are being exposed: keep the phone still. The capture can be finished early. */
    EXPOSING,
    /** All frames are in; they are being merged and saved. */
    PROCESSING,
}

/**
 * @param remainingMs [CapturePhase.EXPOSING]: estimated time until the last frame, from the
 * moment of this report (re-estimated as frames arrive). [CapturePhase.METERING]: the planned
 * burst time, shown (held) by the countdown until the burst starts; 0 = no countdown yet.
 */
data class CaptureStage(val phase: CapturePhase, val remainingMs: Long = 0L)
