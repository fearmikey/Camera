// HDR exposure fusion. The quarter-size base + full-size detail scheme is adapted from
// @theogatsios's fork (github.com/theogatsios/Camera, commit 71d78c2b).
#include "HdrFusion.hpp"

#include <opencv2/imgproc.hpp>
#include <opencv2/photo.hpp>

namespace hdr {

namespace {

/**
 * Mertens' per-pixel weight of a float RGB frame in [0, 1], as cv::MergeMertens computes it with
 * all three exponents at 1: local contrast (|Laplacian| of gray) x saturation (spread of the
 * channels) x well-exposedness (closeness of each channel to mid-gray).
 */
cv::Mat mertensWeight(const cv::Mat& img) {
    cv::Mat gray;
    cv::cvtColor(img, gray, cv::COLOR_RGB2GRAY);
    cv::Mat contrast;
    cv::Laplacian(gray, contrast, CV_32F);
    contrast = cv::abs(contrast);

    std::vector<cv::Mat> ch;
    cv::split(img, ch);
    const cv::Mat mean = (ch[0] + ch[1] + ch[2]) / 3.0f;
    cv::Mat sat = cv::Mat::zeros(img.size(), CV_32F);
    cv::Mat wellExposed = cv::Mat::ones(img.size(), CV_32F);
    for (const cv::Mat& c : ch) {
        const cv::Mat d = c - mean;
        sat += d.mul(d);
        cv::Mat e = c - 0.5f;
        e = e.mul(e) * (-1.0f / 0.08f);  // exp(-(c - 0.5)^2 / (2 * 0.2^2))
        cv::exp(e, e);
        wellExposed = wellExposed.mul(e);
    }
    cv::sqrt(sat, sat);
    return contrast.mul(sat).mul(wellExposed) + 1e-12f;
}

/**
 * acc += w * (src * scale - up), per pixel and channel, in one pass without temporary images:
 * adds one frame's Laplacian detail at one pyramid level, weighted.
 */
template <typename T>
void accumulateDetail(const cv::Mat& src, float scale, const cv::Mat& up, const cv::Mat& w, cv::Mat& acc) {
    cv::parallel_for_(cv::Range(0, src.rows), [&](const cv::Range& rows) {
        for (int y = rows.start; y < rows.end; ++y) {
            const T* s = src.ptr<T>(y);
            const float* u = up.ptr<float>(y);
            const float* k = w.ptr<float>(y);
            float* a = acc.ptr<float>(y);
            for (int x = 0; x < src.cols; ++x) {
                const float kx = k[x];
                const int i = 3 * x;
                a[i] += kx * (static_cast<float>(s[i]) * scale - u[i]);
                a[i + 1] += kx * (static_cast<float>(s[i + 1]) * scale - u[i + 1]);
                a[i + 2] += kx * (static_cast<float>(s[i + 2]) * scale - u[i + 2]);
            }
        }
    });
}

}  // namespace

void alignToMiddle(std::vector<cv::Mat>& rgb8) {
    const size_t ref = rgb8.size() / 2;
    cv::Mat refGray;
    cv::cvtColor(rgb8[ref], refGray, cv::COLOR_RGB2GRAY);
    cv::Ptr<cv::AlignMTB> mtb = cv::createAlignMTB(6, 4, false);
    for (size_t i = 0; i < rgb8.size(); ++i) {
        if (i == ref) continue;
        cv::Mat gray;
        cv::cvtColor(rgb8[i], gray, cv::COLOR_RGB2GRAY);
        const cv::Point shift = mtb->calculateShift(refGray, gray);
        if (shift == cv::Point(0, 0)) continue;
        const cv::Mat m = (cv::Mat_<double>(2, 3) << 1, 0, shift.x, 0, 1, shift.y);
        cv::Mat moved;
        cv::warpAffine(rgb8[i], moved, m, rgb8[i].size(), cv::INTER_NEAREST, cv::BORDER_REPLICATE);
        rgb8[i] = moved;
    }
}

cv::Mat fuseFast(const std::vector<cv::Mat>& rgb8) {
    CV_Assert(rgb8.size() >= 2);
    const size_t n = rgb8.size();
    const cv::Size s0 = rgb8[0].size();
    for (const cv::Mat& f : rgb8) CV_Assert(f.type() == CV_8UC3 && f.size() == s0);

    // Gaussian levels 1 (half size) and 2 (quarter size) of every frame, as float in [0, 1].
    std::vector<cv::Mat> g1(n), g2(n), g2x255(n);
    for (size_t i = 0; i < n; ++i) {
        cv::Mat half8;
        cv::pyrDown(rgb8[i], half8);
        half8.convertTo(g1[i], CV_32FC3, 1.0 / 255.0);
        cv::pyrDown(g1[i], g2[i]);
        g2x255[i] = g2[i] * 255.0f;  // MergeMertens divides by 255
    }
    const cv::Size s1 = g1[0].size();

    // Coarse levels: full Mertens at quarter size.
    cv::Mat base;
    cv::createMergeMertens(1.0f, 1.0f, 1.0f)->process(g2x255, base);
    g2x255.clear();

    // The same per-frame weights at quarter size, normalized, for the finer levels.
    std::vector<cv::Mat> w2(n);
    cv::Mat total = cv::Mat::zeros(g2[0].size(), CV_32F);
    for (size_t i = 0; i < n; ++i) {
        w2[i] = mertensWeight(g2[i]);
        total += w2[i];
    }
    for (cv::Mat& w : w2) w /= total;

    // Level 1 (half size): base upsampled + every frame's half-size detail, weighted.
    cv::Mat r1;
    cv::pyrUp(base, r1, s1);
    base.release();
    std::vector<cv::Mat> w1(n);
    for (size_t i = 0; i < n; ++i) {
        cv::Mat up;
        cv::pyrUp(g2[i], up, s1);
        cv::pyrUp(w2[i], w1[i], s1);
        accumulateDetail<float>(g1[i], 1.0f, up, w1[i], r1);
    }
    g2.clear();
    w2.clear();

    // Level 0 (full size), one frame at a time to keep memory down.
    cv::Mat r0;
    cv::pyrUp(r1, r0, s0);
    r1.release();
    for (size_t i = 0; i < n; ++i) {
        cv::Mat up, w0;
        cv::pyrUp(g1[i], up, s0);
        cv::pyrUp(w1[i], w0, s0);
        g1[i].release();
        w1[i].release();
        accumulateDetail<uchar>(rgb8[i], 1.0f / 255.0f, up, w0, r0);
    }
    return r0;
}

}  // namespace hdr
