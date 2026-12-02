// Person segmentation for Portrait: the PP-HumanSeg network from the OpenCV Zoo
// (app/src/main/assets/models/human_segmentation_pphumanseg_2023mar.onnx, Apache-2.0) run with
// OpenCV's DNN module. Its low-resolution person probability replaces the GrabCut subject
// mask in PortraitEngine.cpp (see renderBokeh's subjectProb).
//
// Like PortraitEngine.cpp this has no JNI/Android headers, so tools/portrait-harness builds
// it on a desktop too. All functions are thread-safe.
#pragma once

#include <opencv2/core.hpp>

#include <cstddef>

namespace portrait {

// Loads the ONNX model from memory (the caller keeps ownership of the bytes). Returns false,
// leaving any previously loaded model in place, when it cannot be parsed.
bool loadSegmentationModel(const char* data, size_t size);

bool segmentationModelLoaded();

// Probability (CV_32F, 0..1, at the network's own resolution) that each pixel of an RGBA
// (CV_8UC4) image shows a person; the whole frame is squeezed into the network's square
// input. Empty when no model is loaded or inference fails.
cv::Mat personProbability(const cv::Mat& rgba);

}  // namespace portrait
