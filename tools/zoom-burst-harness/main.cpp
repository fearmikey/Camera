// Desktop harness for Zoom Enhance's burst merge (app/src/main/cpp/ZoomBurst.cpp) and its
// upscaler (ZoomEnhanceNet.cpp). Not part of the Android build. Driven by burst.py:
//
//   zoom_burst merge <out.ppm> <gridW> <gridH> <crop> <sharpen> <frame.ppm>...
//       merges the frames (all one size) onto the grid; prints timings and frame counts
//   zoom_burst enhance <model.onnx> <in.ppm> <inputW> <inputH> <outW> <outH> <denoise> <out.ppm>
//       Zoom Enhance: <in> resized to the network input, 4x, resized to <out>'s size
//
// PPM (P6) in and out, so the harness needs only OpenCV core + imgproc (and ONNX Runtime).
#include "ZoomBurst.hpp"
#include "ZoomEnhanceNet.hpp"

#include <opencv2/core/utility.hpp>
#include <opencv2/imgproc.hpp>

#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <iterator>
#include <string>
#include <vector>

namespace {

cv::Mat readPpm(const std::string& path) {
    std::ifstream in(path, std::ios::binary);
    std::string magic;
    int w = 0, h = 0, maxv = 0;
    in >> magic >> w >> h >> maxv;
    in.get();
    if (magic != "P6" || w <= 0 || h <= 0 || maxv != 255) {
        std::cerr << "not a P6 PPM: " << path << "\n";
        std::exit(2);
    }
    cv::Mat rgb(h, w, CV_8UC3);
    in.read(reinterpret_cast<char*>(rgb.data), static_cast<std::streamsize>(rgb.total() * 3));
    return rgb;
}

void writePpm(const std::string& path, const cv::Mat& rgb) {
    std::ofstream out(path, std::ios::binary);
    out << "P6\n" << rgb.cols << " " << rgb.rows << "\n255\n";
    cv::Mat c = rgb.isContinuous() ? rgb : rgb.clone();
    out.write(reinterpret_cast<const char*>(c.data), static_cast<std::streamsize>(c.total() * 3));
}

double millisSince(std::chrono::steady_clock::time_point start) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start).count();
}

int merge(int argc, char** argv) {
    if (argc < 8) return 1;
    const std::string outPath = argv[2];
    const cv::Size grid(std::atoi(argv[3]), std::atoi(argv[4]));
    const double crop = std::atof(argv[5]);
    const double sharpen = std::atof(argv[6]);
    std::vector<cv::Mat> frames;
    for (int i = 7; i < argc; ++i) frames.push_back(readPpm(argv[i]));
    const auto start = std::chrono::steady_clock::now();
    zoomsr::BurstMerger merger(grid, crop, sharpen);
    for (const cv::Mat& f : frames) merger.addFrame(f);
    cv::Mat out;
    if (!merger.finish(out)) {
        std::cerr << "merge failed\n";
        return 3;
    }
    const double total = millisSince(start);
    const zoomsr::Stats& s = merger.stats();
    std::printf("merge: %d received, %d merged, %d left out; prepare %.1f ms, align %.1f ms, merge %.1f ms, "
                "finish %.1f ms, total %.1f ms (frames %dx%d -> grid %dx%d)\n",
                s.received, s.merged, s.leftOut, s.prepareMs, s.alignMs, s.mergeMs, s.finishMs, total,
                frames[0].cols, frames[0].rows, grid.width, grid.height);
    writePpm(outPath, out);
    return 0;
}

int enhance(int argc, char** argv) {
    if (argc < 10) return 1;
    std::ifstream f(argv[2], std::ios::binary);
    std::vector<char> model((std::istreambuf_iterator<char>(f)), std::istreambuf_iterator<char>());
    if (!zoom::loadEnhanceModel(model.data(), model.size())) {
        std::cerr << "model not loaded\n";
        return 3;
    }
    const cv::Mat rgb = readPpm(argv[3]);
    const cv::Size input(std::atoi(argv[4]), std::atoi(argv[5]));
    const cv::Size outSize(std::atoi(argv[6]), std::atoi(argv[7]));
    const float denoise = static_cast<float>(std::atof(argv[8]));
    cv::Mat rgba, dst(outSize, CV_8UC4);
    cv::cvtColor(rgb, rgba, cv::COLOR_RGB2RGBA);
    zoom::Stats stats;
    if (!zoom::enhance(rgba, input, denoise, dst, &stats)) {
        std::cerr << "enhance failed\n";
        return 3;
    }
    std::printf("enhance: input %dx%d, %d tiles, network %.1f ms, total %.1f ms\n", input.width, input.height,
                stats.tiles, stats.networkMs, stats.totalMs);
    cv::Mat out;
    cv::cvtColor(dst, out, cv::COLOR_RGBA2RGB);
    writePpm(argv[9], out);
    return 0;
}

}  // namespace

int main(int argc, char** argv) {
    // The app's OpenCV pool (vision_jni.cpp kOpenCvThreads), so timings scale to the phone.
    const char* threads = std::getenv("ZOOM_BURST_THREADS");
    cv::setNumThreads(threads ? std::atoi(threads) : 4);
    const std::string mode = argc > 1 ? argv[1] : "";
    int rc = 1;
    if (mode == "merge") rc = merge(argc, argv);
    if (mode == "enhance") rc = enhance(argc, argv);
    if (rc == 1) {
        std::cerr << "usage: zoom_burst merge <out.ppm> <gridW> <gridH> <crop> <sharpen> <frame.ppm>...\n"
                     "       zoom_burst enhance <model.onnx> <in.ppm> <inW> <inH> <outW> <outH> <denoise> <out.ppm>\n";
    }
    return rc;
}
