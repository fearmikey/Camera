// Slow pans against Portrait's live blur without a face (PictureDrift.kt, PortraitFaceAnalyzer.kt).
//
// Renders a textured scene panned at constant speeds (frame long sides per second) with sensor
// noise, runs the app's picture-motion measure (portrait::frameMotion) on each 640 x 480 frame
// at 30 fps, and replays how long the analyzer keeps trusting a depth subject found at t = 0:
//   moving only:  until the picture counts as moving (median speed > MOTION_START 0.15 /s,
//                 ends below MOTION_STOP 0.10), the rule before PictureDrift;
//   with drift:   also until the speed above FLOOR, integrated, reaches LIMIT (PictureDrift).
// A subject lives up to about 3 s (DEPTH_MAX_REST_MS). For each speed it prints the measured
// speed and, per rule, how long the subject was trusted and how far the picture had really
// moved by then (the subject's misplacement; the overlay's soft edge is 0.025 long sides).
//
// usage: portrait_drift [noise sigma, default 3] [floor, default 0.03] [limit, default 0.04]
#include "PortraitEngine.hpp"

#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <vector>

int main(int argc, char** argv) {
    const double sigma = argc > 1 ? std::atof(argv[1]) : 3.0;
    const double floor = argc > 2 ? std::atof(argv[2]) : 0.03;
    const double limit = argc > 3 ? std::atof(argv[3]) : 0.04;
    const int width = 640, height = 480;
    const double fps = 30.0, seconds = 3.0;
    cv::RNG rng(1234);
    // A wide scene with detail at several scales.
    cv::Mat scene = cv::Mat::zeros(height + 200, width * 3, CV_32FC3);
    for (int s : {2, 8, 32}) {
        cv::Mat n(scene.rows / s + 2, scene.cols / s + 2, CV_32FC3);
        rng.fill(n, cv::RNG::UNIFORM, 0, 255);
        cv::Mat up;
        cv::resize(n, up, cv::Size(), s, s, cv::INTER_CUBIC);
        scene += up(cv::Rect(0, 0, scene.cols, scene.rows)) / 3.0;
    }
    std::printf("noise sigma %.1f, floor %.3f /s, limit %.3f long sides; subject trusted for (s), moved by then\n",
                sigma, floor, limit);
    std::printf("  pan /s  measured /s |  moving only    |  with drift\n");
    for (double v : {0.0, 0.02, 0.04, 0.06, 0.08, 0.10, 0.12, 0.14, 0.2, 0.5}) {
        std::vector<float> state;
        double recent[3] = {0, 0, 0}, drift = 0, sum = 0;
        size_t index = 0;
        int samples = 0;
        bool moving = false;
        double oldUntil = seconds, newUntil = seconds;
        bool oldValid = true, newValid = true;
        for (int i = 0; i <= static_cast<int>(seconds * fps); ++i) {
            const double t = i / fps;
            const cv::Mat shift = (cv::Mat_<double>(2, 3) << 1, 0, -(50 + v * t * width), 0, 1, -100);
            cv::Mat frame, noise(height, width, CV_32FC3), u8, rgba;
            cv::warpAffine(scene, frame, shift, cv::Size(width, height), cv::INTER_LINEAR);
            rng.fill(noise, cv::RNG::NORMAL, 0, sigma);
            frame += noise;
            frame.convertTo(u8, CV_8UC3);
            cv::cvtColor(u8, rgba, cv::COLOR_RGB2RGBA);
            const float moved = portrait::frameMotion(rgba, state);
            if (moved < 0) continue;
            recent[index++ % 3] = moved * fps;
            double sorted[3] = {recent[0], recent[1], recent[2]};
            std::sort(sorted, sorted + 3);
            const double speed = sorted[1];
            sum += speed;
            ++samples;
            moving = speed > (moving ? 0.10 : 0.15);
            drift += std::max(0.0, speed - floor) / fps;
            if (oldValid && moving) { oldValid = false; oldUntil = t; }
            if (newValid && (moving || drift >= limit)) { newValid = false; newUntil = t; }
        }
        std::printf("  %5.2f   %6.3f      |  %4.2f s %5.3f  |  %4.2f s %5.3f\n", v, sum / std::max(1, samples), oldUntil,
                    v * oldUntil, newUntil, v * newUntil);
    }
    return 0;
}
