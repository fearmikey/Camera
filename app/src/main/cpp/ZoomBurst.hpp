// Zoom burst: multi-frame super-resolution for photos taken far past a lens (Zoom Enhance).
//
// Past a lens the camera crops the sensor and stretches the crop, so one frame holds only
// about 1/digitalZoom of its width in real detail, plus noise, demosaicing loss and aliasing. A
// handheld burst samples the scene at slightly different sub-pixel offsets in every frame
// (hand tremor), so frames aligned to sub-pixel precision and averaged on a finer grid hold
// more real detail than one, with a fraction of the noise (the idea behind Pixel's Super Res
// Zoom). The merge reuses the Night merge's robustness (NightMerge.hpp): the sharpest of the
// first frames is the reference, much blurrier frames are left out and every region of a frame
// is weighted by how well it matches the reference, so moving things don't ghost.
//
// addFrame() only keeps a copy of each frame (the camera's stream is about the merge grid's
// size, at most ~2 MP), so the camera is free as soon as the burst is in; finish() aligns
// and merges them, off the camera thread.
//
// No JNI/Android headers (like NightMerge.cpp): tools/zoom-burst-harness builds this file.
#pragma once

#include "NightMerge.hpp"

#include <opencv2/core.hpp>

#include <vector>

namespace zoomsr {

/** The merge grid holds up to this many times the real detail of one frame (per side). */
constexpr double kGridScale = 2.0;
/** Sharpness is measured at 1/kCoarseScale of the grid. */
constexpr int kCoarseScale = 4;
/** The whole-frame shift is measured on at most this many pixels. */
constexpr double kAlignPixels = 300000.0;
/** A frame shifted by more than this share of the grid's width (height) is left out. */
constexpr double kMaxShiftShare = 0.15;
/** Most frames merged (night::RobustSum's 16-bit sums hold 16). */
constexpr int kMaxFrames = 16;
/** A frame with less than this share of the reference's sharpness is left out. */
constexpr double kMinSharpness = 0.6;
/** Unsharp mask after the merge: the average of interpolated frames is a little soft. */
constexpr double kSharpenSigma = 1.0;
constexpr double kSharpenAmount = 0.6;

struct Stats {
    int received = 0;
    int merged = 0;
    int leftOut = 0;
    double prepareMs = 0;  // copies, resize to the grid, luma
    double alignMs = 0;    // whole-frame + refined shift, region weights
    double mergeMs = 0;    // warps and sums
    double finishMs = 0;   // mean and sharpening
};

class BurstMerger {
public:
    // [grid]: the merge size (the caller's plan: real detail x kGridScale, within a pixel cap).
    // [crop] >= 1: the frames are first center-cropped by this factor (zoom past what the
    // camera's own zoom reaches; 1 = the whole frame). [sharpen]: the unsharp mask's amount
    // after the merge (the desktop harness tunes it).
    BurstMerger(cv::Size grid, double crop = 1.0, double sharpen = kSharpenAmount);

    // Keeps a copy of one frame (CV_8UC3 RGB, any size; all frames of a burst have one size).
    // False when the frame can't be used (wrong type, too small) or kMaxFrames are in.
    bool addFrame(const cv::Mat& rgb);

    // Aligns and merges the frames: the merged image at the grid size (CV_8UC3), sharpened.
    // False when no frame arrived. Releases the frames and sums.
    bool finish(cv::Mat& out);

    const Stats& stats() const { return stats_; }
    cv::Size grid() const { return grid_; }

private:
    struct Frame {
        cv::Mat rgb;    // CV_8UC3 at the grid size
        cv::Mat luma;   // CV_32F at the grid size
        cv::Mat align;  // CV_32F at alignSize_ (whole-frame shift)
        cv::Mat cmp;    // CV_8UC1 at 1/2 (region weights)
        double sharpness = 0;
    };

    Frame prepare(const cv::Mat& src) const;
    void setReference(const Frame& ref);
    void mergeFrame(const Frame& f);
    bool alignShift(const Frame& f, cv::Point2d& shift) const;

    cv::Size grid_;
    double crop_;
    double sharpen_;
    std::vector<cv::Mat> frames_;  // the burst as it arrived (cropped), until finish()
    Frame ref_;
    double alignScale_ = 1.0;
    cv::Size scaledSize_;  // the grid at alignScale_
    cv::Size alignSize_;   // its middle, of DFT-friendly size
    cv::Mat hannAlign_;
    cv::Point2f refineCenter_;
    cv::Mat refRefine_;  // CV_32F: the middle of the reference at full resolution (big grids)
    night::RobustSum robust_;
    Stats stats_;
};

}  // namespace zoomsr
