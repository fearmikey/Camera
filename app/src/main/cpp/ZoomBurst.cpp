// Zoom burst: multi-frame super-resolution merge. See ZoomBurst.hpp.

#include "ZoomBurst.hpp"

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <chrono>
#include <cmath>

namespace zoomsr {
namespace {

double millisSince(std::chrono::steady_clock::time_point start) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start).count();
}

// aligned(x) = img(x - shift), edges replicated (the size never changes).
cv::Mat shifted(const cv::Mat& img, const cv::Point2d& shift, int interpolation) {
    if (std::abs(shift.x) < 0.01 && std::abs(shift.y) < 0.01) return img;
    cv::Mat m = (cv::Mat_<double>(2, 3) << 1, 0, shift.x, 0, 1, shift.y);
    cv::Mat out;
    cv::warpAffine(img, out, m, img.size(), interpolation, cv::BORDER_REFLECT);
    return out;
}

// Mean absolute difference between [ref] (a window at [center]) and [luma] shifted by [t].
double windowError(const cv::Mat& luma, const cv::Mat& ref, const cv::Point2f& center, const cv::Point2d& t) {
    cv::Mat patch;
    cv::getRectSubPix(luma, ref.size(),
                      cv::Point2f(center.x - static_cast<float>(t.x), center.y - static_cast<float>(t.y)), patch, CV_32F);
    return cv::norm(patch, ref, cv::NORM_L1) / static_cast<double>(ref.total());
}

// Largest length <= n that the DFT handles fast (phase correlation of awkward sizes, e.g. a
// prime, took several times longer).
int fastDftLength(int n) {
    for (int k = n; k > 16; --k) {
        if (cv::getOptimalDFTSize(k) == k) return k;
    }
    return n;
}

// The middle [size] of [img].
cv::Mat middle(const cv::Mat& img, cv::Size size) {
    return img(cv::Rect((img.cols - size.width) / 2, (img.rows - size.height) / 2, size.width, size.height));
}

}  // namespace

BurstMerger::BurstMerger(cv::Size grid, double crop, double sharpen)
    : grid_(grid), crop_(std::max(crop, 1.0)), sharpen_(std::max(sharpen, 0.0)) {
    // The whole-frame shift is measured on at most kAlignPixels (a 2 MP grid at 0.7x), in a
    // window of DFT-friendly size that covers nearly all of it.
    alignScale_ = std::min(1.0, std::sqrt(kAlignPixels / (static_cast<double>(grid_.width) * grid_.height)));
    scaledSize_ = cv::Size(std::max(16, static_cast<int>(std::lround(grid_.width * alignScale_))),
                           std::max(16, static_cast<int>(std::lround(grid_.height * alignScale_))));
    alignSize_ = cv::Size(fastDftLength(scaledSize_.width), fastDftLength(scaledSize_.height));
    cv::createHanningWindow(hannAlign_, alignSize_, CV_32F);
}

bool BurstMerger::addFrame(const cv::Mat& rgb) {
    if (rgb.empty() || rgb.type() != CV_8UC3 || rgb.cols < 16 || rgb.rows < 16) return false;
    if (static_cast<int>(frames_.size()) >= kMaxFrames) return false;
    const auto start = std::chrono::steady_clock::now();
    // Zoom past the camera's own range: only the middle of the frame is kept.
    cv::Mat src = rgb;
    if (crop_ > 1.0) {
        const int w = std::max(8, static_cast<int>(std::lround(rgb.cols / crop_)));
        const int h = std::max(8, static_cast<int>(std::lround(rgb.rows / crop_)));
        src = rgb(cv::Rect((rgb.cols - w) / 2, (rgb.rows - h) / 2, w, h));
    }
    frames_.push_back(src.clone());
    ++stats_.received;
    stats_.prepareMs += millisSince(start);
    return true;
}

BurstMerger::Frame BurstMerger::prepare(const cv::Mat& src) const {
    Frame f;
    if (src.size() == grid_) {
        f.rgb = src;
    } else {
        // Shrinking keeps everything the frame holds (the grid has room for twice the real
        // detail); a frame smaller than the grid (the camera's stream at about the crop's own
        // resolution) is interpolated onto it.
        const bool shrink = src.cols >= grid_.width && src.rows >= grid_.height;
        cv::resize(src, f.rgb, grid_, 0, 0, shrink ? cv::INTER_AREA : cv::INTER_CUBIC);
    }
    cv::Mat y8, scaled;
    cv::cvtColor(f.rgb, y8, cv::COLOR_RGB2GRAY);
    y8.convertTo(f.luma, CV_32F);
    if (scaledSize_ == grid_) {
        scaled = f.luma;
    } else {
        cv::resize(f.luma, scaled, scaledSize_, 0, 0, cv::INTER_AREA);
    }
    f.align = middle(scaled, alignSize_).clone();
    cv::Mat small;
    cv::resize(y8, small, cv::Size(grid_.width / kCoarseScale, grid_.height / kCoarseScale), 0, 0, cv::INTER_AREA);
    cv::resize(y8, f.cmp, cv::Size(grid_.width / 2, grid_.height / 2), 0, 0, cv::INTER_AREA);
    f.sharpness = night::sharpness(small);
    return f;
}

void BurstMerger::setReference(const Frame& ref) {
    ref_ = ref;
    // Big grids are measured at a reduced scale first; the middle of the frame at full
    // resolution (as many pixels) then refines the shift.
    if (alignScale_ < 1.0) {
        refineCenter_ = cv::Point2f(grid_.width / 2.0f, grid_.height / 2.0f);
        cv::getRectSubPix(ref.luma, alignSize_, refineCenter_, refRefine_, CV_32F);
    }
    robust_.add(ref.rgb, cv::Mat());
    ++stats_.merged;
}

bool BurstMerger::alignShift(const Frame& f, cv::Point2d& shift) const {
    // Whole frame first: phase correlation over (nearly) the entire reduced frame. Small
    // patches locked onto repeating patterns (columns, tiles) a period off in the harness, and
    // with a little roll each patch only knows its own corner; the whole frame takes shake of
    // tens of grid pixels at high zoom too. Both signs are checked against the reference.
    const cv::Point2d pc = cv::phaseCorrelate(ref_.align, f.align, hannAlign_);
    auto err = [&](const cv::Point2d& t) {
        cv::Mat moved = shifted(f.align, t, cv::INTER_LINEAR);
        const int mx = std::max(1, f.align.cols / 8), my = std::max(1, f.align.rows / 8);
        const cv::Rect inner(mx, my, f.align.cols - 2 * mx, f.align.rows - 2 * my);
        return cv::norm(moved(inner), ref_.align(inner), cv::NORM_L1);
    };
    cv::Point2d coarse(0, 0);
    double best = err(coarse);
    for (const cv::Point2d& cand : {pc, -pc}) {
        const double e = err(cand);
        if (e < best) {
            best = e;
            coarse = cand;
        }
    }
    coarse *= 1.0 / alignScale_;
    if (std::abs(coarse.x) > kMaxShiftShare * grid_.width || std::abs(coarse.y) > kMaxShiftShare * grid_.height) {
        return false;
    }
    shift = coarse;
    if (alignScale_ < 1.0) {
        // Full resolution in the middle of the frame, around the whole-frame shift; a jump
        // larger than the reduced scale's pixel is a repeating pattern or something moving.
        cv::Mat window;
        cv::getRectSubPix(f.luma, alignSize_,
                          cv::Point2f(refineCenter_.x - static_cast<float>(coarse.x), refineCenter_.y - static_cast<float>(coarse.y)),
                          window, CV_32F);
        const cv::Point2d d = cv::phaseCorrelate(refRefine_, window, hannAlign_);
        const double maxJump = 1.5 / alignScale_;
        if (std::abs(d.x) <= maxJump && std::abs(d.y) <= maxJump) {
            double bestErr = windowError(f.luma, refRefine_, refineCenter_, coarse);
            for (const cv::Point2d& cand : {coarse + d, coarse - d}) {
                const double e = windowError(f.luma, refRefine_, refineCenter_, cand);
                if (e < bestErr) {
                    bestErr = e;
                    shift = cand;
                }
            }
        }
    }
    return true;
}

void BurstMerger::mergeFrame(const Frame& f) {
    const auto start = std::chrono::steady_clock::now();
    if (ref_.sharpness > 0 && f.sharpness < kMinSharpness * ref_.sharpness) {
        ++stats_.leftOut;  // shaken during its exposure: alignment can't undo blur
        return;
    }
    cv::Point2d shift;
    if (!alignShift(f, shift)) {
        ++stats_.leftOut;
        return;
    }
    const cv::Mat alignedCmp = shifted(f.cmp, shift * 0.5, cv::INTER_LINEAR);
    const night::Match match = night::matchWeights(ref_.cmp, alignedCmp);
    stats_.alignMs += millisSince(start);
    if (match.meanWeight < night::kMinMeanWeight) {
        ++stats_.leftOut;
        return;
    }
    const auto mergeStart = std::chrono::steady_clock::now();
    // Lanczos keeps more of the frame's fine detail through the sub-pixel warp than cubic.
    robust_.add(shifted(f.rgb, shift, cv::INTER_LANCZOS4), match.weights);
    ++stats_.merged;
    stats_.mergeMs += millisSince(mergeStart);
}

bool BurstMerger::finish(cv::Mat& out) {
    if (frames_.empty()) return false;
    auto start = std::chrono::steady_clock::now();
    // The reference: the sharpest of the first few frames (as in the Night merge).
    const int candidates = std::min(static_cast<int>(frames_.size()), night::kReferenceCandidates);
    std::vector<Frame> first;
    size_t best = 0;
    for (int i = 0; i < candidates; ++i) {
        first.push_back(prepare(frames_[i]));
        if (first.back().sharpness > first[best].sharpness) best = first.size() - 1;
    }
    stats_.prepareMs += millisSince(start);
    setReference(first[best]);
    for (size_t i = 0; i < first.size(); ++i) {
        if (i != best) mergeFrame(first[i]);
    }
    first.clear();
    for (size_t i = candidates; i < frames_.size(); ++i) {
        start = std::chrono::steady_clock::now();
        const Frame f = prepare(frames_[i]);
        stats_.prepareMs += millisSince(start);
        mergeFrame(f);
        frames_[i].release();
    }
    frames_.clear();
    ref_ = Frame();
    start = std::chrono::steady_clock::now();
    const int n = stats_.merged;
    cv::Mat mean;
    robust_.frameSum().convertTo(mean, CV_32FC3, 1.0 / n);
    // The average of sub-pixel-warped frames is slightly soft (interpolation, residual
    // misalignment): one unsharp mask on the merged image (a single frame keeps its own look).
    if (n > 1 && sharpen_ > 0) {
        cv::Mat blur;
        cv::GaussianBlur(mean, blur, cv::Size(0, 0), kSharpenSigma);
        cv::addWeighted(mean, 1.0 + sharpen_, blur, -sharpen_, 0.0, mean);
    }
    mean.convertTo(out, CV_8UC3);  // saturates
    stats_.finishMs = millisSince(start);
    return true;
}

}  // namespace zoomsr
