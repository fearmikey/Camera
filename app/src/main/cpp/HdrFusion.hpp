// HDR exposure fusion (used by NativeVisionBridge.nativeFuseExposures in vision_jni.cpp).
// Free of JNI/Android headers so tools/hdr-harness can build and time it on a desktop.
#pragma once

#include <opencv2/core.hpp>

#include <vector>

namespace hdr {

/**
 * Aligns every frame to the middle exposure with whole-pixel MTB shifts, in place, keeping the
 * full size: edges a shift uncovers repeat their border pixels instead of being cropped away.
 * (AlignMTB with cut = true cropped the frames by the shift, so with any hand movement the fused
 * image came out a pixel or two smaller than the output bitmap and the fusion failed.)
 */
void alignToMiddle(std::vector<cv::Mat>& rgb8);

/**
 * Fast Mertens exposure fusion of aligned, equally sized CV_8UC3 frames (any order). Returns
 * CV_32FC3 in about [0, 1], the same range as cv::MergeMertens.
 *
 * Full Mertens builds a Laplacian pyramid of every frame at full size, which is most of its
 * time and memory. Here Mertens runs on quarter-size frames for the base (which exposure lights
 * each area: the coarse levels), and only the two finest Laplacian levels, the full-resolution
 * detail, are blended at half and full size with the quarter-size weights smoothly upsampled.
 */
cv::Mat fuseFast(const std::vector<cv::Mat>& rgb8);

}  // namespace hdr
