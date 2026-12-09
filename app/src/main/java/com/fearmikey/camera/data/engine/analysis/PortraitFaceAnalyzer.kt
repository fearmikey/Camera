package com.fearmikey.camera.data.engine.analysis

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.os.PerformanceHintManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import androidx.camera.view.TransformExperimental
import androidx.camera.view.transform.ImageProxyTransformFactory
import androidx.camera.view.transform.OutputTransform
import com.fearmikey.camera.data.engine.processing.FaceLocator
import com.fearmikey.camera.data.engine.processing.NativeVisionBridge
import com.fearmikey.camera.domain.model.PictureDrift
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * One live Portrait-mode viewfinder update.
 *
 * @param faces Head boxes normalized (0..1) to the analysis frame as the portrait-locked
 *   viewfinder shows it (so a head is sideways in it when the phone is), largest first.
 * @param transform Maps that frame to sensor space; combine it with
 *   PreviewView.outputTransform in a CoordinateTransform to draw on the preview.
 * @param backgroundBlur Live preview of the effect, covering the same frame at a lower
 *   resolution: the blurred background with the people transparent (premultiplied alpha, a
 *   feathered edge), to be drawn over the camera preview. Null when the live blur is
 *   unavailable. Never recycled by the analyzer (the UI may still be drawing it).
 * @param blurVisible False while [backgroundBlur] is older than the last movement in the
 *   picture (or a photo is being finished): it would sit beside the people, so the UI fades
 *   it out until an overlay from the settled picture arrives.
 */
@androidx.annotation.OptIn(TransformExperimental::class)
class PortraitFaceFrame(
    val faces: List<RectF>,
    val transform: OutputTransform?,
    val frameWidth: Int,
    val frameHeight: Int,
    val backgroundBlur: Bitmap? = null,
    val blurVisible: Boolean = true,
) {
    companion object {
        val EMPTY = PortraitFaceFrame(emptyList(), null, 0, 0)
    }
}

/**
 * Portrait mode's live viewfinder analysis.
 *
 * Live blur (when [prepareBlur] is given): the capture's person-segmentation network runs on
 * a small copy of the frame, and the blurred background is published as an overlay for the
 * camera preview, so the viewfinder shows roughly what the photo will look like. The overlay
 * is drawn over a preview that keeps moving, so everything here is about keeping it fresh:
 * the network has a thread of its own that always takes the newest frame (frames arriving
 * while it is busy are dropped, never queued), and nothing else runs on that thread. The
 * network runs on that one thread only (see nativePortraitPreview: spread over OpenCV's
 * workers every thread idles most of the time and the phone clocks them all down), and with
 * [performanceHints] the thread has a hint session with a per-overlay target.
 *
 * Even so an overlay shows the picture of 0.1 to 0.25 s ago (measured on a Pixel 10 Pro XL),
 * which is fine while things are still and wrong when they move: the blur would trail the
 * person and cover the face. So every analysis frame is compared with the one before
 * (NativeVisionBridge.nativeFrameMotion), and while anything in the picture moves faster than
 * the overlay's soft edge can hide, updates say [PortraitFaceFrame.blurVisible] = false. The
 * blur comes back with the first overlay made from a frame taken after the movement ended.
 * It is hidden the same way while [paused] (a photo being finished needs the cores).
 *
 * Graded blur (when [prepareDepth] is given too): about once a second a third thread runs the
 * smaller of the capture's depth networks on a frame and keeps how far the background is from
 * the people (NativeVisionBridge.nativePortraitPreviewDepth). The overlays in between are
 * graded with that map, so the blur grows with distance as in the photo; until the first one
 * arrives, or when the scene has no usable depth, the blur is uniform.
 *
 * Pets and things: while no face is in view (or the face found is not backed up by the person
 * network, like a dog's) the depth thread also works out what the photo would keep sharp (the
 * subject found by distance), and the overlays use that instead of the people-only network.
 * It fits only while nothing but the camera has moved since its frame and the picture is still
 * about where it was: after something in the picture moved, or the picture went elsewhere, the
 * blur waits for the next depth run, which then starts as soon as the picture is still; after
 * the hand only shook, it comes back with the next still frame. Slow movement counts too once the picture has drifted away from where it was
 * ([PictureDrift], which follows the picture's position, so a hand's shake back and forth does
 * not count): a pan under the movement threshold used to keep a subject seconds old, so the
 * blur trailed over the subject and smeared. Each depth run is told where the one before focused while the scene is the same
 * ([PictureDrift.sameScene]), and stays on what is still at that distance: found afresh every
 * time, the subject jumped between two things about as good (a mug and the lamp behind it)
 * while nothing moved. With no face in view and no subject for the current frame (before the first
 * depth run, after a movement or a turn of the phone) there is no overlay at all: the
 * people-only network would find nobody and blur the whole frame.
 *
 * Faces: the framework face detector the capture pipeline uses, on every [FRAME_SKIP]th
 * analysis frame and on a second thread, so the viewfinder shows which people will be kept
 * sharp without holding up the blur.
 *
 * [processFrame] itself (the camera's analysis thread) only makes the small copies and hands
 * them over. All jobs need people upright, so the copies are also turned by [deviceRotation]
 * (the capture is upright in the world too) and the results are mapped back to the
 * viewfinder's frame. An update is sent for every overlay, and for every face detection that
 * found faces or was the first to find none.
 */
@androidx.annotation.OptIn(TransformExperimental::class)
class PortraitFaceAnalyzer(
    /** Extra clockwise rotation (0/90/180/270) that turns the portrait frame upright in the world. */
    private val deviceRotation: () -> Int = { 0 },
    /** Enables the live blur; called once, on the blur thread, to load the model. */
    private val prepareBlur: (() -> Unit)? = null,
    /** Blur strength of the shot that would be taken now (PortraitAperture.blurStrength). */
    private val blurStrength: () -> Float = { 1f },
    /** Grades the live blur by distance; called once, on the depth thread, to load that model. */
    private val prepareDepth: (() -> Unit)? = null,
    /** Keeps the blur thread on a fast core (see the class comment); null = no hints. */
    private val performanceHints: PerformanceHintManager? = null,
    /** True while the live blur should stand aside (asked on the analysis thread, every frame). */
    private val paused: () -> Boolean = { false },
    /** Called from the blur or the face thread, in publishing order. */
    private val onUpdate: (PortraitFaceFrame) -> Unit,
) {
    /** The analysis frame both results refer to. */
    private class Geometry(val transform: OutputTransform?, val width: Int, val height: Int)

    /**
     * The depth thread's result for a frame taken at [frameTimeNs]: valid for frames turned by the
     * same [extra] rotation. [farness] grades the blur (null = no usable range); [subject] (no
     * person's face was in view) is what the photo would keep sharp, null if none, and [focus]
     * the distance it is at (for the next run, see [estimateDepth]; negative without a
     * subject). [drift] is where the picture was at that frame ([PictureDrift]).
     */
    private class PreviewDepth(
        val farness: FloatArray?,
        val subject: FloatArray?,
        val focus: Float,
        val extra: Int,
        val frameTimeNs: Long,
        val drift: PictureDrift.Mark,
    ) {
        companion object {
            /** Splits nativePortraitPreviewDepth's {w, h, farness...}[{w, h, subject..., focus}]. */
            fun parse(values: FloatArray, extra: Int, frameTimeNs: Long, drift: PictureDrift.Mark): PreviewDepth? {
                if (values.size < 2) return null
                val farEnd = 2 + values[0].toInt() * values[1].toInt()
                if (farEnd > values.size) return null
                val farness = if (farEnd > 2) values.copyOfRange(0, farEnd) else null
                var subject: FloatArray? = null
                var focus = -1f
                if (values.size > farEnd + 2) {
                    val end = farEnd + 2 + values[farEnd].toInt() * values[farEnd + 1].toInt()
                    if (end + 1 == values.size) {
                        subject = values.copyOfRange(farEnd, end)
                        focus = values[end]
                    }
                }
                return PreviewDepth(farness, subject, focus, extra, frameTimeNs, drift)
            }
        }
    }

    private val blurWorker = LatestOnlyWorker("PortraitBlur")
    private val faceWorker = LatestOnlyWorker("PortraitFaces")
    private val depthWorker = LatestOnlyWorker("PortraitDepth")

    // Analysis thread only.
    private var frameCounter = 0
    private val transformFactory = ImageProxyTransformFactory().apply {
        isUsingCropRect = false // ImageProxy.toBitmap() returns the full buffer
        isUsingRotationDegrees = true // boxes are relative to the upright frame
    }
    private var cachedGeometry: Geometry? = null
    private var cachedKey = 0L
    private val motionState = FloatArray(NativeVisionBridge.FRAME_MOTION_STATE_SIZE)
    private val motionShift = FloatArray(2)
    private var lastMotionSampleNs = 0L
    private val recentSpeeds = DoubleArray(3)
    private var recentSpeedIndex = 0
    private var moving = false
    /** Where the picture has drifted to (a pan under MOTION_START too): see [PictureDrift]. */
    private val drift = PictureDrift()

    /** Timestamp of the last frame in which the picture moved (or the blur was paused). */
    @Volatile
    private var lastUnsteadyFrameNs = Long.MIN_VALUE

    /**
     * Timestamp of the last frame in which something other than the camera may have moved: a
     * moving frame whose fastest part outran the picture as a whole ([isLocalMotion]: a person
     * or a pet moving, perhaps the subject itself), or one that was not followed at all (paused,
     * a gap between frames). A subject by depth from before it is not used again; after a
     * movement of the camera alone it is, once the picture is back within [PictureDrift.LIMIT]
     * of where it was (a hand's shake at 2x zoom crosses MOTION_START again and again).
     */
    @Volatile
    private var lastSceneChangeNs = Long.MIN_VALUE
    private val motionSamples = AtomicInteger(0)
    private val movingSamples = AtomicInteger(0)

    // The latest of each result, combined into every update. Guarded by [lock].
    private val lock = Any()
    private var closed = false
    private var faces: List<RectF> = emptyList()
    private var hadFaces = true // report the first (possibly empty) result
    private var blur: Bitmap? = null
    private var blurShown = false
    private var geometry = Geometry(null, 0, 0)

    @Volatile
    private var blurEnabled = prepareBlur != null

    // Written by the depth thread (the first by the blur thread), read by the others.
    @Volatile
    private var firstOverlayDone = false
    @Volatile
    private var depth: PreviewDepth? = null
    @Volatile
    private var depthExtra = -1
    @Volatile
    private var nextDepthAtMs = 0L

    // Depth thread only.
    private var depthPrepared = false

    // Blur thread only.
    private var blurPrepared = false
    private var blurStateLogged = ""
    private var hintSession: PerformanceHintManager.Session? = null
    private var lastPublishMs = 0L
    private var statFrames = 0
    private var statRenderMs = 0L
    private var statPeriodMs = 0L
    private var statLagMs = 0L
    private var statLagFrames = 0

    /**
     * How the live blur has been keeping up lately, for the capture note: milliseconds per
     * overlay (network + rendering), between overlays, and from the frame's exposure to its
     * overlay being handed to the UI (-1 if the camera's clock is not comparable), and the
     * percentage of frames in which the picture moved (blur hidden), as
     * "render,period,lag,moving". Null until the first [LOG_EVERY] overlays.
     */
    @Volatile
    var timingNote: String? = null
        private set

    fun processFrame(image: ImageProxy) {
        val extra = normalizeDegrees(deviceRotation())
        val live = blurEnabled && !paused()
        if (blurEnabled) {
            if (live) trackMotion(image) else markUnsteady(image.imageInfo.timestamp)
        }
        val wantBlur = live && blurWorker.idle
        val wantFaces = frameCounter++ % FRAME_SKIP == 0 && faceWorker.idle
        // Depth: after the first overlay (the blur thread's start-up comes first), then at
        // most every so often, and at once when the phone was turned (the old map is for
        // frames seen the other way up).
        // Not while the picture moves: that map would not fit the frames after it.
        val wantDepth = live && !moving && prepareDepth != null && firstOverlayDone && depthWorker.idle &&
            (SystemClock.elapsedRealtime() >= nextDepthAtMs || depthExtra != extra)
        if (!wantBlur && !wantFaces && !wantDepth) return

        val raw = try {
            image.toBitmap()
        } catch (e: Exception) {
            return
        }
        try {
            val rotation = image.imageInfo.rotationDegrees
            val frame = geometryFor(image, rotation)
            if (wantBlur) {
                val small = raw.uprightCopy(BLUR_MAX_SIDE, rotation + extra)
                val frameTimeNs = image.imageInfo.timestamp
                val frameDrift = drift.mark
                if (!blurWorker.submit { renderBlur(small, extra, frame, frameTimeNs, frameDrift) }) small.recycle()
            }
            if (wantDepth) {
                val small = raw.uprightCopy(DEPTH_MAX_SIDE, rotation + extra)
                val frameTimeNs = image.imageInfo.timestamp
                // The latest heads, turned like the depth frame (the face thread found them in
                // such an upright copy and turned them back by `extra` for the viewfinder).
                val heads = synchronized(lock) { faces }.map { if (extra == 0) it else rotateNormalized(it, extra) }
                val frameDrift = drift.mark
                // Where the previous run focused, while this is still the scene it saw: the
                // new subject is then the same thing again, not whichever of two about as
                // good wins this frame.
                val last = depth
                val previousFocus = last
                    ?.takeIf { it.extra == extra && PictureDrift.sameScene(frameDrift, it.drift) }
                    ?.focus ?: -1f
                if (last != null && last.focus >= 0f && previousFocus < 0f) {
                    // Beside the native line per depth run: why that run starts afresh.
                    Log.i(
                        TAG,
                        if (last.extra != extra) "Focus not kept: the phone was turned"
                        else "Focus not kept: the picture moved %.2f long sides since".format(
                            PictureDrift.distance(frameDrift, last.drift)
                        )
                    )
                }
                if (!depthWorker.submit { estimateDepth(small, extra, frameTimeNs, frameDrift, heads, previousFocus) }) {
                    small.recycle()
                }
            }
            if (wantFaces) {
                val upright = raw.uprightCopy(MAX_SIDE, rotation + extra)
                if (!faceWorker.submit { detectFaces(upright, extra, frame) }) upright.recycle()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Frame skipped: ${e.message}")
        } finally {
            raw.recycle()
        }
    }

    /**
     * Analysis thread: compares [image] with the previous frame and hides the blur while the
     * picture moves faster than its soft edge can cover at the overlay's delay. Movement
     * starts at [MOTION_START] and ends below [MOTION_STOP] (frame long sides per second).
     */
    private fun trackMotion(image: ImageProxy) {
        val time = image.imageInfo.timestamp
        val moved = try {
            val plane = image.planes.firstOrNull()
            if (plane == null || plane.pixelStride != 4 || !plane.buffer.isDirect) return
            NativeVisionBridge.nativeFrameMotion(
                plane.buffer, image.width, image.height, plane.rowStride, motionState, motionShift
            )
        } catch (e: Exception) {
            return
        }
        val seconds = (time - lastMotionSampleNs) / 1e9
        lastMotionSampleNs = time
        if (moved >= 0f && seconds > MOTION_MAX_GAP_S) {
            // Frames went missing: whatever happened in between was not followed.
            drift.add(Double.NaN, Double.NaN, moved.toDouble())
            lastSceneChangeNs = time
        }
        if (moved < 0f || seconds <= 0.0 || seconds > MOTION_MAX_GAP_S) return
        // The median of the last three: one odd frame (a flicker of the light, a dropped
        // frame) neither hides the blur nor brings it back.
        recentSpeeds[recentSpeedIndex++ % recentSpeeds.size] = moved / seconds
        val speed = recentSpeeds.sorted()[recentSpeeds.size / 2]
        val wasMoving = moving
        moving = speed > if (moving) MOTION_STOP else MOTION_START
        if (moving != wasMoving) {
            Log.i(TAG, if (moving) "Picture moving (%.2f long sides/s)".format(speed) else "Picture still")
        }
        // Where the picture is now: its shift as a whole, so shake back and forth cancels out.
        val dx = motionShift[0].toDouble()
        val dy = motionShift[1].toDouble()
        drift.add(dx, dy, moved.toDouble())
        motionSamples.incrementAndGet()
        if (moving) {
            movingSamples.incrementAndGet()
            markUnsteady(time, sceneChanged = isLocalMotion(moved.toDouble(), dx, dy))
        }
    }

    /**
     * Analysis thread: the overlays of frames up to [frameTimeNs] are not to be shown; with
     * [sceneChanged] something other than the camera may have moved, so neither is a subject
     * by depth found before it (see [lastSceneChangeNs]).
     */
    private fun markUnsteady(frameTimeNs: Long, sceneChanged: Boolean = true) {
        lastUnsteadyFrameNs = frameTimeNs
        if (sceneChanged) lastSceneChangeNs = frameTimeNs
        // A subject by depth no longer fits: the next depth run starts once the picture is still.
        if (depth?.subject != null) nextDepthAtMs = 0L
        synchronized(lock) {
            if (closed || !blurShown) return
            blurShown = false
            publishLocked()
        }
    }

    /** Stops the threads; nothing is published after this returns. */
    fun close() {
        synchronized(lock) { closed = true }
        blurWorker.shutdown {
            hintSession?.close()
            hintSession = null
        }
        faceWorker.shutdown()
        depthWorker.shutdown()
    }

    /**
     * Depth thread: how far the background of [small] (recycled here, taken at [frameTimeNs]) is
     * from the subject, and without a person's face among [heads] (normalized to [small]) also
     * what that subject is. [previousFocus] is the last run's [PreviewDepth.focus] if that run
     * saw this scene (else negative): what is still at that distance stays the subject.
     */
    private fun estimateDepth(
        small: Bitmap, extra: Int, frameTimeNs: Long, frameDrift: PictureDrift.Mark, heads: List<RectF>,
        previousFocus: Float,
    ) {
        val started = SystemClock.elapsedRealtime()
        val values = try {
            if (!depthPrepared) {
                depthPrepared = true
                prepareDepth?.invoke()
            }
            val boxes = if (heads.isEmpty()) null else FloatArray(heads.size * 4).also { b ->
                heads.forEachIndexed { i, h ->
                    b[i * 4] = h.left; b[i * 4 + 1] = h.top; b[i * 4 + 2] = h.right; b[i * 4 + 3] = h.bottom
                }
            }
            NativeVisionBridge.nativePortraitPreviewDepth(small, boxes, previousFocus)
        } finally {
            small.recycle()
        }
        depth = values?.let { PreviewDepth.parse(it, extra, frameTimeNs, frameDrift) }
        depthExtra = extra
        // Rest a few times as long as it took: the depth network shares the cores with the
        // per-frame work, which matters more.
        val now = SystemClock.elapsedRealtime()
        nextDepthAtMs = now + ((now - started) * DEPTH_REST_FACTOR).coerceIn(DEPTH_MIN_REST_MS, DEPTH_MAX_REST_MS)
    }

    /** Face thread: head boxes of [upright] (recycled here), mapped to the viewfinder's frame. */
    private fun detectFaces(upright: Bitmap, extra: Int, frame: Geometry) {
        val found = try {
            FaceLocator.findFaces(upright)
        } finally {
            upright.recycle()
        }
        val mapped = if (extra == 0) found else found.map { rotateNormalized(it, 360 - extra) }
        synchronized(lock) {
            if (closed || (mapped.isEmpty() && !hadFaces)) return
            if (mapped.size != faces.size) {
                Log.i(
                    TAG,
                    if (mapped.isEmpty()) "Faces: none"
                    else "Faces: ${mapped.size}, main at %.2f,%.2f-%.2f,%.2f".format(
                        mapped[0].left, mapped[0].top, mapped[0].right, mapped[0].bottom
                    )
                )
            }
            hadFaces = mapped.isNotEmpty()
            faces = mapped
            geometry = frame
            publishLocked()
        }
    }

    /** Blur thread: what the overlay shows, logged when it changes (to trace a blur that jumps). */
    private fun logBlurState(state: String, detail: String = "") {
        if (state == blurStateLogged) return
        blurStateLogged = state
        Log.i(TAG, "Overlay: $state$detail")
    }

    /** Blur thread: the background-blur overlay for [small] (recycled here, the picture at [frameDrift]). */
    private fun renderBlur(small: Bitmap, extra: Int, frame: Geometry, frameTimeNs: Long, frameDrift: PictureDrift.Mark) {
        if (!blurPrepared) {
            blurPrepared = true
            try {
                prepareBlur?.invoke()
            } catch (e: Exception) {
                Log.w(TAG, "Live blur model: ${e.message}")
            }
            hintSession = openHintSession()
        }
        val started = SystemClock.elapsedRealtime()
        val startedNs = SystemClock.elapsedRealtimeNanos()
        val overlay = Bitmap.createBitmap(small.width, small.height, Bitmap.Config.ARGB_8888)
        val current = depth?.takeIf { it.extra == extra }
        // Without a person's face, the subject by depth is what the photo keeps sharp (the
        // depth run only returns one then); it fits while nothing but the camera has moved since
        // its frame (lastSceneChangeNs) and the picture is within PictureDrift.LIMIT of where it
        // was then (a slow pan: the subject would stay where it was seconds ago and the blur
        // trail over it; a hand's shake back and forth comes back). While the picture moves the
        // overlay is hidden all the same (lastUnsteadyFrameNs, below).
        // A stale one: no overlay until the next depth run.
        val drifted = current?.subject != null && !PictureDrift.fits(frameDrift, current.drift)
        val subject = current?.subject?.takeIf { current.frameTimeNs > lastSceneChangeNs && !drifted }
        // No face and no subject by depth for this frame (none yet, a stale one, or the map is
        // for the phone turned the other way): the people-only network would find nothing to
        // keep sharp and blur the whole frame (issue #6). No overlay until a depth run for the
        // still picture returns a subject, and ask for that run now.
        val noSubject = subject == null && prepareDepth != null && synchronized(lock) { faces.isEmpty() }
        if ((current?.subject != null && subject == null) || noSubject) {
            // (A fresh map that simply found no subject waits for the usual rest instead.)
            if (noSubject && (current == null || current.frameTimeNs <= lastSceneChangeNs || drifted)) nextDepthAtMs = 0L
            // The blur thread is up (its model loaded above), so depth may start.
            firstOverlayDone = true
            when {
                current == null -> logBlurState("hidden: no depth for this view yet")
                current.subject == null -> logBlurState("hidden: no face, and the depth found no subject")
                // (The amount is that of the first hidden frame: it keeps growing.)
                drifted -> logBlurState(
                    "hidden: the subject is stale, the picture drifted",
                    " (%.2f long sides since its frame of %d ms ago)".format(
                        PictureDrift.distance(frameDrift, current.drift), (frameTimeNs - current.frameTimeNs) / 1_000_000
                    )
                )
                else -> logBlurState("hidden: the subject is stale, something in the picture moved (or it was not followed)")
            }
            small.recycle()
            overlay.recycle()
            synchronized(lock) {
                if (closed || !blurShown) return
                blurShown = false
                publishLocked()
            }
            return
        }
        val ok = try {
            NativeVisionBridge.nativePortraitPreview(small, overlay, blurStrength(), current?.farness, subject)
        } finally {
            small.recycle()
        }
        if (!ok) {
            // No model (it failed to load): brackets only from here on.
            blurEnabled = false
            overlay.recycle()
            Log.w(TAG, "Live blur unavailable")
            synchronized(lock) {
                if (closed) return
                blur = null
                blurShown = false
                publishLocked()
            }
            return
        }
        // Back from world-upright to the portrait viewfinder's frame.
        val result = if (extra == 0) {
            overlay
        } else {
            Bitmap.createBitmap(
                overlay, 0, 0, overlay.width, overlay.height,
                Matrix().apply { postRotate(-extra.toFloat()) }, true
            ).also { if (it !== overlay) overlay.recycle() }
        }
        val steady = frameTimeNs > lastUnsteadyFrameNs
        logBlurState(
            (if (subject != null) "subject by depth" else "people network, faces ${synchronized(lock) { faces.size }}") +
                (if (current?.farness != null) ", graded" else ", uniform") +
                (if (steady) "" else " (not shown: the picture moved since)")
        )
        synchronized(lock) {
            if (closed) return
            blur = result
            geometry = frame
            // Shown only if nothing has moved since this overlay's frame was taken.
            blurShown = steady
            publishLocked()
        }
        firstOverlayDone = true
        try {
            hintSession?.reportActualWorkDuration((SystemClock.elapsedRealtimeNanos() - startedNs).coerceAtLeast(1))
        } catch (e: Exception) {
            hintSession = null
        }
        recordTiming(started, frameTimeNs, result)
    }

    /**
     * Blur thread: a hint session for this thread (the whole overlay is made on it), or null
     * where the system offers none.
     */
    private fun openHintSession(): PerformanceHintManager.Session? {
        val hints = performanceHints ?: return null
        return try {
            hints.createHintSession(intArrayOf(Process.myTid()), TARGET_OVERLAY_NS).also {
                Log.i(TAG, "Performance hints: ${if (it != null) "on" else "unsupported"}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "No performance hints: ${e.message}")
            null
        }
    }

    private fun publishLocked() {
        onUpdate(PortraitFaceFrame(faces, geometry.transform, geometry.width, geometry.height, blur, blurShown))
    }

    private fun recordTiming(started: Long, frameTimeNs: Long, result: Bitmap) {
        val now = SystemClock.elapsedRealtime()
        statRenderMs += now - started
        if (lastPublishMs != 0L) statPeriodMs += now - lastPublishMs
        lastPublishMs = now
        // Most cameras stamp frames on the elapsedRealtime clock; if this one does not, the
        // difference is meaningless and is left out.
        val lag = (SystemClock.elapsedRealtimeNanos() - frameTimeNs) / 1_000_000
        if (lag in 0..MAX_PLAUSIBLE_LAG_MS) {
            statLagMs += lag
            statLagFrames++
        }
        if (++statFrames < LOG_EVERY) return
        val render = statRenderMs / statFrames
        val period = statPeriodMs / (statFrames - 1)
        val behind = if (statLagFrames > 0) statLagMs / statLagFrames else -1L
        val samples = motionSamples.getAndSet(0)
        val movingShare = if (samples > 0) movingSamples.getAndSet(0) * 100 / samples else 0
        timingNote = "$render,$period,$behind,$movingShare"
        Log.i(
            TAG,
            "Live blur: $render ms per overlay, one every $period ms, $behind ms behind the camera, " +
                "picture moving in $movingShare% of $samples frames (${result.width}x${result.height})"
        )
        statFrames = 0
        statRenderMs = 0
        statPeriodMs = 0
        statLagMs = 0
        statLagFrames = 0
        lastPublishMs = 0
    }

    private fun geometryFor(image: ImageProxy, rotation: Int): Geometry {
        val key = (image.width.toLong() shl 32) or (image.height.toLong() shl 16) or rotation.toLong()
        cachedGeometry?.takeIf { key == cachedKey }?.let { return it }
        val transform = try {
            transformFactory.getOutputTransform(image)
        } catch (e: Exception) {
            null
        }
        val rotated = rotation % 180 != 0
        return Geometry(
            transform,
            if (rotated) image.height else image.width,
            if (rotated) image.width else image.height,
        ).also {
            cachedGeometry = it
            cachedKey = key
        }
    }

    /**
     * A thread that runs one job at a time and refuses another while it is busy, so its work
     * always starts from the newest frame instead of a queue of old ones.
     */
    private class LatestOnlyWorker(name: String) {
        private val executor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, name) }
        private val busy = AtomicBoolean(false)

        val idle: Boolean get() = !busy.get()

        /** False if busy or shut down: the caller keeps ownership of what [job] would have used. */
        fun submit(job: () -> Unit): Boolean {
            if (!busy.compareAndSet(false, true)) return false
            return try {
                executor.execute {
                    try {
                        job()
                    } catch (e: Exception) {
                        Log.w(TAG, "Analysis job failed: ${e.message}")
                    } finally {
                        busy.set(false)
                    }
                }
                true
            } catch (e: RejectedExecutionException) {
                busy.set(false)
                false
            }
        }

        /** Lets the running job finish, then runs [last] (if any) on the thread and ends it. */
        fun shutdown(last: (() -> Unit)? = null) {
            if (last != null) {
                try {
                    executor.execute {
                        try {
                            last()
                        } catch (e: Exception) {
                            Log.w(TAG, "Analysis cleanup failed: ${e.message}")
                        }
                    }
                } catch (e: RejectedExecutionException) {
                    // Already shut down.
                }
            }
            executor.shutdown()
        }
    }

    private companion object {
        const val TAG = "PortraitFaceAnalyzer"
        const val FRAME_SKIP = 3
        const val MAX_SIDE = 480
        /**
         * The overlay's size. The network only sees 192 x 192 of it, but the faint blur shows
         * the overlay's own pixels: at 256 its edges were visibly stair-stepped on the screen.
         */
        const val BLUR_MAX_SIDE = 512
        /** Both networks squeeze the depth thread's frame to 256 px or less anyway. */
        const val DEPTH_MAX_SIDE = 256
        /** What an overlay should take (a camera frame); the hint session works towards it. */
        const val TARGET_OVERLAY_NS = 33_000_000L
        /**
         * Movement that hides the blur, in frame long sides per second, and the speed below
         * which it counts as over. At the overlay's delay of up to a quarter second the
         * first is about the width of its soft edge (kPreviewFeatherFrac in PortraitEngine.cpp);
         * a viewfinder held still measured 0.01 to 0.05 in a screen recording, movement 0.3 to 5
         * (tools/portrait-harness/motion.cpp runs the same measure over recorded frames).
         */
        const val MOTION_START = 0.15
        const val MOTION_STOP = 0.10
        const val MOTION_MAX_GAP_S = 1.0

        /**
         * A frame's movement that the picture's shift as a whole does not account for: its
         * fastest part ([moved], long sides) went more than [LOCAL_MOTION_RATIO] times as far as
         * the picture ([dx], [dy]) plus [LOCAL_MOTION_MARGIN]. Something moved in front of the
         * camera. A shift that could not be measured is not local: it counts in full in
         * [PictureDrift] instead. Checked with tools/portrait-harness/drift.cpp: shakes of up to
         * 0.03 long sides at 2 to 6 Hz and pans never trip it, a thing crossing a still
         * picture at 0.3 /s does.
         */
        fun isLocalMotion(moved: Double, dx: Double, dy: Double): Boolean =
            dx.isFinite() && dy.isFinite() && moved > LOCAL_MOTION_RATIO * kotlin.math.hypot(dx, dy) + LOCAL_MOTION_MARGIN

        const val LOCAL_MOTION_RATIO = 1.5
        const val LOCAL_MOTION_MARGIN = 0.002
        const val DEPTH_REST_FACTOR = 3L
        const val DEPTH_MIN_REST_MS = 800L
        const val DEPTH_MAX_REST_MS = 3000L
        const val LOG_EVERY = 90
        const val MAX_PLAUSIBLE_LAG_MS = 2000L
    }
}
