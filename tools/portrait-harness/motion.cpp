// Runs the app's picture-motion measure (portrait::frameMotion in PortraitEngine.cpp, which
// decides when Portrait's live blur is hidden) over a sequence of frames, e.g. the viewfinder
// cut out of a screen recording:
//
//   ffmpeg -i recording.mp4 -vf "fps=30,crop=1080:1440:0:265,scale=480:640" frames/%04d.png
//   build/portrait_motion 30 frames/*.png
//
// Prints one line per frame: time, speed in frame long sides per second (the median of the
// last three frames, as the analyzer takes it), and whether the analyzer would call the
// picture moving (it starts at `start` and ends below `stop`, the values of MOTION_START /
// MOTION_STOP in PortraitFaceAnalyzer.kt), then a summary. A screen recording overstates it
// a little: the app's own overlay and face brackets move in it too.
//
// usage: portrait_motion <frames per second> <frame>... [--start s] [--stop s] [--quiet]
#include "PortraitEngine.hpp"

#include <opencv2/core.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cstdio>
#include <string>
#include <vector>

int main(int argc, char** argv) {
    if (argc < 3) {
        std::fprintf(stderr, "usage: portrait_motion <frames per second> <frame>... [--start s] [--stop s] [--quiet]\n");
        return 2;
    }
    double fps = 0, start = 0.15, stop = 0.10;
    bool quiet = false;
    std::vector<std::string> files;
    try {
        fps = std::stod(argv[1]);
        for (int i = 2; i < argc; ++i) {
            const std::string arg = argv[i];
            if (arg == "--quiet") {
                quiet = true;
            } else if (arg == "--start" && i + 1 < argc) {
                start = std::stod(argv[++i]);
            } else if (arg == "--stop" && i + 1 < argc) {
                stop = std::stod(argv[++i]);
            } else {
                files.push_back(arg);
            }
        }
    } catch (const std::exception&) {
        fps = 0;
    }
    if (fps <= 0 || files.size() < 2) {
        std::fprintf(stderr, "bad arguments\n");
        return 2;
    }

    std::vector<float> state;
    std::vector<double> speeds;
    double recent[3] = {0, 0, 0};
    size_t recentIndex = 0;
    bool moving = false;
    int movingFrames = 0, spells = 0;
    for (size_t i = 0; i < files.size(); ++i) {
        const cv::Mat bgr = cv::imread(files[i], cv::IMREAD_COLOR);
        if (bgr.empty()) {
            std::fprintf(stderr, "%s: cannot read image\n", files[i].c_str());
            return 1;
        }
        cv::Mat rgba;
        cv::cvtColor(bgr, rgba, cv::COLOR_BGR2RGBA);
        const float moved = portrait::frameMotion(rgba, state);
        if (moved < 0) continue;
        // The median of the last three, as the analyzer takes it.
        recent[recentIndex++ % 3] = moved * fps;
        double sortedRecent[3] = {recent[0], recent[1], recent[2]};
        std::sort(sortedRecent, sortedRecent + 3);
        const double speed = sortedRecent[1];
        const bool was = moving;
        moving = speed > (moving ? stop : start);
        if (moving && !was) ++spells;
        if (moving) ++movingFrames;
        speeds.push_back(speed);
        if (!quiet) std::printf("%7.2f s  %6.3f /s  %s\n", static_cast<double>(i) / fps, speed, moving ? "moving" : "");
    }
    if (speeds.empty()) return 1;
    std::vector<double> sorted = speeds;
    std::sort(sorted.begin(), sorted.end());
    const auto at = [&sorted](double p) { return sorted[static_cast<size_t>(p * static_cast<double>(sorted.size() - 1))]; };
    std::printf("%zu frames: speed 10%% %.3f, median %.3f, 90%% %.3f, max %.3f /s; moving in %.0f%% of frames, %d spell(s)\n",
                speeds.size(), at(0.1), at(0.5), at(0.9), sorted.back(), 100.0 * movingFrames / static_cast<double>(speeds.size()),
                spells);
    return 0;
}
