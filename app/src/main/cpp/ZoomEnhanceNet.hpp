// Zoom Enhance: AI upscaling for photos taken at high digital zoom, like Pixel's Super Res
// Zoom. The network is Real-ESRGAN's general x4v3 (SRVGGNetCompact, BSD-3-Clause; see
// NOTICE.txt in app/src/main/assets/models), shipped as realesr_general_x4v3_dni.onnx: the
// strong-denoise and the weak-denoise ("wdn") weights in one graph, blended per run by a
// denoise strength (upstream's deep network interpolation; tools/zoom-enhance/export_dni.py
// builds the file). Run with ONNX Runtime (MIT) like Portrait's depth network.
//
// A photo zoomed past a lens holds less detail than its pixel count: the camera stretched a
// crop of the sensor to full size. enhance() shrinks it back to (at most) that detail, lets
// the network rebuild it 4x larger, and resizes the result to the photo's size.
//
// Like PortraitDepthNet.cpp this has no JNI/Android headers. All functions are thread-safe
// (one run at a time).
#pragma once

#include <opencv2/core.hpp>

#include <cstddef>

namespace zoom {

// Loads the ONNX model from memory (the caller keeps ownership of the bytes; ONNX Runtime
// copies what it needs). Returns false, leaving any previously loaded model in place, when it
// cannot be loaded or is not the expected graph ("input" + "denoise" -> "output").
bool loadEnhanceModel(const char* data, size_t size);

bool enhanceModelLoaded();

struct Stats {
    int tiles = 0;
    double networkMs = 0;
    double totalMs = 0;
};

// Upscales [rgba] (CV_8UC4) into [dst] (CV_8UC4, already sized: normally the photo's own
// size): [rgba] is first resized to [input] (the network's input; at least 8 x 8), the
// network makes it 4x larger, and that is resized to [dst]'s size. [denoise] is 0 (the
// weak-denoise weights: keeps grain and fine texture) to 1 (the strong-denoise weights:
// smoother). False, with [dst] possibly half written, when no model is loaded or a step fails.
bool enhance(const cv::Mat& rgba, cv::Size input, float denoise, cv::Mat& dst, Stats* stats = nullptr);

}  // namespace zoom
