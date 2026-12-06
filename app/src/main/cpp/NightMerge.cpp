// Night merge quality: which burst frame is the reference, which frames are left out, and a
// merge that weights each region of a frame by how well it matches the reference. See
// NightMerge.hpp.

#include "NightMerge.hpp"

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cmath>
#include <vector>

namespace night {
namespace {

// Median of a CV_32F image (approximate: on a subsample of at most ~64k pixels).
double approxMedian(const cv::Mat& m) {
    std::vector<float> v;
    const int step = std::max(1, static_cast<int>(std::sqrt(static_cast<double>(m.total()) / 65536.0)));
    v.reserve(m.total() / (step * step) + 1);
    for (int r = 0; r < m.rows; r += step) {
        const auto* p = m.ptr<float>(r);
        for (int c = 0; c < m.cols; c += step) v.push_back(p[c]);
    }
    if (v.empty()) return 0.0;
    auto mid = v.begin() + static_cast<long>(v.size() / 2);
    std::nth_element(v.begin(), mid, v.end());
    return *mid;
}

}  // namespace

double sharpness(const cv::Mat& small) {
    CV_Assert(small.type() == CV_8UC1 && !small.empty());
    // A light blur first: in a dark frame the Laplacian of the raw pixels is mostly noise,
    // which is about the same in every frame and would hide the difference that shake makes.
    cv::Mat blurred, lap;
    cv::GaussianBlur(small, blurred, cv::Size(0, 0), kSharpnessBlurSigma);
    cv::Laplacian(blurred, lap, CV_32F, 3);
    cv::Scalar mean, stddev;
    cv::meanStdDev(lap, mean, stddev);
    return stddev[0] * stddev[0];
}

Match matchWeights(const cv::Mat& refSmall, const cv::Mat& alignedSmall) {
    CV_Assert(refSmall.type() == CV_8UC1 && alignedSmall.type() == CV_8UC1 && refSmall.size() == alignedSmall.size());
    Match match;
    cv::Mat a, b, diff;
    refSmall.convertTo(a, CV_32F);
    alignedSmall.convertTo(b, CV_32F);
    cv::absdiff(a, b, diff);
    // Mean difference over a tile around each pixel (kTile small pixels = 4x that at full size).
    cv::Mat local;
    cv::boxFilter(diff, local, CV_32F, cv::Size(kTile, kTile));
    // What a well-aligned region differs by (noise between the two frames): the typical tile,
    // since most of a handheld frame is static and aligned. Never below kNoiseFloor levels.
    match.noise = std::max(approxMedian(local), kNoiseFloor);
    const float lo = static_cast<float>(kAcceptNoise * match.noise);
    const float hi = static_cast<float>(kRejectNoise * match.noise);
    match.weights.create(local.size(), CV_8UC1);
    double sum = 0.0;
    for (int r = 0; r < local.rows; ++r) {
        const auto* d = local.ptr<float>(r);
        auto* w = match.weights.ptr<uint8_t>(r);
        for (int c = 0; c < local.cols; ++c) {
            // Full weight up to lo, none from hi, linear in between.
            const float t = std::clamp((hi - d[c]) / (hi - lo), 0.f, 1.f);
            w[c] = static_cast<uint8_t>(std::lround(t * kWeightOne));
            sum += t;
        }
    }
    match.meanWeight = sum / static_cast<double>(local.total());
    return match;
}

void RobustSum::add(const cv::Mat& rgb, const cv::Mat& smallWeights) {
    CV_Assert(rgb.type() == CV_8UC3 && !rgb.empty());
    if (frames_ >= kMaxFrames) return;  // the 16-bit sums are full
    if (sum_.empty()) {
        sum_ = cv::Mat::zeros(rgb.size(), CV_16UC3);
        weight_ = cv::Mat::zeros(rgb.size(), CV_16UC1);
    }
    CV_Assert(rgb.size() == sum_.size());
    cv::Mat w;
    if (!smallWeights.empty()) cv::resize(smallWeights, w, rgb.size(), 0, 0, cv::INTER_LINEAR);
    cv::parallel_for_(cv::Range(0, rgb.rows), [&](const cv::Range& range) {
        for (int r = range.start; r < range.end; ++r) {
            const auto* src = rgb.ptr<uint8_t>(r);
            const auto* wr = w.empty() ? nullptr : w.ptr<uint8_t>(r);
            auto* dst = sum_.ptr<uint16_t>(r);
            auto* ws = weight_.ptr<uint16_t>(r);
            for (int c = 0; c < rgb.cols; ++c, src += 3, dst += 3) {
                const int k = wr ? wr[c] : kWeightOne;
                if (k == 0) continue;
                dst[0] = static_cast<uint16_t>(dst[0] + k * src[0]);
                dst[1] = static_cast<uint16_t>(dst[1] + k * src[1]);
                dst[2] = static_cast<uint16_t>(dst[2] + k * src[2]);
                ws[c] = static_cast<uint16_t>(ws[c] + k);
            }
        }
    });
    ++frames_;
}

cv::Mat RobustSum::frameSum() {
    cv::Mat out(sum_.size(), CV_16UC3);
    const int n = frames_;
    cv::parallel_for_(cv::Range(0, sum_.rows), [&](const cv::Range& range) {
        for (int r = range.start; r < range.end; ++r) {
            const auto* s = sum_.ptr<uint16_t>(r);
            const auto* ws = weight_.ptr<uint16_t>(r);
            auto* d = out.ptr<uint16_t>(r);
            for (int c = 0; c < sum_.cols; ++c, s += 3, d += 3) {
                // The reference always has full weight, so ws > 0.
                const double scale = static_cast<double>(n) / std::max<int>(ws[c], 1);
                for (int k = 0; k < 3; ++k) d[k] = static_cast<uint16_t>(std::lround(s[k] * scale));
            }
        }
    });
    sum_.release();
    weight_.release();
    return out;
}

}  // namespace night
