package com.fearmikey.camera.data.engine.processing

import android.graphics.Bitmap
import java.nio.ByteBuffer

/**
 * JNI bridge to the OpenCV-based computational photography primitives in
 * `app/src/main/cpp/vision_jni.cpp`. All functions are thread-safe as long as a
 * given night-stacker pointer is only used from one thread at a time.
 *
 * Bitmaps passed to native code must be [Bitmap.Config.ARGB_8888].
 */
object NativeVisionBridge {
    init {
        System.loadLibrary("panorama_engine")
    }

    // Night / Long exposure: aligned temporal merge of a YUV_420_888 burst. [longExposure]
    // accumulates linear light + per-pixel peak instead of the night 8-bit sum.
    external fun nativeNightCreate(width: Int, height: Int, longExposure: Boolean): Long
    external fun nativeNightAddFrame(
        ptr: Long,
        y: ByteBuffer,
        u: ByteBuffer,
        v: ByteBuffer,
        yRowStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
    ): Boolean
    external fun nativeNightFrameCount(ptr: Long): Int
    // Night: brighten in linear light by max(minGain, measured gain), at most maxGain and 5 EV,
    // with a black point, highlight roll-off, contrast curve and chroma denoise. Long exposure:
    // linear mean x minGain with light-trail recovery (maxGain unused). Both are sharpened once
    // and dithered from 16 to 8 bits.
    external fun nativeNightFinish(ptr: Long, out: Bitmap, rotationDegrees: Int, minGain: Float, maxGain: Float): Boolean
    external fun nativeNightRelease(ptr: Long)

    // Zoom Enhance burst (ZoomBurst.cpp): multi-frame super-resolution merge of a YUV_420_888
    // burst onto a gridWidth x gridHeight grid (sensor orientation), every frame center-cropped
    // by [crop] first. 0 when it can't be created. One thread at a time per pointer.
    external fun nativeZoomBurstCreate(gridWidth: Int, gridHeight: Int, crop: Float): Long
    external fun nativeZoomBurstAddFrame(
        ptr: Long,
        y: ByteBuffer,
        u: ByteBuffer,
        v: ByteBuffer,
        width: Int,
        height: Int,
        yRowStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
    ): Boolean
    // Merged image into [gridOut] (grid size) and [photoOut] (any size, cubic), both turned
    // upright by rotationDegrees; [counts] gets received, merged, left out.
    external fun nativeZoomBurstFinish(ptr: Long, rotationDegrees: Int, gridOut: Bitmap, photoOut: Bitmap, counts: IntArray): Boolean
    external fun nativeZoomBurstRelease(ptr: Long)

    // HDR: MTB alignment + Mertens exposure fusion. All inputs and output share one size.
    external fun nativeFuseExposures(inputs: Array<Bitmap>, out: Bitmap): Boolean

    // Portrait's person-segmentation network (PortraitSegNet.cpp): [model] is the ONNX file's
    // content in a direct buffer. Loaded once; without it nativePortraitBokeh segments with
    // GrabCut alone.
    external fun nativeLoadPortraitModel(model: ByteBuffer): Boolean

    // Portrait's depth network (PortraitDepthNet.cpp, ONNX Runtime), likewise: one file, opened as
    // the photo's (518 px) and the viewfinder's (266 px) session. Without it the blur is uniform.
    external fun nativeLoadPortraitDepthModel(model: ByteBuffer): Boolean

    // Zoom Enhance's upscaler (ZoomEnhanceNet.cpp, ONNX Runtime): [model] is the ONNX file's
    // content in a direct buffer. Loaded once, by the first enhanced photo.
    external fun nativeLoadZoomEnhanceModel(model: ByteBuffer): Boolean

    // Zoom Enhance: [src] resized to inputWidth x inputHeight, upscaled 4x by the network
    // (denoise 0 = weak-denoise weights .. 1 = strong) and resized into [out]. False when no
    // model is loaded or a step fails ([out] may then be half written).
    external fun nativeZoomEnhance(src: Bitmap, inputWidth: Int, inputHeight: Int, denoise: Float, out: Bitmap): Boolean

    // Zoom Enhance backends (ZoomEnhanceBackend ids; zoom::probeBackend): {ok (0/1), ms, cpuMs,
    // maxDiff, meanDiff} for one test tile on [backend] vs the CPU. Needs the model loaded.
    external fun nativeZoomEnhanceProbe(backend: Int): FloatArray

    // The backend nativeZoomEnhance tries first (the CPU redoes a photo if it fails).
    external fun nativeZoomEnhanceSetBackend(backend: Int)

    // The last nativeZoomEnhance run: {backend id it ran on, 1 if the chosen one failed}.
    external fun nativeZoomEnhanceLastRun(): IntArray

    // Portrait's live viewfinder blur: fills [overlay] (same size as the small upright [frame])
    // with the blurred background, alpha = background share (feathered), premultiplied, to be
    // drawn over the camera preview. With [farness] (the farness part of
    // nativePortraitPreviewDepth's result for a recent frame seen the same way up) the blur grows
    // with distance as in the photo; null = the full blur everywhere. With [subject] (its subject
    // part, while the picture has not moved since that frame) that is what stays sharp instead of
    // what the person network marks. False while no model is loaded.
    external fun nativePortraitPreview(
        frame: Bitmap, overlay: Bitmap, strength: Float, farness: FloatArray?, subject: FloatArray?
    ): Boolean

    // What grades the live blur: how far the background of the small upright [frame] is from the
    // subject, as {width, height, values...} ({0, 0} = no usable range), and when [faceBoxes]
    // (head boxes found in this frame, normalized {l, t, r, b, ...}; null = none) is empty or the
    // person network does not mark its main face (a dog's), also what the photo would keep
    // sharp, appended in the same form and followed by its focus (see PreviewDepth.parse).
    // [previousFocus] is that focus from the previous run while the scene is the same, else
    // negative: what is still at that distance stays the subject, so the blur does not jump
    // between two things about as good from one run to the next. Runs both networks (about a
    // second on a Pixel 10 Pro XL). Null without the models or when there is neither.
    external fun nativePortraitPreviewDepth(frame: Bitmap, faceBoxes: FloatArray?, previousFocus: Float): FloatArray?

    // How far the picture moved since the previous call, as a fraction of the frame's long side
    // (the fastest-moving part of the frame, so a person moving in a still room counts).
    // [rgba] is an analysis frame's RGBA_8888 plane (direct buffer); [state] is a FloatArray of
    // FRAME_MOTION_STATE_SIZE that the caller keeps between calls (zeroed = start over).
    // [shift] (2 floats, may be null) receives how far the picture as a whole moved, signed, in
    // long sides (x, y in the frame's orientation; NaN = unknown, e.g. a jump too large to
    // measure): a hand's shake adds up to nothing, a pan adds up (PictureDrift).
    // Returns -1 when there is nothing to compare with (first frame, new size, bad buffer).
    external fun nativeFrameMotion(
        rgba: ByteBuffer, width: Int, height: Int, rowStride: Int, state: FloatArray, shift: FloatArray?,
    ): Float

    const val FRAME_MOTION_STATE_SIZE = 2 + 64 * 64

    // Portrait: subject mask (the network's confirmed by a face; without a face what is at the
    // distance in focus, merged with the network's guess when they fit; else face-seeded
    // GrabCut) + guided-filter matte + lens bokeh (graded by the depth network's distance,
    // else uniform), applied to [bitmap] in place (PortraitEngine.cpp). [faceBoxes] holds
    // normalized (0..1) {left, top, right, bottom} per face (empty = none found); [strength]
    // 1.0 ~ f/2.8 (PortraitAperture); [focusX], [focusY] a held tap, normalized (NaN = none):
    // without a face the subject is what is at that spot's distance.
    // Returns 0 on failure, else bit flags: 1 = done, 2 = the network made the mask,
    // 4 = the blur is graded by depth, 8 = no face, the subject was found by distance
    // (2 | 8 = the network's mask merged with it).
    external fun nativePortraitBokeh(
        bitmap: Bitmap, faceBoxes: FloatArray, strength: Float, focusX: Float, focusY: Float
    ): Int

    // QR codes + EAN/UPC barcodes in [bitmap]. Returns interleaved raw bytes
    // {format0, payload0, format1, payload1, ...} or null; [cornersOut] receives 8
    // normalized floats (4 corners) per code and its size caps the number of codes.
    // Use CodeDecoder rather than calling this directly.
    external fun nativeDecodeCodes(bitmap: Bitmap, cornersOut: FloatArray, tryHarder: Boolean): Array<ByteArray>?

    // Open-palm detector (spread or relaxed fingers) next to the given face. [otherFaces]
    // holds normalized {left, top, right, bottom} per other person, whose skin is ignored.
    // Returns normalized {left, top, right, bottom} or null.
    external fun nativeDetectOpenPalm(
        bitmap: Bitmap,
        faceLeft: Float,
        faceTop: Float,
        faceRight: Float,
        faceBottom: Float,
        otherFaces: FloatArray?,
    ): FloatArray?

    // Scan mode (ScanEngine.cpp). Use DocumentScanner rather than calling these directly.
    // Document outline in [bitmap] (ARGB_8888): TL TR BR BL as x,y normalized 0..1, or null.
    external fun nativeDetectDocument(bitmap: Bitmap): FloatArray?

    // Flattens the outline [cornersPx] (TL TR BR BL, pixels of [src]) into [out], whose size is
    // the page size, and applies the scan look [mode] (ScanFilter.nativeMode).
    external fun nativeWarpDocument(src: Bitmap, cornersPx: FloatArray, out: Bitmap, mode: Int): Boolean
}
