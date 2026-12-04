// Depth estimation for Portrait: Depth Anything V2 Small (Apache-2.0; see NOTICE.txt in
// app/src/main/assets/models), the upstream ONNX file depth_anything_v2_small.onnx run with
// ONNX Runtime (MIT). The one file is opened twice, with its free input size fixed at 518 x 518
// for photos and at 266 x 266 (about 4x faster) for the viewfinder's live blur. Its relative
// depth grades the background blur by distance in PortraitEngine.cpp (see renderBokeh's
// disparity) and, without a face, decides what the subject is. Each session has its own lock,
// so a viewfinder run does not hold up a photo.
//
// Like PortraitEngine.cpp this has no JNI/Android headers, so tools/portrait-harness builds
// it on a desktop too (against a desktop ONNX Runtime). All functions are thread-safe.
#pragma once

#include <opencv2/core.hpp>

#include <cstddef>

namespace portrait {

// Loads the ONNX model from memory (the caller keeps ownership of the bytes; ONNX Runtime
// copies what it needs) as both the photo's and the viewfinder's session. Returns false,
// leaving any previously loaded sessions in place, when it cannot be loaded.
bool loadDepthModel(const char* data, size_t size);

bool depthModelLoaded();

// Relative inverse depth of an RGBA (CV_8UC4) image at the network's own resolution (CV_32F):
// larger = nearer, in an arbitrary scale and offset that differ from image to image, so only
// comparisons within one result mean anything. The whole frame is squeezed into the network's
// square input. Empty when no model is loaded or inference fails.
cv::Mat relativeDisparity(const cv::Mat& rgba);

// The same from the viewfinder's session (266 px: coarser, about 4x faster).
cv::Mat previewDisparity(const cv::Mat& rgba);

}  // namespace portrait
