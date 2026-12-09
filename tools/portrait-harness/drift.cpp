// Slow pans and shaking hands against Portrait's live blur without a face (PictureDrift.kt,
// PortraitFaceAnalyzer.kt).
//
// Renders a textured scene moved along a path (frame long sides) with sensor noise, runs the
// app's picture-motion measure (portrait::frameMotion) on each 640 x 480 frame at 30 fps, and
// replays whether the analyzer would still use a depth subject found at t = 0:
//   moving only:  until the picture counts as moving (median speed > MOTION_START 0.15 /s,
//                 ends below MOTION_STOP 0.10), the rule before PictureDrift;
//   speed total:  also until the speed above FLOOR 0.03 /s, added up, reaches LIMIT (PictureDrift
//                 until 2026-12-09: shake back and forth adds up too);
//   position:     while the picture is less than LIMIT from where it was (the picture's shift as
//                 a whole, frameMotion's signed median, added up; what could not be measured
//                 counts in full) and nothing but the camera moved: a moving frame whose
//                 fastest part moved more than the picture as a whole (kLocal) retires the
//                 subject for good (PictureDrift and PortraitFaceAnalyzer now).
// The first two retire a subject for good; for those the table gives how long it was used and
// how far the picture had really moved by then (the subject's misplacement; the overlay's soft
// edge is 0.025 long sides). For the position rule it gives the share of the 3 s in which the
// subject fits and the overlay is shown (fits and not moving), and the worst real misplacement
// while it was shown: that must stay near LIMIT. Paths: pans at constant speeds (retire the
// subject soon), a still picture, shaking hands (sine waves of a few hundredths, 2 to 6 times a
// second, the shake of a hand-held phone at 2x: the subject should stay), and a thing moving in
// a still picture (retire it).
//
// usage: portrait_drift [noise sigma, default 3] [limit, default 0.04]
#include "PortraitEngine.hpp"

#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <functional>
#include <string>
#include <vector>

namespace {

struct Path {
    std::string name;
    std::function<cv::Point2d(double)> at;  // the picture's position (long sides) at time t (s)
    double patchSpeed = 0.0;                // a thing moving inside the picture (long sides / s)
};

// PortraitFaceAnalyzer.isLocalMotion: the frame's fastest part moved this much more than the
// picture as a whole (long sides per frame).
bool isLocal(float moved, cv::Point2f shift) {
    if (!std::isfinite(shift.x) || !std::isfinite(shift.y)) return false;  // counted by the position
    return moved > 1.5 * std::hypot(shift.x, shift.y) + 0.002;
}

}  // namespace

int main(int argc, char** argv) {
    const double sigma = argc > 1 ? std::atof(argv[1]) : 3.0;
    const double limit = argc > 2 ? std::atof(argv[2]) : 0.04;
    constexpr double kFloor = 0.03;  // the speed total's still-hand floor
    const int width = 640, height = 480;
    const double fps = 30.0, seconds = 3.0;
    cv::RNG rng(1234);
    // A wide scene with detail at several scales.
    cv::Mat scene = cv::Mat::zeros(height + 400, width * 3, CV_32FC3);
    for (int s : {2, 8, 32}) {
        cv::Mat n(scene.rows / s + 2, scene.cols / s + 2, CV_32FC3);
        rng.fill(n, cv::RNG::UNIFORM, 0, 255);
        cv::Mat up;
        cv::resize(n, up, cv::Size(), s, s, cv::INTER_CUBIC);
        scene += up(cv::Rect(0, 0, scene.cols, scene.rows)) / 3.0;
    }
    cv::Mat patch(240, 240, CV_32FC3);
    rng.fill(patch, cv::RNG::UNIFORM, 0, 255);
    cv::GaussianBlur(patch, patch, cv::Size(0, 0), 2.0);

    std::vector<Path> paths;
    for (double v : {0.0, 0.02, 0.04, 0.06, 0.08, 0.10, 0.12, 0.14, 0.2, 0.5}) {
        char name[32];
        std::snprintf(name, sizeof name, "pan %.2f /s", v);
        paths.push_back({name, [v](double t) { return cv::Point2d(v * t, 0.0); }});
    }
    struct Shake { double amplitude, hz; };
    for (const Shake s : {Shake{0.005, 4}, Shake{0.01, 4}, Shake{0.02, 4}, Shake{0.01, 2}, Shake{0.02, 6}, Shake{0.03, 3}}) {
        char name[32];
        std::snprintf(name, sizeof name, "shake %.3f %.0f Hz", s.amplitude, s.hz);
        // Two directions out of step, as a hand does.
        paths.push_back({name, [s](double t) {
                             return cv::Point2d(s.amplitude * std::sin(2 * M_PI * s.hz * t),
                                                0.6 * s.amplitude * std::sin(2 * M_PI * s.hz * 0.83 * t + 1.0));
                         }});
    }
    paths.push_back({"shake 0.01 4 Hz + pan 0.06", [](double t) {
                         return cv::Point2d(0.06 * t + 0.01 * std::sin(2 * M_PI * 4 * t), 0.006 * std::sin(2 * M_PI * 3.3 * t));
                     }});
    for (double v : {0.3, 1.0}) {
        char name[32];
        std::snprintf(name, sizeof name, "thing moving %.1f /s", v);
        paths.push_back({name, [](double) { return cv::Point2d(0, 0); }, v});
    }

    std::printf("noise sigma %.1f, limit %.3f long sides\n", sigma, limit);
    std::printf("  %-28s measured |  moving only    |  speed total    |  position: fits, shown, worst while shown, at 3 s\n",
                "path");
    for (const Path& path : paths) {
        std::vector<float> state;
        double recent[3] = {0, 0, 0}, total = 0, sum = 0;
        cv::Point2d position(0, 0);
        double unknown = 0;
        size_t index = 0;
        int samples = 0, fitting = 0, shown = 0;
        bool moving = false, local = false;
        double untilMoving = seconds, untilTotal = seconds, worstShown = 0;
        bool validMoving = true, validTotal = true, fitsAtEnd = true;
        const auto misplaced = [&](double t) {
            const cv::Point2d d = path.at(t) - path.at(0);
            return std::hypot(d.x, d.y);
        };
        for (int i = 0; i <= static_cast<int>(seconds * fps); ++i) {
            const double t = i / fps;
            const cv::Point2d o = path.at(t) * static_cast<double>(width);  // long side = width
            // dst(p) = scene(p + window - o): the content moves by o (the window starts at
            // x = 1200 so that the fastest pan, 960 px to the right, stays inside the scene).
            const cv::Mat shift = (cv::Mat_<double>(2, 3) << 1, 0, o.x - 1200.0, 0, 1, o.y - 200.0);
            cv::Mat frame, noise(height, width, CV_32FC3), u8, rgba;
            cv::warpAffine(scene, frame, shift, cv::Size(width, height), cv::INTER_LINEAR);
            if (path.patchSpeed > 0) {
                // Back and forth across the left half, in front of the still scene.
                const double travel = std::fmod(path.patchSpeed * t * width, 2.0 * 180.0);
                const int px = 60 + static_cast<int>(travel < 180 ? travel : 360 - travel);
                patch.copyTo(frame(cv::Rect(px, 120, patch.cols, patch.rows)));
            }
            rng.fill(noise, cv::RNG::NORMAL, 0, sigma);
            frame += noise;
            frame.convertTo(u8, CV_8UC3);
            cv::cvtColor(u8, rgba, cv::COLOR_RGB2RGBA);
            cv::Point2f picture;
            const float moved = portrait::frameMotion(rgba, state, &picture);
            if (moved < 0) continue;
            recent[index++ % 3] = moved * fps;
            double sorted[3] = {recent[0], recent[1], recent[2]};
            std::sort(sorted, sorted + 3);
            const double speed = sorted[1];
            sum += speed;
            ++samples;
            moving = speed > (moving ? 0.10 : 0.15);
            total += std::max(0.0, speed - kFloor) / fps;
            if (std::isfinite(picture.x) && std::isfinite(picture.y)) {
                position += cv::Point2d(picture.x, picture.y);
            } else {
                unknown += moved;
            }
            if (moving && isLocal(moved, picture)) local = true;
            const double away = std::hypot(position.x, position.y) + unknown;
            if (validMoving && moving) { validMoving = false; untilMoving = t; }
            if (validTotal && (moving || total >= limit)) { validTotal = false; untilTotal = t; }
            const bool fits = !local && away < limit;
            fitsAtEnd = fits;
            if (fits) ++fitting;
            if (fits && !moving) {
                ++shown;
                worstShown = std::max(worstShown, misplaced(t));
            }
        }
        std::printf("  %-28s %6.3f   |  %4.2f s %5.3f  |  %4.2f s %5.3f  |  %3.0f%% %3.0f%%  %5.3f  %s\n", path.name.c_str(),
                    sum / std::max(1, samples), untilMoving, misplaced(untilMoving), untilTotal, misplaced(untilTotal),
                    100.0 * fitting / std::max(1, samples), 100.0 * shown / std::max(1, samples), worstShown,
                    fitsAtEnd ? "fits" : (local ? "retired (thing moved)" : "retired"));
    }
    return 0;
}
