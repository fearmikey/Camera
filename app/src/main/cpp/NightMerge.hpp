// Night merge quality (Night mode and Auto Night; Long exposure keeps its plain mean, where
// motion blur is the point). A handheld burst has frames smeared by shake and regions that
// do not line up after the whole-frame shift (hand rotation, things that moved). Averaging all
// of them equally, as before, blurs and doubles every edge. Here:
//  - the sharpest of the first few frames is the reference (sharpness());
//  - a frame much blurrier than the reference is left out;
//  - every other frame is merged with a weight per region (matchWeights(): full where it
//    matches the reference within the noise, none where it clearly differs), so a misaligned
//    or moving region keeps the reference's content instead of a ghost (RobustSum).
// Weights are 0..kWeightOne integers so the merge stays in 16-bit sums (memory as before).
//
// No JNI/Android headers (like PortraitEngine.cpp), so a desktop harness can build it.
#pragma once

#include <opencv2/core.hpp>

namespace night {

/** Full weight of a frame region; a frame's per-pixel weight is 0..kWeightOne. */
constexpr int kWeightOne = 16;
/** Side of the region compared with the reference, in 1/4-scale pixels (32 px at full size). */
constexpr int kTile = 8;
/** Typical tile difference (of a well-aligned region) below which a region gets full weight... */
constexpr double kAcceptNoise = 1.5;
/** ...and from which it gets none. */
constexpr double kRejectNoise = 3.0;
/** Smallest assumed noise between two frames, in 8-bit levels of the 1/4-scale luma. */
constexpr double kNoiseFloor = 0.5;
/** Gaussian blur before measuring sharpness (1/4-scale pixels). */
constexpr double kSharpnessBlurSigma = 1.0;
/** A frame with less than this share of the reference's sharpness is left out. */
constexpr double kMinSharpness = 0.7;
/** A frame whose regions match the reference less than this on average is left out. */
constexpr double kMinMeanWeight = 0.35;
/** Most frames RobustSum holds (16 x 255 x 16 fits a 16-bit sum); later ones are ignored. */
constexpr int kMaxFrames = 16;
/** The reference is the sharpest of this many first frames. */
constexpr int kReferenceCandidates = 3;

// Detail of a frame from its 1/4-scale luma (CV_8UC1): the variance of the Laplacian of a
// lightly blurred copy. Only comparisons between frames of one burst mean anything.
double sharpness(const cv::Mat& small);

struct Match {
    cv::Mat weights;          // CV_8UC1 at the 1/4-scale size, 0..kWeightOne
    double meanWeight = 0.0;  // 0..1
    double noise = 0.0;       // typical tile difference, 8-bit levels
};

// How well each region of [alignedSmall] (a frame's 1/4-scale luma after alignment) matches
// [refSmall] (the reference's).
Match matchWeights(const cv::Mat& refSmall, const cv::Mat& alignedSmall);

// Weighted per-pixel sum of 8-bit RGB frames (CV_16UC3 sums, CV_16UC1 weights; up to 16 frames
// at full weight).
class RobustSum {
public:
    // Adds an aligned frame with per-pixel weights from [smallWeights] (CV_8UC1, any size,
    // resized to the frame's), or full weight everywhere when empty (the reference).
    void add(const cv::Mat& rgb, const cv::Mat& smallWeights);
    int frames() const { return frames_; }
    bool empty() const { return frames_ == 0; }
    // The weighted mean x frames(), as the CV_16UC3 frame sum the Night tone map expects.
    // Releases the sums.
    cv::Mat frameSum();

private:
    cv::Mat sum_;
    cv::Mat weight_;
    int frames_ = 0;
};

}  // namespace night
