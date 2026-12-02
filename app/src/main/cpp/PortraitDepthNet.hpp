// Depth estimation for Portrait: MiDaS v2.1 small
// (app/src/main/assets/models/midas_v21_small_256.onnx, MIT) run with OpenCV's DNN module. Its
// relative depth grades the background blur by distance in PortraitEngine.cpp (see
// renderBokeh's disparity).
//
// Like PortraitEngine.cpp this has no JNI/Android headers, so tools/portrait-harness builds
// it on a desktop too. All functions are thread-safe.
#pragma once

#include <opencv2/core.hpp>

#include <cstddef>

namespace portrait {

// Loads the ONNX model from memory (the caller keeps ownership of the bytes). Returns false,
// leaving any previously loaded model in place, when it cannot be parsed.
bool loadDepthModel(const char* data, size_t size);

bool depthModelLoaded();

// Relative inverse depth of an RGBA (CV_8UC4) image at the network's own resolution (CV_32F):
// larger = nearer, in an arbitrary scale and offset that differ from image to image, so only
// comparisons within one result mean anything. The whole frame is squeezed into the network's
// square input. Empty when no model is loaded or inference fails.
cv::Mat relativeDisparity(const cv::Mat& rgba);

}  // namespace portrait
