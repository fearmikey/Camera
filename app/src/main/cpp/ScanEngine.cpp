// Scan mode: document outline, perspective flattening and the scanned look (ScanEngine.hpp).
// Adapted from @theogatsios's fork (github.com/theogatsios/Camera, GPL-3.0-or-later).
#include "ScanEngine.hpp"

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cfloat>
#include <vector>

namespace scan {

namespace {

/** Corners in the order TL, TR, BR, BL (by x+y and x-y, robust for any convex quad). */
std::array<cv::Point2f, 4> orderCorners(const std::vector<cv::Point2f>& p) {
    std::array<cv::Point2f, 4> o{};
    float minSum = FLT_MAX, maxSum = -FLT_MAX, minDiff = FLT_MAX, maxDiff = -FLT_MAX;
    for (const auto& q : p) {
        const float s = q.x + q.y, d = q.x - q.y;
        if (s < minSum) { minSum = s; o[0] = q; }
        if (s > maxSum) { maxSum = s; o[2] = q; }
        if (d > maxDiff) { maxDiff = d; o[1] = q; }
        if (d < minDiff) { minDiff = d; o[3] = q; }
    }
    return o;
}

/** Best 4-corner outline of [contour]: its own polygon, else its convex hull simplified. */
bool quadOf(const std::vector<cv::Point>& contour, std::vector<cv::Point>& quad) {
    const double peri = cv::arcLength(contour, true);
    cv::approxPolyDP(contour, quad, 0.02 * peri, true);
    if (quad.size() == 4 && cv::isContourConvex(quad)) return true;
    std::vector<cv::Point> hull;
    cv::convexHull(contour, hull);
    const double hullPeri = cv::arcLength(hull, true);
    for (double eps = 0.02; eps <= 0.08; eps += 0.01) {
        cv::approxPolyDP(hull, quad, eps * hullPeri, true);
        if (quad.size() == 4) return cv::isContourConvex(quad);
        if (quad.size() < 4) return false;
    }
    return false;
}

/**
 * Fills the holes of [mask] in [img] (normalized convolution): each pixel becomes the
 * Gaussian-weighted mean of the masked pixels around it. [weight] returns how much masked
 * area was nearby (0 = none).
 */
cv::Mat maskedBlur(const cv::Mat& img, const cv::Mat& mask, double sigma, cv::Mat& weight) {
    cv::Mat masked;
    img.copyTo(masked);
    masked.setTo(cv::Scalar::all(0), mask == 0);
    cv::Mat m;
    mask.convertTo(m, CV_32F, 1.0 / 255.0);
    cv::GaussianBlur(masked, masked, cv::Size(), sigma);
    cv::GaussianBlur(m, weight, cv::Size(), sigma);
    cv::Mat w3, safe;
    cv::max(weight, 1e-6f, safe);
    cv::merge(std::vector<cv::Mat>{safe, safe, safe}, w3);
    cv::divide(masked, w3, masked);
    return masked;
}

/**
 * Paper color per pixel: the light falling on the page, with its tint and shadows. Dividing by
 * it makes the paper evenly white. Learned only from pixels that look like paper (bright for
 * their surroundings and not strongly colored), on a ~400 px copy with the ink removed by a
 * max filter; pictures, logos and dark blocks are bridged from the paper around them, so they
 * keep their colors instead of being divided away.
 */
cv::Mat paperLight(const cv::Mat& rgb32) {
    const double scale = 400.0 / std::max(rgb32.cols, rgb32.rows);
    cv::Mat small;
    cv::resize(rgb32, small, cv::Size(), scale, scale, cv::INTER_AREA);
    cv::dilate(small, small, cv::getStructuringElement(cv::MORPH_ELLIPSE, cv::Size(7, 7)));

    cv::Mat lum;
    cv::cvtColor(small, lum, cv::COLOR_RGB2GRAY);
    // Brightest nearby (about a tenth of the page): shadows are smooth, so shaded paper stays
    // close to it, while a picture is much darker than the paper beside it.
    cv::Mat envelope;
    cv::dilate(lum, envelope, cv::getStructuringElement(cv::MORPH_ELLIPSE, cv::Size(41, 41)));
    cv::GaussianBlur(envelope, envelope, cv::Size(), 8);
    cv::Mat brightEnough = lum > envelope * 0.8f;

    // Saturation (max - min channel): paper is near-neutral (under tinted light, consistently so).
    std::vector<cv::Mat> ch;
    cv::split(small, ch);
    cv::Mat mx, mn, sat;
    cv::max(ch[0], ch[1], mx); cv::max(mx, ch[2], mx);
    cv::min(ch[0], ch[1], mn); cv::min(mn, ch[2], mn);
    sat = mx - mn;
    const double paperSat = cv::mean(sat, brightEnough)[0];
    cv::Mat mask = brightEnough & (sat < paperSat + 0.12);
    if (static_cast<size_t>(cv::countNonZero(mask)) < mask.total() / 20) mask = brightEnough;  // a colored page

    // Fine detail where paper is close by (local shadows), coarser to bridge larger areas.
    cv::Mat w1, w2;
    cv::Mat light = maskedBlur(small, mask, 6, w1);
    const cv::Mat wide = maskedBlur(small, mask, 30, w2);
    for (int y = 0; y < light.rows; ++y) {
        cv::Vec3f* l = light.ptr<cv::Vec3f>(y);
        const cv::Vec3f* g = wide.ptr<cv::Vec3f>(y);
        const float* a = w1.ptr<float>(y);
        for (int x = 0; x < light.cols; ++x) {
            const float k = std::min(1.0f, a[x] / 0.3f);  // little paper nearby -> trust the wide estimate
            l[x] = l[x] * k + g[x] * (1.0f - k);
        }
    }
    cv::resize(light, light, rgb32.size(), 0, 0, cv::INTER_LINEAR);
    cv::max(light, 0.08f, light);
    return light;
}

}  // namespace

/**
 * Finds the largest document-like quadrilateral (a page, a receipt, a card) in an RGBA frame.
 * Works on a ~640 px copy: edges (Canny on a blurred image, thresholds from the median) and,
 * for pages that barely differ from the table, a brightness segmentation (Otsu); the largest
 * convex 4-corner outline covering at least [minArea] of the frame wins. Corners come back
 * normalized to the frame (0..1), TL TR BR BL.
 */
bool detectDocument(const cv::Mat& rgba, std::array<cv::Point2f, 4>& out, double minArea) {
    const double scale = 640.0 / std::max(rgba.cols, rgba.rows);
    cv::Mat small, gray;
    cv::resize(rgba, small, cv::Size(), std::min(1.0, scale), std::min(1.0, scale), cv::INTER_AREA);
    cv::cvtColor(small, gray, cv::COLOR_RGBA2GRAY);
    cv::GaussianBlur(gray, gray, cv::Size(5, 5), 0);
    const double frameArea = static_cast<double>(gray.cols) * gray.rows;

    // Median brightness sets the Canny thresholds (works in dim and bright scenes alike).
    std::vector<uchar> v(gray.begin<uchar>(), gray.end<uchar>());
    std::nth_element(v.begin(), v.begin() + v.size() / 2, v.end());
    const double med = v[v.size() / 2];
    // Two edge maps: thresholds from the median brightness, and a sensitive one for a white
    // page on a light table, where the page border is faint.
    cv::Mat edges, faint;
    cv::Canny(gray, edges, std::max(10.0, 0.5 * med), std::max(30.0, 1.2 * med));
    cv::Canny(gray, faint, 8, 24);
    const cv::Mat dilateKernel = cv::getStructuringElement(cv::MORPH_RECT, cv::Size(3, 3));
    cv::dilate(edges, edges, dilateKernel);
    cv::dilate(faint, faint, dilateKernel);

    cv::Mat bright;
    cv::threshold(gray, bright, 0, 255, cv::THRESH_BINARY | cv::THRESH_OTSU);
    cv::morphologyEx(bright, bright, cv::MORPH_CLOSE, cv::getStructuringElement(cv::MORPH_RECT, cv::Size(9, 9)));

    double bestArea = minArea * frameArea;
    std::vector<cv::Point> best;
    for (const cv::Mat& map : {edges, faint, bright}) {
        std::vector<std::vector<cv::Point>> contours;
        cv::findContours(map, contours, cv::RETR_LIST, cv::CHAIN_APPROX_SIMPLE);
        for (const auto& c : contours) {
            if (cv::contourArea(c) < bestArea * 0.8) continue;
            std::vector<cv::Point> quad;
            if (!quadOf(c, quad)) continue;
            const double area = cv::contourArea(quad);
            // A document lies within the view: outlines running along the frame edge are
            // lighting gradients or the table, not a page.
            int onEdge = 0;
            for (const auto& p : quad) {
                const bool edge = p.x < 0.015 * gray.cols || p.x > 0.985 * gray.cols ||
                    p.y < 0.015 * gray.rows || p.y > 0.985 * gray.rows;
                onEdge += edge ? 1 : 0;
            }
            if (onEdge > 1) continue;
            if (area > bestArea) {
                bestArea = area;
                best = quad;
            }
        }
    }
    if (best.size() != 4) return false;
    std::vector<cv::Point2f> pts;
    for (const auto& p : best) pts.emplace_back(p.x / static_cast<float>(gray.cols), p.y / static_cast<float>(gray.rows));
    out = orderCorners(pts);
    return true;
}

/** Flattens the quad [cornersPx] (TL TR BR BL, source pixels) of [src] into [dst] (pre-sized). */
void warpDocument(const cv::Mat& src, const std::array<cv::Point2f, 4>& cornersPx, cv::Mat& dst) {
    const float w = static_cast<float>(dst.cols - 1), h = static_cast<float>(dst.rows - 1);
    const cv::Point2f to[4] = {{0, 0}, {w, 0}, {w, h}, {0, h}};
    const cv::Mat m = cv::getPerspectiveTransform(cornersPx.data(), to);
    cv::warpPerspective(src, dst, m, dst.size(), cv::INTER_LINEAR, cv::BORDER_REPLICATE);
}

/**
 * The "scanned" look, in place on RGBA. ENHANCED: even white paper, true colors, deeper ink.
 * GRAYSCALE: the same in gray. BLACK_WHITE: crisp ink on white with soft (anti-aliased) edges.
 */
void applyLook(cv::Mat& rgba, int mode) {
    if (mode == ORIGINAL) return;
    cv::Mat rgb, f;
    cv::cvtColor(rgba, rgb, cv::COLOR_RGBA2RGB);
    rgb.convertTo(f, CV_32FC3, 1.0 / 255.0);
    cv::Mat light = paperLight(f);
    cv::divide(f, light, f);  // paper -> ~1.0 in every channel (white balance and shadows at once)
    light.release();

    if (mode == ENHANCED) {
        // Paper slightly below clipping keeps a hint of texture; ink pushed down with a gentle curve.
        f *= 1.03f;
        cv::min(f, 1.0f, f);
        cv::pow(f, 1.6f, f);
        f.convertTo(rgb, CV_8UC3, 255.0);
        cv::cvtColor(rgb, rgba, cv::COLOR_RGB2RGBA);
        return;
    }
    cv::Mat gray;
    cv::cvtColor(f, gray, cv::COLOR_RGB2GRAY);
    cv::min(gray, 1.0f, gray);
    if (mode == GRAYSCALE) {
        cv::pow(gray, 1.6f, gray);
    } else {
        // Threshold from Otsu on the evened-out page, applied as a steep S-curve, not a hard cut.
        cv::Mat g8;
        gray.convertTo(g8, CV_8U, 255.0);
        cv::Mat tmp;
        const double t = cv::threshold(g8, tmp, 0, 255, cv::THRESH_BINARY | cv::THRESH_OTSU) / 255.0;
        const float thr = static_cast<float>(std::clamp(t, 0.45, 0.85));
        cv::Mat x = (gray - thr) * (-1.0f / 0.035f);
        cv::exp(x, x);
        gray = 1.0f / (1.0f + x);
    }
    gray.convertTo(rgb, CV_8U, 255.0);
    cv::cvtColor(rgb, rgba, cv::COLOR_GRAY2RGBA);
}

}  // namespace scan
