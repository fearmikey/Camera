// Regression check for app/src/main/cpp/PortraitEngine.cpp on a synthetic 12 MP portrait with
// a known subject mask: prints the timing and matte quality, writes the result for a look, and
// fails (exit 1) when the matte falls below the thresholds at the bottom.
//
// usage: portrait_synthetic <outPrefix> [strength] [noface|seed2]
#include "PortraitEngine.hpp"

#include <opencv2/core.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include <chrono>
#include <cstdio>
#include <string>

namespace {
// Pass/fail limits for the face-seeded scene. When they were set the two scenes scored
// IoU 0.962 / 0.983, background kept sharp 1.5% / 0.6%, subject blurred 0%.
constexpr double kMinIou = 0.95;
constexpr double kMaxBackgroundSharp = 3.0;  // % of the true background
constexpr double kMaxSubjectBlurred = 1.0;   // % of the true subject
}  // namespace

int main(int argc, char** argv) {
    if (argc < 2) {
        std::fprintf(stderr, "usage: portrait_synthetic <outPrefix> [strength] [noface|seed2]\n");
        return 2;
    }
    const std::string out = argv[1];
    const float strength = argc > 2 ? std::stof(argv[2]) : 1.0f;
    const std::string variant = argc > 3 ? argv[3] : "";
    const int W = 3000, H = 4000;
    cv::RNG rng(variant == "seed2" ? 7 : 42);

    // Background: warm gradient, "bookshelf" blocks, a window, small lights.
    cv::Mat bgr(H, W, CV_8UC3);
    for (int y = 0; y < H; ++y) {
        bgr.row(y).setTo(cv::Scalar(60 + 40.0 * y / H, 90 + 30.0 * y / H, 120 + 50.0 * y / H));
    }
    for (int i = 0; i < 260; ++i) {
        int x = rng.uniform(0, W), y = rng.uniform(0, H);
        cv::rectangle(bgr, cv::Rect(x, y, rng.uniform(40, 220), rng.uniform(150, 500)),
                      cv::Scalar(rng.uniform(20, 230), rng.uniform(20, 230), rng.uniform(20, 230)), cv::FILLED);
    }
    cv::rectangle(bgr, cv::Rect(2200, 300, 600, 900), cv::Scalar(250, 250, 245), cv::FILLED);
    for (int i = 0; i < 60; ++i) {
        cv::circle(bgr, cv::Point(rng.uniform(0, W), rng.uniform(0, 1400)), rng.uniform(4, 14),
                   cv::Scalar(200, 240, 255), cv::FILLED);
    }

    // Subject: torso (wide shoulders), neck, head, hair (with a few stray strands).
    // gt = ground-truth subject mask drawn with the same shapes.
    cv::Mat gt(H, W, CV_8UC1, cv::Scalar(0));
    std::vector<cv::Point> torso = {{550, 4000}, {650, 2300}, {1250, 2080}, {1750, 2080}, {2350, 2300}, {2450, 4000}};
    cv::fillPoly(bgr, std::vector<std::vector<cv::Point>>{torso}, cv::Scalar(140, 70, 30));
    cv::fillPoly(gt, std::vector<std::vector<cv::Point>>{torso}, cv::Scalar(255));
    cv::rectangle(bgr, cv::Rect(1360, 1650, 280, 500), cv::Scalar(120, 160, 215), cv::FILLED);
    cv::rectangle(gt, cv::Rect(1360, 1650, 280, 500), cv::Scalar(255), cv::FILLED);
    cv::ellipse(bgr, cv::Point(1500, 1300), cv::Size(330, 420), 0, 0, 360, cv::Scalar(125, 165, 220), cv::FILLED);
    cv::ellipse(gt, cv::Point(1500, 1300), cv::Size(330, 420), 0, 0, 360, cv::Scalar(255), cv::FILLED);
    cv::ellipse(bgr, cv::Point(1500, 1120), cv::Size(370, 300), 0, 180, 360, cv::Scalar(30, 35, 45), cv::FILLED);
    cv::ellipse(gt, cv::Point(1500, 1120), cv::Size(370, 300), 0, 180, 360, cv::Scalar(255), cv::FILLED);
    for (int i = 0; i < 40; ++i) {
        cv::Point a(rng.uniform(1150, 1850), rng.uniform(830, 950));
        cv::line(bgr, a, a + cv::Point(rng.uniform(-90, 90), rng.uniform(-140, -40)), cv::Scalar(30, 35, 45), 3);
    }
    cv::circle(bgr, cv::Point(1380, 1260), 25, cv::Scalar(40, 30, 30), cv::FILLED);
    cv::circle(bgr, cv::Point(1620, 1260), 25, cv::Scalar(40, 30, 30), cv::FILLED);
    cv::GaussianBlur(bgr, bgr, cv::Size(0, 0), 1.2);
    cv::Mat noise(H, W, CV_16SC3);
    rng.fill(noise, cv::RNG::NORMAL, 0, 3.0);
    cv::Mat tmp;
    bgr.convertTo(tmp, CV_16SC3);
    tmp += noise;
    tmp.convertTo(bgr, CV_8UC3);

    cv::Mat rgba;
    cv::cvtColor(bgr, rgba, cv::COLOR_BGR2RGBA);

    // Head box exactly as FaceLocator derives it from the eyes (midpoint 1500,1260; distance 240).
    const float eye = 240.f, mx = 1500.f, my = 1260.f;
    std::vector<cv::Rect2f> faces = {cv::Rect2f((mx - 1.2f * eye) / W, (my - 1.3f * eye) / H,
                                                2.4f * eye / W, 3.2f * eye / H)};
    if (variant == "noface") faces.clear();

    portrait::Stats stats;
    cv::Mat alpha;
    const auto t0 = std::chrono::steady_clock::now();
    portrait::renderBokeh(rgba, faces, strength, &stats, &alpha);
    const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count();
    std::printf("synthetic %dx%d: %lld ms, faces=%d noise=%.2f subject=%.3f\n", W, H,
                static_cast<long long>(ms), stats.faces, stats.noiseSigma, stats.subjectArea);

    // Matte quality against the ground truth (ignoring a 4 px band right at the true edge).
    cv::Mat g;
    cv::resize(gt, g, alpha.size(), 0, 0, cv::INTER_AREA);
    cv::Mat gIn = g >= 250, gOut = g <= 5;
    const cv::Mat k = cv::getStructuringElement(cv::MORPH_ELLIPSE, cv::Size(9, 9));
    cv::erode(gIn, gIn, k);
    cv::erode(gOut, gOut, k);
    const double bgSharp = cv::countNonZero(gOut & (alpha > 25)) * 100.0 / cv::countNonZero(gOut);
    const double bgPartial = cv::countNonZero(gOut & (alpha > 25) & (alpha < 230)) * 100.0 / cv::countNonZero(gOut);
    const double fgBlur = cv::countNonZero(gIn & (alpha < 230)) * 100.0 / cv::countNonZero(gIn);
    const double inter = cv::countNonZero((g >= 128) & (alpha >= 128));
    const double uni = cv::countNonZero((g >= 128) | (alpha >= 128));
    const double iou = inter / uni;
    std::printf("  matte: IoU=%.4f  background kept sharp=%.2f%% (partial %.2f%%)  subject blurred=%.2f%%\n",
                iou, bgSharp, bgPartial, fgBlur);

    cv::Mat result;
    cv::cvtColor(rgba, result, cv::COLOR_RGBA2BGR);
    cv::imwrite(out + "_input.jpg", bgr);
    cv::imwrite(out + "_alpha.png", alpha);
    cv::Mat small;
    cv::resize(result, small, cv::Size(750, 1000), 0, 0, cv::INTER_AREA);
    cv::imwrite(out + "_small.jpg", small);
    cv::imwrite(out + "_crop_hair.jpg", result(cv::Rect(1000, 700, 1000, 700)));
    cv::imwrite(out + "_crop_shoulder.jpg", result(cv::Rect(300, 1800, 1000, 900)));
    cv::imwrite(out + "_crop_lights.jpg", result(cv::Rect(1900, 100, 1000, 700)));

    // Pass/fail for the face-seeded scene (the no-face fallback is only reported).
    if (variant == "noface") return 0;
    const bool ok = iou >= kMinIou && bgSharp <= kMaxBackgroundSharp && fgBlur <= kMaxSubjectBlurred;
    if (!ok) {
        std::printf("  FAILED: needs IoU >= %.2f, background kept sharp <= %.1f%%, subject blurred <= %.1f%%\n",
                    kMinIou, kMaxBackgroundSharp, kMaxSubjectBlurred);
    }
    return ok ? 0 : 1;
}
